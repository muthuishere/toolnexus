/** freehand as a Harness adapter (SPEC §8D.1). Mirrors golang/harness/freehand/adapter_test.go. Hermetic: in-process model, real local shell. */
import { strict as assert } from "node:assert"
import test from "node:test"
import { createClient, createInProcessClient, createToolkit, defineTool, harnesses, type Hooks } from "../dist/index.js"
import { freehand, attachFreehand, FreehandAdapter, ShellMissingError, History, historyHook, freehandTools, FREEHAND_ADAPTER_PROMPT, FREEHAND_ONE_TOOL_PROMPT } from "../dist/harness/freehand.js"
import { scripted, say, baseOpts, captureStderr } from "./support/harness-mock.ts"

// these tests pin the 0.32 surface (SPEC §8D.1), which the default no longer is: keepTools restores it
const A = { acknowledgeTrusted: true, keepTools: true }
type Step = { content?: string; toolCalls?: { id: string; name: string; arguments?: any }[] }

/** An in-process model that plays a script of steps and records each request's messages. */
function model(steps: Step[]) {
  const seen: any[] = []
  let i = 0
  return { seen, generate: (req: any) => { seen.push({ messages: structuredClone(req.messages), tools: req.tools }); return steps[Math.min(i++, steps.length - 1)] as any } }
}
const bash = (id: string, command: string, extra: any = {}) => ({ toolCalls: [{ id, name: "bash", arguments: { command, ...extra } }] })
const toolMsgs = (req: any) => Object.fromEntries(req.messages.filter((m: any) => m.role === "tool").map((m: any) => [m.tool_call_id, m.content]))
const emptyTk = () => createToolkit({ builtins: false })

test("bash runs through the same loop on an in-process client; output and exit status are reported", async () => {
  const m = model([bash("c1", "echo hello; echo oops 1>&2"), bash("c2", "exit 3"), { content: "done" }])
  const client = createInProcessClient({ model: "m", generate: m.generate }).withHarness(freehand(A))
  const r = await client.run("go", { toolkit: await emptyTk() })
  assert.equal(r.status, "done")
  const t = toolMsgs(m.seen[2])
  assert.match(t.c1, /hello/); assert.match(t.c1, /oops/)
  assert.equal(t.c2, "\n[exit: exit status 3]")
  assert.deepEqual(m.seen[0].tools.map((x: any) => x.function.name), ["bash", "history"])
})

test("host hooks chain, host prompt is kept, MCP-style custom tools stay callable; host maxTurns wins", async () => {
  const events: string[] = []
  const hooks: Hooks = {
    beforeLLM: () => { events.push("host.beforeLLM") },
    beforeTool: (ev) => { events.push("host.beforeTool:" + ev.name) },
    afterTool: (ev) => { events.push("host.afterTool:" + ev.name) },
  }
  const tk = await createToolkit({ builtins: false, extraTools: [defineTool({ name: "host_echo", description: "e", run: async () => "echoed" })], skills: [{ name: "demo", description: "d", content: "SKILL BODY" }] })
  const m = model([{ toolCalls: [{ id: "a", name: "host_echo", arguments: {} }] }, { toolCalls: [{ id: "b", name: "skill", arguments: { name: "demo" } }] }, bash("c", "echo hi"), { content: "done" }])
  const client = createInProcessClient({ model: "m", generate: m.generate, systemPrompt: "HOST-PROMPT", hooks, maxTurns: 9 })
  const c = attachFreehand(client, A)
  const r = await c.run("go", { toolkit: tk })
  assert.equal(r.status, "done")
  assert.ok(events.includes("host.beforeLLM") && events.includes("host.beforeTool:host_echo") && events.includes("host.afterTool:bash"))
  const sys = m.seen[0].messages[0].content
  assert.ok(sys.startsWith("HOST-PROMPT"), sys); assert.ok(sys.includes(FREEHAND_ADAPTER_PROMPT))
  assert.match(toolMsgs(m.seen[2]).b, /SKILL BODY/)
  assert.equal(toolMsgs(m.seen[3]).a, "echoed")
  assert.equal((c as any).opts.maxTurns, 9)
})

test("a deny rule blocks bash; cancelling the turn kills the shell and its children", async () => {
  const m = model([bash("c1", "echo should-not-run"), { content: "ok" }])
  const c1 = createInProcessClient({ model: "m", generate: m.generate, hooks: { beforeTool: (ev) => (ev.name === "bash" ? { result: { output: "denied by policy", isError: true } } : undefined) } }).withHarness(freehand(A))
  await c1.run("go", { toolkit: await emptyTk() })
  assert.equal(toolMsgs(m.seen[1]).c1, "denied by policy")
  const m2 = model([bash("c1", "sleep 30 & echo started; wait"), { content: "ok" }])
  const c2 = createInProcessClient({ model: "m", generate: m2.generate }).withHarness(freehand(A))
  const ac = new AbortController()
  setTimeout(() => ac.abort(), 400)
  const t0 = Date.now()
  await c2.run("go", { toolkit: await emptyTk(), signal: ac.signal }).catch(() => {})
  assert.ok(Date.now() - t0 < 8000, "cancel must not wait for the 30s sleep")
})

test("bash replaces the builtin bash in place (hints kept) and hideOtherBuiltins keeps MCP-style tools and skills", async () => {
  const tk = await createToolkit({ extraTools: [defineTool({ name: "custom_one", description: "c", run: async () => "c" })], skills: [{ name: "s1", description: "d", content: "x" }] })
  const builtinBash = tk.get("bash")!
  assert.equal(builtinBash.source, "builtin")
  const names = (t: any) => t.tools().map((x: any) => x.name)
  const a = freehand(A).tools(tk)
  assert.equal(a.get("bash")!.source, "custom")
  assert.deepEqual(a.get("bash")!.hints, builtinBash.hints)
  assert.ok(names(a).includes("read") || names(a).length > 3, "other builtins stay")
  assert.deepEqual(names(a).filter((n: string) => n === "bash").length, 1)
  assert.equal(names(a).indexOf("bash"), names(tk).indexOf("bash"), "replaced in place")
  const only = freehand({ ...A, hideOtherBuiltins: true }).tools(tk)
  assert.ok(names(only).includes("custom_one") && names(only).includes("skill") && names(only).includes("bash") && names(only).includes("history"))
  assert.ok(!names(only).includes("read") && !names(only).includes("edit"))
  assert.equal(tk.get("bash"), builtinBash, "base untouched")
  assert.equal(freehand({ ...A, hideOtherBuiltins: true }).prompt(""), FREEHAND_ONE_TOOL_PROMPT)
  assert.equal(freehand(A).tools(undefined).tools().length, 2)
})

test("history: drop by id stubs only the chosen results, in batches", async () => {
  const batches: any[] = []
  const m = model([bash("c1", "echo one"), bash("c2", "echo two"), { toolCalls: [{ id: "h1", name: "history", arguments: { drop: ["c1"] } }] }, bash("c3", "echo three"), bash("c4", "echo four"), bash("c5", "echo five"), { content: "done" }])
  const client = createInProcessClient({ model: "m", generate: m.generate, maxTurns: 20 }).withHarness(freehand({ ...A, pruneEveryTurns: 6, onPrune: (e) => batches.push(e) }))
  await client.run("go", { toolkit: await emptyTk() })
  // model calls: 1..7. drop queued after call 3; batch boundary is call 6 (6 - 0 >= 6)
  for (const n of [3, 4]) assert.match(toolMsgs(m.seen[n])["c1"], /one/, "not yet applied on call " + (n + 1))
  const t6 = toolMsgs(m.seen[5])
  assert.equal(t6.c1, "[pruned by model: call c1]"); assert.match(t6.c2, /two/)
  assert.deepEqual(batches.map((b) => b.stubbed), [["c1"]])
  assert.equal(toolMsgs(m.seen[6]).c1, "[pruned by model: call c1]", "stays stubbed so the prefix is stable")
  assert.equal(batches.length, 1)
  // a history call with nothing to drop is an error; pruneEveryTurns=1 applies on the very next call
  const m2 = model([bash("c1", "echo one"), { toolCalls: [{ id: "h", name: "history", arguments: {} }] }, { content: "done" }])
  await createInProcessClient({ model: "m", generate: m2.generate }).withHarness(freehand({ ...A, pruneEveryTurns: 1 })).run("go", { toolkit: await emptyTk() })
  assert.match(toolMsgs(m2.seen[2]).h, /nothing to drop/)
  // exported building blocks
  const h = new History(1)
  assert.deepEqual(freehandTools({ ...A }, h).map((t) => t.name), ["bash", "history"])
  assert.ok(historyHook(h).beforeLLM)
})

test("afterTool sees the history call id and the ids the model dropped", async () => {
  const audit: any[] = []
  const hooks: Hooks = { afterTool: (ev) => { if (ev.name === "history") audit.push({ id: ev.id, md: ev.result.metadata }) } }
  const m = model([bash("c1", "echo one"), { toolCalls: [{ id: "hist-9", name: "history", arguments: { drop: ["c1", " "] } }] }, { content: "done" }])
  await createInProcessClient({ model: "m", generate: m.generate, hooks }).withHarness(freehand(A)).run("go", { toolkit: await emptyTk() })
  assert.deepEqual(audit, [{ id: "hist-9", md: { history: { drop: ["c1"], pruneAll: false } } }])
})

test("prompt modes: append (default), prepend, replace; custom text", () => {
  assert.equal(freehand(A).prompt("HOST"), "HOST\n\n" + FREEHAND_ADAPTER_PROMPT)
  assert.equal(freehand({ ...A, promptMode: "prepend" }).prompt("HOST"), FREEHAND_ADAPTER_PROMPT + "\n\nHOST")
  assert.equal(freehand({ ...A, promptMode: "replace" }).prompt("HOST"), FREEHAND_ADAPTER_PROMPT)
  assert.equal(freehand({ ...A, prompt: "MINE" }).prompt(""), "MINE")
})

test("meter: n/a when cache or price fields are missing, cost when the host prices it; never stored", async () => {
  const m = model([bash("c1", "echo one"), bash("c2", "echo two"), { content: "done" }].map((s: any) => ({ ...s, usage: { promptTokens: 2500, completionTokens: 10 } })))
  const lines: string[] = []
  const c = createInProcessClient({ model: "m", generate: m.generate }).withHarness(freehand({ ...A, meter: {} }))
  const r = await c.run("go", { toolkit: await emptyTk() })
  const meterOf = (x: any) => x.messages.filter((q: any) => typeof q.content === "string" && q.content.startsWith("[meter]"))
  assert.equal(meterOf(m.seen[0]).length, 0, "nothing before the first call reported usage")
  for (const x of [m.seen[1], m.seen[2]]) { assert.equal(meterOf(x).length, 1, "exactly one line per request"); assert.equal(x.messages.at(-1), meterOf(x)[0], "always last") }
  lines.push(meterOf(m.seen[1])[0].content)
  assert.equal(lines[0], "[meter] context 2.5k tokens | cache hit n/a | cost n/a")
  assert.ok(r.messages.filter((q: any) => typeof q.content === "string" && q.content.startsWith("[meter]")).length <= 1, "at most the last line stays")
  const m2 = model([bash("c1", "echo one"), { content: "done" }].map((s: any) => ({ ...s, usage: { promptTokens: 1000, completionTokens: 10 } })))
  await createInProcessClient({ model: "m", generate: m2.generate }).withHarness(freehand({ ...A, meter: { cost: (u) => (u.model === "m" ? u.promptTokens * 0.000001 : undefined) } })).run("go", { toolkit: await emptyTk() })
  assert.match(m2.seen[1].messages.at(-1).content, /context 1k tokens \| cache hit n\/a \| cost \$0\.0010$/)
})

test("streaming still emits text deltas and tool events with prune and meter on", async () => {
  let n = 0
  const client = createInProcessClient({
    model: "m",
    generateStream: (_req, emit) => {
      if (n++ === 0) return { toolCalls: [{ id: "c1", name: "bash", arguments: { command: "echo streamed" } }], usage: { promptTokens: 10, completionTokens: 1 } }
      emit({ type: "text", delta: "all " }); emit({ type: "text", delta: "done" })
      return { content: "all done" }
    },
  }).withHarness(freehand({ ...A, meter: {}, pruneEveryTurns: 1 }))
  const evs: any[] = []
  for await (const ev of client.stream("go", { toolkit: await emptyTk() })) evs.push(ev)
  assert.deepEqual(evs.filter((e) => e.type === "text").map((e) => e.delta), ["all ", "done"])
  assert.ok(evs.some((e) => e.type === "tool_call" && e.name === "bash"))
  const res = evs.find((e) => e.type === "tool_result")
  assert.match(res.output, /streamed/)
  assert.equal(evs.at(-1).type, "done")
})

test("a missing shell is a typed error at creation; the trusted warning prints once unless acknowledged; custom shell works", async () => {
  assert.throws(() => freehand({ ...A, shell: ["definitely-not-a-shell-xyz", "-c"] }), (e: any) => e instanceof ShellMissingError && e.shell === "definitely-not-a-shell-xyz" && /shell "definitely-not-a-shell-xyz" not found/.test(e.message))
  const m = model([bash("c1", "echo via-sh"), { content: "done" }])
  await createInProcessClient({ model: "m", generate: m.generate }).withHarness(freehand({ ...A, shell: ["sh", "-c"], dir: "/" })).run("go", { toolkit: await emptyTk() })
  assert.match(toolMsgs(m.seen[1]).c1, /via-sh/)
  const cap = captureStderr()
  try { freehand(A); assert.equal(cap.chunks.length, 0) } finally { cap.restore() }
})

test("registered for doctor listing and lookup by name; keeps host compaction when asked", async () => {
  assert.ok(harnesses().some((h) => h.name === "freehand" && h.api === 1))
  const s = scripted([say("x")])
  const c = createClient({ ...baseOpts(s.fetchImpl), harnessName: "freehand", harnessConfig: A, stopRecovery: true, compactOnOverflow: () => undefined })
  assert.equal((c as any).opts.stopRecovery, false)
  assert.equal((c as any).opts.compactOnOverflow, undefined)
  const keep = createClient({ ...baseOpts(s.fetchImpl), stopRecovery: true }).withHarness(new FreehandAdapter({ ...A, keepHostCompaction: true }))
  assert.equal((keep as any).opts.stopRecovery, true)
  await c.run("hi")
  assert.match(s.sent[0].messages[0].content, /bash/)
  await c.close(); await c.close()
})

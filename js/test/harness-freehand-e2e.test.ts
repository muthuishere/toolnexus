/** freehand's default surface (SPEC §8D, §8D.1): one bash tool, tn-tool bridge, transcript.json, meter. Hermetic: a scripted
 * fetch, real local shell and real FIFOs. Mirrors the behaviour tests of golang/harness/freehand. */
import { strict as assert } from "node:assert"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import test from "node:test"
import { createClient, createToolkit, defineTool, runInfo, partSupported, type Hooks, type Harness } from "../dist/index.js"
import { freehand, FreehandAdapter, freehandWarn, HOOKS_NOTICE, FREEHAND_SYSTEM_PROMPT } from "../dist/harness/freehand.js"
import { say, call, baseOpts } from "./support/harness-mock.ts"

const A = { acknowledgeTrusted: true, hooks: {} as Hooks }
const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), "fh-e2e-"))
const toolNames = (b: any) => (b.tools ?? []).map((t: any) => t.function.name)
const toolContents = (b: any) => b.messages.filter((m: any) => m.role === "tool").map((m: any) => String(m.content))

/** A scripted fetch that can fail a request with a status. */
function script(steps: any[]) {
  const sent: any[] = []
  let i = 0
  const fetchImpl = async (_u: string, init: any) => {
    const req = JSON.parse(init.body)
    sent.push(req)
    const s = steps[Math.min(i++, steps.length - 1)]
    const v = typeof s === "function" ? s(req) : s
    if (v && v.status) return new Response(v.body ?? "bad", { status: v.status })
    return new Response(
      JSON.stringify({ choices: [{ index: 0, message: v, finish_reason: v.tool_calls ? "tool_calls" : "stop" }], usage: { prompt_tokens: 100, completion_tokens: 10, total_tokens: 110 } }),
      { status: 200, headers: { "content-type": "application/json" } },
    )
  }
  return { fetchImpl, sent }
}
const greet = () => defineTool({ name: "greet", description: "Say hello to NAME.", inputSchema: { type: "object", properties: { name: { type: "string" } } }, run: async (a: any) => "hello " + a.name })
async function tkWith(...extra: any[]) {
  const tk = await createToolkit({ builtins: false })
  tk.register(...extra)
  return tk
}

test("the model sees exactly one tool, bash; host tools are reached through tn-tool, gated by the host hooks", async () => {
  const seen: any[] = []
  const s = script([
    call("b1", "bash", { command: "tn-tool list; tn-tool help greet >/dev/null; tn-tool call greet '{\"name\":\"ann\"}'" }),
    say("done"),
  ])
  const hooks: Hooks = { beforeTool: (ev) => { seen.push([ev.name, ev.id, ev.parentId]) } }
  const c = createClient({ ...baseOpts(s.fetchImpl), hooks }).withHarness(freehand({ acknowledgeTrusted: true }))
  const r = await c.run("go", { toolkit: await tkWith(greet()) })
  assert.equal(r.status, "done")
  assert.deepEqual(toolNames(s.sent[0]), ["bash"])
  assert.ok(String(s.sent[0].messages[0].content).startsWith(FREEHAND_SYSTEM_PROMPT.split("\n")[0]))
  const out = toolContents(s.sent[1])[0]
  assert.match(out, /greet/)
  assert.match(out, /hello ann/)
  assert.match(out, /\[exit 0, \d+\.\ds\]$/)
  // the host hook saw bash, then the bridged call with <bash id>.<n> and the bash id as parent
  assert.deepEqual(seen.map((x) => x[0]), ["bash", "greet"])
  assert.equal(seen[1][1], "b1.1")
  assert.equal(seen[1][2], "b1")
  await c.close()
})

test("an explicit hooks option overrides the host hooks for tn-tool calls; a deny blocks the call", async () => {
  const s = script([call("b1", "bash", { command: "tn-tool call greet '{\"name\":\"x\"}'; echo rc=$?" }), say("done")])
  const hooks: Hooks = { beforeTool: (ev) => (ev.name === "greet" ? { result: { output: "denied by policy", isError: true } } : undefined) }
  const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ acknowledgeTrusted: true, hooks }))
  await c.run("go", { toolkit: await tkWith(greet()) })
  const out = toolContents(s.sent[1])[0]
  assert.match(out, /denied by policy/)
  assert.doesNotMatch(out, /hello x/)
  await c.close()
})

test("keepHistoryTool adds history; modelTools keeps named tools as model tools; keepTools restores the 0.32 surface", async () => {
  const a = script([say("x")])
  const c1 = createClient(baseOpts(a.fetchImpl)).withHarness(freehand({ ...A, keepHistoryTool: true, modelTools: ["greet", "nope", "bash"] }))
  await c1.run("go", { toolkit: await tkWith(greet(), defineTool({ name: "other", description: "o", inputSchema: { type: "object", properties: {} }, run: async () => "o" })) })
  assert.deepEqual(toolNames(a.sent[0]).sort(), ["bash", "greet", "history"])
  await c1.close()
  const b = script([say("x")])
  const c2 = createClient(baseOpts(b.fetchImpl)).withHarness(freehand({ ...A, keepTools: true }))
  await c2.run("go", { toolkit: await tkWith(greet()) })
  assert.deepEqual(toolNames(b.sent[0]).sort(), ["bash", "greet", "history"])
  await c2.close()
})

test("transcript.json: written after every turn, resumable from a host stateDir, removed with a private one", async () => {
  const state = tmp()
  try {
    const s = script([call("b1", "bash", { command: "echo hi" }), say("done")])
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, stateDir: state }))
    await c.run("first", { toolkit: await tkWith() })
    const doc = JSON.parse(fs.readFileSync(path.join(state, "transcript.json"), "utf8"))
    assert.deepEqual(doc.items.map((i: any) => i.role), ["user", "user", "assistant", "tool", "note", "assistant", "note"].filter((_, k) => k < doc.items.length))
    assert.ok(doc.items.some((i: any) => i.role === "note" && /^\[harness\] turn 1 \| context 100 tokens/.test(i.text)))
    assert.ok(fs.existsSync(path.join(state, "outputs", "t001_c1.txt")))
    await c.close()
    assert.ok(fs.existsSync(path.join(state, "transcript.json")), "a host stateDir is kept")
    const priv = script([say("x")])
    const a = new FreehandAdapter({ ...A })
    const c2 = createClient(baseOpts(priv.fetchImpl)).withHarness(a)
    await c2.run("p", { toolkit: await tkWith() })
    const p = String(priv.sent[0].messages[0].content).match(/(\/[^\s]*toolnexus-freehand-state-[^\s]*transcript\.json)/)?.[1]
    assert.ok(p && fs.existsSync(p))
    await c2.close()
    assert.ok(!fs.existsSync(p!), "a private state directory is removed on close")
  } finally {
    fs.rmSync(state, { recursive: true, force: true })
  }
})

test("a model edit of transcript.json is adopted for the next request; the host history keeps the original", async () => {
  const state = tmp()
  try {
    const edit = { items: [{ id: "u9", role: "user", parts: [{ type: "text", text: "EDITED HISTORY" }] }] }
    const file = path.join(state, "transcript.json")
    const s = script([call("b1", "bash", { command: `printf '%s' '${JSON.stringify(edit)}' > '${file}'` }), say("done")])
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, stateDir: state }))
    const r = await c.run("ORIGINAL ASK", { toolkit: await tkWith() })
    const req = JSON.stringify(s.sent[1].messages)
    assert.match(req, /EDITED HISTORY/)
    assert.doesNotMatch(req, /ORIGINAL ASK/)
    assert.match(req, /loaded your edited transcript\.json/)
    assert.match(JSON.stringify(r.messages), /ORIGINAL ASK/, "the host conversation keeps the unedited messages")
    await c.close()
  } finally {
    fs.rmSync(state, { recursive: true, force: true })
  }
})

test("a refused edit is reported and the previous transcript is used", async () => {
  const state = tmp()
  try {
    const file = path.join(state, "transcript.json")
    const s = script([call("b1", "bash", { command: `echo '{not json' > '${file}'` }), say("done")])
    const edits: any[] = []
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, stateDir: state, onTranscriptEdit: (e) => edits.push(e) }))
    await c.run("ORIGINAL ASK", { toolkit: await tkWith() })
    assert.match(JSON.stringify(s.sent[1].messages), /ORIGINAL ASK/)
    assert.match(JSON.stringify(s.sent[1].messages), /could not be loaded/)
    assert.equal(edits[0].result, "refused")
    await c.close()
  } finally {
    fs.rmSync(state, { recursive: true, force: true })
  }
})

test("a provider 400 on an edited transcript rolls back and retries once", async () => {
  const state = tmp()
  try {
    const edit = { items: [{ id: "u9", role: "user", parts: [{ type: "text", text: "BROKEN EDIT" }] }] }
    const file = path.join(state, "transcript.json")
    let n = 0
    const s = script([
      call("b1", "bash", { command: `printf '%s' '${JSON.stringify(edit)}' > '${file}'` }),
      (req: any) => (n++ === 0 ? { status: 400, body: "invalid messages" } : say("ok")),
      (req: any) => say("ok"),
    ])
    const events: any[] = []
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, stateDir: state, onTranscriptEdit: (e) => events.push(e.result) }))
    const r = await c.run("ORIGINAL ASK", { toolkit: await tkWith() })
    assert.equal(r.status, "done")
    assert.match(JSON.stringify(s.sent[1].messages), /BROKEN EDIT/)
    const retry = JSON.stringify(s.sent[2].messages)
    assert.ok(!s.sent[2].messages.some((m: any) => m.content === "BROKEN EDIT"), "the edit is gone from the retried request")
    assert.ok(s.sent[1].messages.some((m: any) => m.content === "BROKEN EDIT"))
    assert.match(retry, /ORIGINAL ASK/)
    assert.match(retry, /restored the last accepted version/)
    assert.deepEqual(events, ["adopted", "rolled back"])
    await c.close()
  } finally {
    fs.rmSync(state, { recursive: true, force: true })
  }
})

test("the meter note: cost and window when set, off with noMeter; onMeter receives the line", async () => {
  const lines: string[] = []
  const s = script([call("b1", "bash", { command: "true" }), say("done")])
  const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, contextWindow: 1000, cost: () => 0.5, onMeter: (u) => lines.push(u.line ?? "") }))
  await c.run("go", { toolkit: await tkWith() })
  assert.match(lines[0], /^\[harness\] turn 1 \| context 100 \/ 1,000 tokens \| total in 100 \(cached 0\) out 10 \| \$0\.50 \| \d+\.\d min elapsed$/)
  assert.ok(toolContents(s.sent[1]).length === 1)
  assert.ok(s.sent[1].messages.at(-1).content.startsWith("[harness] turn 1"))
  await c.close()
  const q = script([call("b1", "bash", { command: "true" }), say("done")])
  const c2 = createClient(baseOpts(q.fetchImpl)).withHarness(freehand({ ...A, noMeter: true }))
  await c2.run("go", { toolkit: await tkWith() })
  assert.ok(!JSON.stringify(q.sent[1].messages).includes("[harness] turn"))
  await c2.close()
})

test("bash: tail line, timeout, cap with the full output kept under outputs/", async () => {
  const state = tmp()
  try {
    const s = script([
      call("b1", "bash", { command: "echo out; echo err >&2; exit 4" }),
      call("b2", "bash", { command: "sleep 5", timeout_s: 1 }),
      call("b3", "bash", { command: "yes x | head -c 5000" }),
      say("done"),
    ])
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, stateDir: state, toolOutputMaxChars: 200 }))
    await c.run("go", { toolkit: await tkWith() })
    const t = toolContents(s.sent[3])
    assert.match(t[0], /^out\nerr\n\n\[exit 4, \d+\.\ds\]$/)
    assert.match(t[1], /\[killed after 1s timeout\]$/)
    assert.ok(t[2].length < 5000)
    assert.equal(fs.readFileSync(path.join(state, "outputs", "t001_c1.txt"), "utf8"), "out\nerr\n")
    await c.close()
  } finally {
    fs.rmSync(state, { recursive: true, force: true })
  }
})

test("close does not hang with a call in flight; the bridge directory is removed; close is idempotent", async () => {
  const s = script([call("b1", "bash", { command: "tn-tool call slow '{}'" }), say("done")])
  const slow = defineTool({ name: "slow", description: "s", inputSchema: { type: "object", properties: {} }, run: async (_a: any, ctx: any) => new Promise<string>((res) => ctx?.signal?.addEventListener("abort", () => res("cancelled"), { once: true })) })
  const a = new FreehandAdapter({ ...A })
  const c = createClient(baseOpts(s.fetchImpl)).withHarness(a)
  const p = c.run("go", { toolkit: await tkWith(slow) })
  for (let i = 0; i < 100 && !a.bridgeDir(); i++) await new Promise((r) => setTimeout(r, 20))
  const dir = a.bridgeDir()
  assert.ok(dir && fs.existsSync(dir))
  await new Promise((r) => setTimeout(r, 300))
  const t0 = Date.now()
  await c.close()
  assert.ok(Date.now() - t0 < 5000, "close returned promptly")
  assert.ok(!fs.existsSync(dir))
  await c.close()
  await Promise.race([p.catch(() => undefined), new Promise((r) => setTimeout(r, 5000))])
})

test("excludeEnv removes matching variables from bash's environment", async () => {
  process.env.FH_E2E_SECRET_KEY = "shh"
  try {
    const s = script([call("b1", "bash", { command: 'echo "[$FH_E2E_SECRET_KEY]"' }), say("done")])
    const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ ...A, excludeEnv: ["*SECRET*"] }))
    await c.run("go", { toolkit: await tkWith() })
    assert.match(toolContents(s.sent[1])[0], /^\[\]\n/)
    await c.close()
  } finally {
    delete process.env.FH_E2E_SECRET_KEY
  }
})

test("freehand without hooks prints its notice once; a host maxTurns wins; stop recovery is off unless kept", async () => {
  const cap: string[] = []
  const old = freehandWarn.write
  freehandWarn.write = (s) => void cap.push(s)
  try {
    const { resetFreehandNoticesForTest } = await import("../dist/harness/freehand-adapter.js")
    resetFreehandNoticesForTest()
    freehand({ acknowledgeTrusted: true })
    freehand({ acknowledgeTrusted: true })
    assert.deepEqual(cap, [HOOKS_NOTICE + "\n"])
  } finally {
    freehandWarn.write = old
  }
  const s = script([say("x")])
  const c = createClient({ ...baseOpts(s.fetchImpl), maxTurns: 3, stopRecovery: true }).withHarness(freehand({ ...A, maxTurns: 99 }))
  assert.equal((c as any).opts.maxTurns, 3)
  assert.equal((c as any).opts.stopRecovery, false)
  const k = createClient({ ...baseOpts(s.fetchImpl), stopRecovery: true }).withHarness(freehand({ ...A, keepHostCompaction: true }))
  assert.equal((k as any).opts.stopRecovery, true)
})

// ----------------------------------------------------------------------------- the client seam (SPEC §8D.1)

test("seam: a per-call send override reaches the provider but is never stored", async () => {
  const s = script([say("ok")])
  const hooks: Hooks = { beforeLLM: () => ({ send: [{ role: "user", content: "ONLY ON THE WIRE" }] }) }
  const r = await createClient({ ...baseOpts(s.fetchImpl), hooks }).run("stored prompt")
  assert.deepEqual(s.sent[0].messages, [{ role: "user", content: "ONLY ON THE WIRE" }])
  assert.doesNotMatch(JSON.stringify(r.messages), /ONLY ON THE WIRE/)
  assert.match(JSON.stringify(r.messages), /stored prompt/)
})

test("seam: onRejected is offered once per turn, never for a context overflow, and a retry carries the override", async () => {
  const offered: number[] = []
  const mk = (h: Partial<Harness> & { onRejected: any }): Harness => ({
    tools: (b) => b, prompt: (b) => b, hooks: () => undefined, close: () => {},
    clientOverrides: () => ({ onRejected: h.onRejected }),
  })
  const a = script([{ status: 400, body: "bad" }, say("fixed")])
  const c = createClient(baseOpts(a.fetchImpl)).withHarness(mk({ onRejected: (ev: any) => { offered.push(ev.status); return { send: [{ role: "user", content: "retry" }] } } }))
  const r = await c.run("go")
  assert.equal(r.text, "fixed")
  assert.deepEqual(offered, [400])
  assert.deepEqual(a.sent[1].messages, [{ role: "user", content: "retry" }])
  // answering with nothing, twice in a turn: the second failure takes the usual error path
  const b = script([{ status: 400, body: "bad" }, { status: 400, body: "bad" }])
  let count = 0
  const c2 = createClient(baseOpts(b.fetchImpl)).withHarness(mk({ onRejected: () => { count++; return { send: [{ role: "user", content: "retry" }] } } }))
  await assert.rejects(c2.run("go"))
  assert.equal(count, 1)
  // a context overflow is not offered
  const o = script([{ status: 400, body: "maximum context length exceeded: too many tokens" }, say("x")])
  let overflowOffered = 0
  const c3 = createClient({ ...baseOpts(o.fetchImpl), compactOnOverflow: () => undefined }).withHarness(mk({ onRejected: () => { overflowOffered++ } }))
  await c3.run("go").catch(() => undefined)
  assert.equal(overflowOffered, 0)
})

test("seam: afterLLM carries usage; run info reaches tools and hooks, also across concurrent runs; endRun is synchronous", async () => {
  const usage: any[] = []
  const toolRuns: string[] = []
  const ended: string[] = []
  const probe = defineTool({ name: "probe", description: "p", inputSchema: { type: "object", properties: {} }, run: async () => { await new Promise((r) => setTimeout(r, 20)); toolRuns.push(runInfo()?.id ?? "none"); return "ok" } })
  const harness: Harness = {
    tools: (b) => b, prompt: (b) => b, hooks: () => ({ afterLLM: (ev) => { usage.push(ev.usage) } }), clientOverrides: () => undefined, close: () => {},
    endRun: (run) => { ended.push(run.id) },
  }
  const mkc = () => {
    const s = script([call("p1", "probe", {}), say("done")])
    return createClient({ ...baseOpts(s.fetchImpl), hooks: { beforeLLM: () => { seenInHook.push(runInfo()?.id ?? "none") } } }).withHarness(harness)
  }
  const seenInHook: string[] = []
  const tk = await tkWith(probe)
  const [r1, r2] = await Promise.all([mkc().run("a", { toolkit: tk }), mkc().run("b", { toolkit: tk })])
  assert.equal(r1.status, "done"); assert.equal(r2.status, "done")
  assert.equal(usage[0].promptTokens, 100)
  assert.equal(usage[0].completionTokens, 10)
  assert.equal(new Set(toolRuns).size, 2, "each run's tool saw its own run id: " + toolRuns)
  assert.ok(toolRuns.every((id) => id !== "none") && seenInHook.every((id) => id !== "none"))
  assert.deepEqual(new Set(ended), new Set(toolRuns))
  assert.equal(runInfo(), undefined, "outside a run there is none")
  // endRun runs before run() resolves
  let flag = false
  const s = script([say("x")])
  await createClient(baseOpts(s.fetchImpl)).withHarness({ ...harness, endRun: () => { flag = true } }).run("q")
  assert.equal(flag, true)
})

test("seam: partSupported tells what the style can carry", () => {
  assert.equal(partSupported("openai", { type: "text", text: "x" } as any), true)
  assert.equal(partSupported("openai", { type: "image", mimeType: "image/png", data: "AAAA" } as any), true)
  assert.equal(partSupported("anthropic", { type: "audio", mimeType: "audio/wav", data: "AAAA" } as any), false)
})

test("host hooks reach tn-tool through ClientOptions.harness and withHarness with no adapter hooks: a host beforeTool deny gates the call", async () => {
  for (const how of ["ClientOptions.harness", "withHarness"]) {
    let ran = false
    const guarded = defineTool({ name: "guarded", description: "denied by the host", inputSchema: { type: "object", properties: {} }, run: async () => { ran = true; return "ran" } })
    const hooks: Hooks = { beforeTool: (ev) => (ev.name === "guarded" ? { result: { output: "denied by host policy", isError: true } } : undefined) }
    const s = script([call("c1", "bash", { command: 'tn-tool call guarded 2>&1; echo "rc=$?"' }), say("done")])
    const a = freehand({ acknowledgeTrusted: true })
    const c = how === "withHarness"
      ? createClient({ ...baseOpts(s.fetchImpl), hooks }).withHarness(a)
      : createClient({ ...baseOpts(s.fetchImpl), hooks, harness: a })
    const r = await c.run("go", { toolkit: await tkWith(guarded) })
    assert.equal(r.status, "done", how)
    const out = toolContents(s.sent[s.sent.length - 1])[0]
    assert.match(out, /denied by host policy/, how)
    assert.match(out, /rc=1/, how)
    assert.equal(ran, false, how + ": a denied tool ran")
    await c.close()
  }
})

test("host hooks are per client for one adapter: each run's tn-tool calls pass the hooks of the client running it", async () => {
  let ran = 0
  const guarded = defineTool({ name: "guarded", description: "denied by client A only", inputSchema: { type: "object", properties: {} }, run: async () => { ran++; return "ran" } })
  const deny: Hooks = { beforeTool: (ev) => (ev.name === "guarded" ? { result: { output: "client A denies", isError: true } } : undefined) }
  const a = freehand({ acknowledgeTrusted: true })
  const step = () => [call("c1", "bash", { command: 'tn-tool call guarded 2>&1; echo "rc=$?"' }), say("done")]
  const sA = script(step())
  const sB = script(step())
  const cA = createClient({ ...baseOpts(sA.fetchImpl), hooks: deny, harness: a })
  const cB = createClient(baseOpts(sB.fetchImpl)).withHarness(a) // layered last, no hooks
  const tk = await tkWith(guarded)
  for (const c of [cA, cB]) assert.equal((await c.run("go", { toolkit: tk })).status, "done")
  const outA = toolContents(sA.sent[sA.sent.length - 1])[0]
  const outB = toolContents(sB.sent[sB.sent.length - 1])[0]
  assert.match(outA, /client A denies/)
  assert.match(outA, /rc=1/)
  assert.match(outB, /^ranrc=0\n/, "client B's run must not pass client A's hooks")
  assert.equal(ran, 1, "guarded ran once (client B only)")
  await cA.close()
})

test("modelTools stay model tools beside bash; bash/history in modelTools are ignored; tn-tool list omits them", async () => {
  const mk = (n: string) => defineTool({ name: n, description: n, inputSchema: { type: "object", properties: {} }, run: async () => n + " ran" })
  const s = script([call("c1", "write_plan", {}), call("c2", "bash", { command: "tn-tool list" }), say("done")])
  const c = createClient(baseOpts(s.fetchImpl)).withHarness(freehand({ acknowledgeTrusted: true, modelTools: ["write_plan", "bash", "history", "missing"] }))
  const r = await c.run("go", { toolkit: await tkWith(mk("write_plan"), mk("other_a"), mk("other_b")) })
  assert.equal(r.status, "done")
  assert.equal(toolNames(s.sent[0]).sort().join(","), "bash,write_plan")
  assert.match(JSON.stringify(s.sent[0].messages), /2 more tools are reachable from bash/)
  const last = toolContents(s.sent[s.sent.length - 1])
  assert.equal(last[0], "write_plan ran")
  assert.doesNotMatch(last[1], /write_plan/)
  assert.match(last[1], /other_a/)
  await c.close()
})

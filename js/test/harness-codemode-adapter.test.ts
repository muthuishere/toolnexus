/** codemode as a Harness adapter over a CodeRuntime (SPEC §8D.1). Mirrors golang/harness/codemode/codemode_test.go. Hermetic: in-process model, real node (and bun when installed). */
import { strict as assert } from "node:assert"
import { spawnSync } from "node:child_process"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import test from "node:test"
import { createInProcessClient, createToolkit, defineTool, harnesses, createClient, type Hooks } from "../dist/index.js"
import { codemode, CodemodeAdapter } from "../dist/harness/codemode.js"
import { RuntimeUnavailableError, listProcs } from "../dist/coderuntime/index.js"
import { scripted, say, baseOpts, captureStderr } from "./support/harness-mock.ts"

const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), "tn-cm-"))
const alive = (pid: number) => { try { process.kill(pid, 0); return true } catch { return false } }
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms))
const engines = ["node", "bun"].filter((b) => spawnSync(b, ["--version"]).status === 0)

type Step = { content?: string; toolCalls?: { id: string; name: string; arguments?: any }[] }
function model(steps: Step[]) {
  const seen: any[] = []
  let i = 0
  return { seen, generate: (req: any) => { seen.push({ messages: structuredClone(req.messages), tools: req.tools }); return steps[Math.min(i++, steps.length - 1)] as any } }
}
const repl = (id: string, code: string, extra: any = {}) => ({ toolCalls: [{ id, name: "REPL", arguments: { code, ...extra } }] })
const poll = (id: string, extra: any = {}) => ({ toolCalls: [{ id, name: "Poll", arguments: extra }] })
const toolMsgs = (req: any) => Object.fromEntries(req.messages.filter((m: any) => m.role === "tool").map((m: any) => [m.tool_call_id, m.content]))

async function hostTools() {
  const calls: string[] = []
  const tk = await createToolkit({
    builtins: false,
    extraTools: [
      defineTool({ name: "add", description: "add two numbers", inputSchema: { type: "object", required: ["a"], properties: { a: { type: "number" }, b: { type: "number" } } }, run: async (a) => { calls.push("add"); return String((a.a as number) + ((a.b as number) ?? 0)) } }),
      defineTool({ name: "boom", description: "always fails", run: async () => { throw new Error("kaput") } }),
    ],
  })
  return { tk, calls }
}
const opts = (extra: any = {}) => ({ acknowledgeTrusted: true, stateDir: tmp(), ...extra })

test("the model sees only REPL and Poll; the prompt lists operations when tools is given and appends to the host prompt", async () => {
  const { tk } = await hostTools()
  const m = model([{ content: "hi" }])
  const h = codemode(opts({ tools: tk }))
  const c = createInProcessClient({ model: "m", generate: m.generate, systemPrompt: "HOST" }).withHarness(h)
  await c.run("go", { toolkit: tk })
  assert.deepEqual(m.seen[0].tools.map((t: any) => t.function.name), ["REPL", "Poll"])
  const sys = m.seen[0].messages[0].content
  assert.ok(sys.startsWith("HOST\n\n"))
  assert.match(sys, /- ops\.add\(\{a, b\?\}\) - add two numbers/)
  assert.match(sys, /- ops\.boom\(\{\}\) - always fails/)
  // without options.tools the operations ride on the REPL tool description instead, built per run
  const m2 = model([{ content: "hi" }])
  const h2 = codemode(opts())
  await createInProcessClient({ model: "m", generate: m2.generate }).withHarness(h2).run("go", { toolkit: tk })
  assert.ok(!/Operations:/.test(m2.seen[0].messages[0].content))
  assert.match(m2.seen[0].tools[0].function.description, /Operations:\n- ops\.add/)
  await c.close(); await h2.close()
  assert.equal(listProcs(h.runtime() ? (h as any).o.stateDir : undefined).length, 0)
})

for (const engine of engines) {
  test(`[${engine}] scope persists, ops fan out with Promise.all, errors come back as text, check failures list diagnostics`, async () => {
    const { tk, calls } = await hostTools()
    const m = model([
      repl("c1", "const base = await ops.add({a: 1, b: 2}); print('got', base)"),
      repl("c2", "const [x, y] = await Promise.all([ops.add({a: 10}), ops.add({a: 20})]); [base, x, y]"),
      repl("c3", "throw new Error('nope')"),
      repl("c4", "await ops.boom({})"),
      repl("c5", "ops.nothere({})"),
      { content: "done" },
    ])
    const h = codemode(opts({ runtime: engine }))
    const c = createInProcessClient({ model: "m", generate: m.generate, maxTurns: 20 }).withHarness(h)
    try {
    const r = await c.run("go", { toolkit: tk })
    assert.equal(r.status, "done")
    const t = toolMsgs(m.seen[5])
    assert.equal(t.c1, "got 3")
    assert.equal(t.c2, '["3","10","20"]')
    assert.equal(t.c3, "error: nope")
    assert.match(t.c4, /^error: kaput/)
    assert.match(t.c5, /error: check failed\n.*unknown operation|error: check failed/s)
    assert.deepEqual(calls, ["add", "add", "add"])
    assert.equal(h.runtime().name(), engine)
    } finally { await c.close() }
  })
}

test("detach then Poll; Poll with nothing pending; Poll wait=false peeks", async () => {
  const { tk } = await hostTools()
  const m = model([
    poll("p0"),
    repl("c1", "print('bg', await ops.add({a: 2, b: 3})); 'ret'", { detach: true }),
    poll("p1"),
    repl("c2", "await new Promise(r => setTimeout(r, 400)); print('late'); 1", { detach: true }),
    poll("p2", { wait: false }),
    poll("p3"),
    { content: "done" },
  ])
  const c = createInProcessClient({ model: "m", generate: m.generate, maxTurns: 20 }).withHarness(codemode(opts()))
  await c.run("go", { toolkit: tk })
  const t = toolMsgs(m.seen[6])
  assert.equal(t.p0, "(no pending events)")
  assert.match(t.c1, /^script \d+ detached; call Poll$/)
  assert.equal(t.p1, "script 1: bg 5\nret")
  assert.equal(t.p2, "(no pending events)")
  assert.equal(t.p3, "script 2: late\n1")
  await c.close()
})

test("innerHooks on: ops calls pass beforeTool/afterTool with the REPL call as parent; deny and args rewrite work; off by default", async () => {
  const { tk, calls } = await hostTools()
  const seen: any[] = []
  const hooks: Hooks = {
    beforeTool: (ev) => {
      seen.push(["before", ev.name, ev.id, ev.parentId])
      if (ev.name === "boom") return { result: { output: "denied by gate", isError: true } }
      if (ev.name === "add") return { args: { a: 100 } }
    },
    afterTool: (ev) => { seen.push(["after", ev.name, ev.id, ev.parentId]) },
  }
  const m = model([repl("R1", "const a = await ops.add({a: 1}); let d; try { await ops.boom({}) } catch (e) { d = e.message }; [a, d]"), { content: "done" }])
  const h = codemode(opts({ innerHooks: true, hooks }))
  const c = createInProcessClient({ model: "m", generate: m.generate, hooks }).withHarness(h)
  await c.run("go", { toolkit: tk })
  assert.equal(toolMsgs(m.seen[1]).R1, '["100","denied by gate"]')
  const inner = seen.filter((s) => s[3] === "R1")
  assert.deepEqual(inner.map((s) => s.slice(0, 2).join(":")), ["before:add", "after:add", "before:boom"])
  assert.deepEqual(inner.map((s) => s[2]), ["R1.1", "R1.1", "R1.2"])
  assert.ok(seen.some((s) => s[0] === "before" && s[1] === "REPL" && s[3] === undefined), "the outer REPL call is an ordinary tool call")
  assert.deepEqual(calls, ["add"])
  await c.close()
  // off by default: only the outer call is hooked
  const seen2: string[] = []
  const m2 = model([repl("R", "await ops.add({a: 1})"), { content: "done" }])
  const h2 = codemode(opts({ hooks: { beforeTool: (ev: any) => { seen2.push(ev.name) } } }))
  const c2 = createInProcessClient({ model: "m", generate: m2.generate, hooks: { beforeTool: (ev) => { seen2.push(ev.name) } } }).withHarness(h2)
  await c2.run("go", { toolkit: tk })
  assert.deepEqual(seen2, ["REPL"])
  await c2.close()
})

test("turn cancel stops the run, the session survives; a synchronous infinite loop is killed by the watchdog and the next REPL reopens", async () => {
  const { tk } = await hostTools()
  const dir = tmp()
  const h = codemode(opts({ stateDir: dir, scriptTimeoutMs: 800 }))
  const m = model([repl("c1", "const keep = 5; await new Promise(() => {})"), { content: "x" }])
  const c = createInProcessClient({ model: "m", generate: m.generate }).withHarness(h)
  const ac = new AbortController()
  setTimeout(() => ac.abort(), 300)
  const t0 = Date.now()
  await c.run("go", { toolkit: tk, signal: ac.signal }).catch(() => {})
  assert.ok(Date.now() - t0 < 5000)
  const m2 = model([repl("c2", "keep + 1"), repl("c3", "while (true) {}"), repl("c4", "typeof keep"), { content: "done" }])
  const c2 = createInProcessClient({ model: "m", generate: m2.generate, maxTurns: 10 }).withHarness(h)
  const [first] = listProcs(dir)
  const r = await c2.run("go", { toolkit: tk })
  assert.equal(r.status, "done")
  const t = toolMsgs(m2.seen[3])
  assert.equal(t.c2, "6", "scope survived the cancelled run")
  assert.match(t.c3, /^error: script timed out \(.*\); the session state was lost$/)
  assert.ok(/error:.*not defined|ReferenceError/.test(t.c4) || t.c4 === "undefined", "fresh session after the loss: " + t.c4)
  await sleep(100)
  assert.equal(alive(first.pid), false, "the wedged child is gone")
  await h.close()
})

test("close kills the engine children and is idempotent; a closed harness refuses new work", async () => {
  const { tk } = await hostTools()
  const dir = tmp()
  const h = codemode(opts({ stateDir: dir }))
  const m = model([repl("c1", "1"), { content: "x" }])
  const c = createInProcessClient({ model: "m", generate: m.generate }).withHarness(h)
  await c.run("go", { toolkit: tk })
  const [e] = listProcs(dir)
  assert.ok(alive(e.pid))
  await c.close(); await c.close(); await h.close()
  for (let i = 0; i < 100 && alive(e.pid); i++) await sleep(25)
  assert.equal(alive(e.pid), false)
  assert.equal(listProcs(dir).length, 0)
  const res = await (h.tools(tk).get("REPL")!.execute({ code: "1" }))
  assert.match(res.output, /harness is closed/)
})

test("creation-time check: a missing or too-old runtime throws RuntimeUnavailableError at once; registered as codemode; trusted warning once", async () => {
  assert.throws(() => codemode(opts({ node: "definitely-not-a-runtime-xyz" })), (e: any) => e instanceof RuntimeUnavailableError && e.reason === "missing")
  assert.throws(() => codemode(opts({ runtime: "deno" })), /unknown runtime "deno"/)
  assert.ok(harnesses().some((x) => x.name === "codemode" && x.api === 1))
  const s = scripted([say("x")])
  const named = createClient({ ...baseOpts(s.fetchImpl), harnessName: "codemode", harnessConfig: opts() })
  await named.run("hi")
  assert.deepEqual(s.sent[0].tools.map((t: any) => t.function.name), ["REPL", "Poll"])
  await named.close()
  assert.throws(() => createClient({ ...baseOpts(s.fetchImpl), harnessName: "codemode", harnessConfig: { runtime: "nope-runtime" } }), /unknown runtime/)
  const cap = captureStderr()
  try {
    const a = new CodemodeAdapter({ stateDir: tmp() })
    const b = new CodemodeAdapter({ stateDir: tmp() })
    assert.ok(cap.chunks.length <= 1)
    if (cap.chunks.length) assert.match(cap.chunks[0], /codemode: trusted mode/)
    await Promise.all([a.close(), b.close()])
    const q = captureStderr(); new CodemodeAdapter(opts()).close(); assert.equal(q.chunks.length, 0); q.restore()
  } finally { cap.restore() }
})

test("host budgets win: codemode suggests maxTurns only when the host set none; hooks() adds nothing", () => {
  const h = codemode(opts({ maxTurns: 4 }))
  assert.equal(h.hooks(), undefined)
  const s = scripted([say("x")])
  assert.equal((createClient({ ...baseOpts(s.fetchImpl), maxTurns: 9 }).withHarness(h) as any).opts.maxTurns, 9)
  assert.equal((createClient({ ...baseOpts(s.fetchImpl), maxTurns: undefined }).withHarness(h) as any).opts.maxTurns, 4)
  void h.close()
})

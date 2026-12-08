/** The harness seam (SPEC §8D.1): chainHooks, registry, ClientOverrides, withHarness. Mirrors golang/harness_seam_test.go + harnesstest. */
import { strict as assert } from "node:assert"
import test from "node:test"
import {
  createClient, createInProcessClient, createToolkit, defineTool, chainHooks, registerHarness, harnesses, HARNESS_API,
  UnknownHarnessError, HarnessApiError, type Harness, type Hooks,
} from "../dist/index.js"
import { scripted, say, baseOpts } from "./support/harness-mock.ts"

function fake(over: Partial<Harness> & { name?: string } = {}): Harness & { closed: number } {
  const h: any = {
    closed: 0,
    tools: (b: any) => b,
    prompt: (b: string) => (b ? b + "\n\nHARNESS" : "HARNESS"),
    hooks: () => undefined,
    clientOverrides: () => undefined,
    close() { h.closed++ },
    ...over,
  }
  return h
}

test("chainHooks runs in order, host first, each seeing the previous rewrite", async () => {
  const seen: string[] = []
  const host: Hooks = {
    beforeLLM: (ev) => { seen.push("host.beforeLLM:" + ev.messages.length); return { messages: [...ev.messages, { role: "user", content: "H" }] } },
    afterLLM: () => { seen.push("host.afterLLM") },
    beforeTool: (ev) => { seen.push("host.beforeTool:" + JSON.stringify(ev.args)); return { args: { n: 1 } } },
    afterTool: (ev) => { seen.push("host.afterTool:" + ev.result.output); return { result: { output: "host-rewrote", isError: false } } },
    afterRound: () => ({ inject: ["from-host"] }),
  }
  const mine: Hooks = {
    beforeLLM: (ev) => { seen.push("mine.beforeLLM:" + ev.messages.length) },
    afterLLM: () => { seen.push("mine.afterLLM") },
    beforeTool: (ev) => { seen.push("mine.beforeTool:" + JSON.stringify(ev.args)) },
    afterTool: (ev) => { seen.push("mine.afterTool:" + ev.result.output) },
    afterRound: () => ({ inject: ["from-mine"] }),
  }
  const c = chainHooks(host, undefined, mine)!
  const ov = await c.beforeLLM!({ messages: [1], tools: [], model: "m", turn: 1 })
  assert.equal(ov!.messages!.length, 2)
  await c.afterLLM!({ response: {}, model: "m", turn: 1 })
  const bt = await c.beforeTool!({ name: "t", args: {}, turn: 1 })
  assert.deepEqual(bt!.args, { n: 1 })
  const at = await c.afterTool!({ name: "t", args: {}, result: { output: "orig", isError: false }, turn: 1 })
  assert.equal(at!.result!.output, "host-rewrote")
  const ar = await c.afterRound!({ turn: 1, final: false, text: "", messages: [] })
  assert.deepEqual(ar!.inject, ["from-host", "from-mine"])
  assert.deepEqual(seen, [
    "host.beforeLLM:1", "mine.beforeLLM:2", "host.afterLLM", "mine.afterLLM",
    "host.beforeTool:{}", 'mine.beforeTool:{"n":1}', "host.afterTool:orig", "mine.afterTool:host-rewrote",
  ])
})

test("chainHooks: beforeTool result short-circuits; nil cases", async () => {
  assert.equal(chainHooks(), undefined)
  assert.equal(chainHooks(undefined, null), undefined)
  const one: Hooks = { beforeTool: () => undefined }
  assert.equal(chainHooks(undefined, one), one)
  let later = false
  const c = chainHooks(
    { beforeTool: () => ({ result: { output: "denied", isError: true } }) },
    { beforeTool: () => { later = true } },
  )!
  const r = await c.beforeTool!({ name: "x", args: {}, turn: 1 })
  assert.equal(r!.result!.output, "denied")
  assert.equal(later, false)
})

test("registry: unknown name, API mismatch, listing", () => {
  assert.throws(() => registerHarness("bad-api", 99, () => fake()), (e: any) => e instanceof HarnessApiError && /targets harnessApi 99, this build is 1/.test(e.message))
  registerHarness("zz-seam-test", HARNESS_API, () => fake())
  registerHarness("aa-seam-test", HARNESS_API, () => fake())
  const names = harnesses().map((h) => h.name)
  assert.ok(names.indexOf("aa-seam-test") < names.indexOf("zz-seam-test"), "sorted")
  assert.ok(harnesses().every((h) => h.api === 1))
  assert.throws(() => createClient({ ...baseOpts(scripted([say("x")]).fetchImpl), harnessName: "nope-not-there" }), (e: any) =>
    e instanceof UnknownHarnessError && /unknown harness "nope-not-there"/.test(e.message) && /aa-seam-test/.test(e.message))
  const c = createClient({ ...baseOpts(scripted([say("x")]).fetchImpl), harnessName: "zz-seam-test" })
  assert.ok(c)
})

test("withHarness: prompt appended, tools applied per run, receiver untouched, no harness is byte-identical", async () => {
  const tk = await createToolkit({ builtins: false, extraTools: [defineTool({ name: "host_echo", description: "e", run: async () => "echoed" })] })
  const extra = defineTool({ name: "extra", description: "x", run: async () => "x" })
  const h = fake({ tools: (b: any) => b.mapTools((t: any) => t).register(extra) })
  const plain = scripted([say("a")])
  const base = createClient({ ...baseOpts(plain.fetchImpl), systemPrompt: "HOST" })
  await base.run("go", { toolkit: tk })
  const layered = scripted([say("a")])
  const c2 = createClient({ ...baseOpts(layered.fetchImpl), systemPrompt: "HOST" }).withHarness(h)
  await c2.run("go", { toolkit: tk })
  assert.equal(layered.sent[0].messages[0].content, "HOST\n\nHARNESS")
  assert.deepEqual(layered.sent[0].tools.map((t: any) => t.function.name), ["host_echo", "extra"])
  assert.equal(tk.get("extra"), undefined, "base toolkit not mutated")
  assert.deepEqual(plain.sent[0].tools.map((t: any) => t.function.name), ["host_echo"])
  // the receiver is unchanged and a harness-less withHarness is the same client
  assert.equal(base.withHarness(undefined), base)
  const again = scripted([say("a")])
  const c3 = createClient({ ...baseOpts(again.fetchImpl), systemPrompt: "HOST" })
  c3.withHarness(h)
  await c3.run("go", { toolkit: tk })
  assert.equal(again.raw[0], plain.raw[0], "no harness => byte-identical request body")
})

test("layering applies harnesses in call order and close closes every one, idempotently", async () => {
  const order: string[] = []
  const mk = (n: string) => fake({ prompt: (b: string) => { order.push(n); return b + "|" + n } })
  const a = mk("A"), b = mk("B")
  const s = scripted([say("x")])
  const c = createClient({ ...baseOpts(s.fetchImpl), systemPrompt: "H" }).withHarness(a).withHarness(b)
  await c.run("go")
  assert.equal(s.sent[0].messages[0].content, "H|A|B")
  await c.close(); await c.close()
  assert.equal((a as any).closed, 2) // harness close is called each time; real harnesses are idempotent
  assert.equal((b as any).closed, 2)
})

test("ClientOverrides: host budgets win, compaction/stop-recovery off, onMetric chained host first", async () => {
  const seen: string[] = []
  const h = fake({ clientOverrides: () => ({ disableCompaction: true, disableStopRecovery: true, maxTurns: 3, onMetric: (ev: any) => { if (ev.event === "llm") seen.push("mine") } }) })
  const s = scripted([say("x")])
  let compact = 0
  const host = createClient({
    ...baseOpts(s.fetchImpl), maxTurns: 7, stopRecovery: true, compactOnOverflow: () => { compact++ },
    onMetric: (ev) => { if (ev.event === "llm") seen.push("host") },
  })
  const c = host.withHarness(h)
  const o = (c as any).opts
  assert.equal(o.maxTurns, 7, "host budget wins")
  assert.equal(o.stopRecovery, false)
  assert.equal(o.compactOnOverflow, undefined)
  assert.equal((host as any).opts.stopRecovery, true, "receiver untouched")
  await c.run("go")
  assert.deepEqual(seen, ["host", "mine"])
  // with no host budget the suggestion applies
  const sug = createClient({ ...baseOpts(s.fetchImpl), maxTurns: undefined }).withHarness(h)
  assert.equal((sug as any).opts.maxTurns, 3)
  assert.equal(compact, 0)
})

test("works over an in-process client (option and withHarness) and keeps host hooks", async () => {
  const events: string[] = []
  let sys = ""
  let n = 0
  const generate = (req: any) => {
    sys = req.messages.find((m: any) => m.role === "system")?.content ?? ""
    return n++ === 0 ? { toolCalls: [{ id: "call_1", name: "host_echo", arguments: {} }] } : { content: "done" }
  }
  const tk = await createToolkit({ builtins: false, extraTools: [defineTool({ name: "host_echo", description: "e", run: async () => "echoed" })] })
  const hooks: Hooks = { beforeTool: (ev) => { events.push("host.beforeTool:" + ev.name) }, afterTool: (ev) => { events.push("host.afterTool:" + ev.name) } }
  const mine: Hooks = { beforeTool: (ev) => { events.push("mine.beforeTool:" + ev.name) } }
  const h = fake({ hooks: () => mine })
  const client = createInProcessClient({ model: "m", generate, systemPrompt: "HOST-PROMPT", hooks, harness: h })
  const r = await client.run("go", { toolkit: tk })
  assert.equal(r.status, "done")
  assert.deepEqual(events, ["host.beforeTool:host_echo", "mine.beforeTool:host_echo", "host.afterTool:host_echo"])
  assert.match(sys, /HOST-PROMPT/)
  assert.match(sys, /HARNESS/)
})

test("Toolkit.mapTools shares sources, drops/replaces, and does not mutate the base", async () => {
  const a = defineTool({ name: "a", description: "a", run: async () => "a" })
  const b = defineTool({ name: "b", description: "b", run: async () => "b" })
  const tk = await createToolkit({ builtins: false, extraTools: [a, b] })
  const out = tk.mapTools((t) => (t.name === "a" ? { ...t, description: "A2" } : false))
  assert.deepEqual(out.tools().map((t) => t.name), ["a"])
  assert.equal(out.get("a")!.description, "A2")
  assert.deepEqual(tk.tools().map((t) => t.name), ["a", "b"])
  assert.equal(tk.get("a")!.description, "a")
})

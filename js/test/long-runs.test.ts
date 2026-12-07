/**
 * SPEC §8E long autonomous runs: verify-and-retry, resume + turn-atomic stored history,
 * cacheHitShare on the llm metric, compaction keeps the prefix byte-identical. Hermetic (mock fetch).
 */
import { test } from "node:test"
import assert from "node:assert/strict"
import { agents, createClient, createToolkit, defineTool, type MetricEvent } from "../dist/index.js"

const J = (b: unknown) => new Response(JSON.stringify(b), { status: 200, headers: { "content-type": "application/json" } })
const sse = (lines: unknown[]) =>
  new Response(lines.map((l) => "data: " + JSON.stringify(l) + "\n\n").join("") + "data: [DONE]\n\n", { status: 200, headers: { "content-type": "text/event-stream" } })

type Style = "openai" | "anthropic"
type Step = { text: string } | { call: string }

function respond(style: Style, step: Step, stream: boolean, bodyLen: number): Response {
  const usage = style === "openai" ? { prompt_tokens: bodyLen, completion_tokens: 2, total_tokens: bodyLen + 2 } : { input_tokens: bodyLen, output_tokens: 2 }
  if ("call" in step) {
    if (style === "openai") return J({ choices: [{ message: { role: "assistant", content: null, tool_calls: [{ id: "c" + bodyLen, type: "function", function: { name: step.call, arguments: "{}" } }] }, finish_reason: "tool_calls" }], usage })
    return J({ content: [{ type: "tool_use", id: "c" + bodyLen, name: step.call, input: {} }], stop_reason: "tool_use", usage })
  }
  if (!stream) {
    return style === "openai"
      ? J({ choices: [{ message: { role: "assistant", content: step.text }, finish_reason: "stop" }], usage })
      : J({ content: [{ type: "text", text: step.text }], stop_reason: "end_turn", usage })
  }
  return style === "openai"
    ? sse([{ choices: [{ delta: { content: step.text } }] }, { choices: [{ delta: {}, finish_reason: "stop" }], usage }])
    : sse([
        { type: "message_start", message: { usage: { input_tokens: bodyLen, output_tokens: 1 } } },
        { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } },
        { type: "content_block_delta", index: 0, delta: { type: "text_delta", text: step.text } },
        { type: "content_block_stop", index: 0 },
        { type: "message_delta", delta: { stop_reason: "end_turn" }, usage: { output_tokens: 2 } },
        { type: "message_stop" },
      ])
}

function mock(style: Style, steps: Step[], opts: Record<string, unknown> = {}) {
  const bodies: any[] = []
  const raw: string[] = []
  let i = 0
  const client = createClient({
    baseUrl: "http://mock.invalid", style, model: "m", apiKey: "YOUR_KEY_HERE",
    fetch: (async (_u: any, init: any) => {
      raw.push(init.body)
      const b = JSON.parse(init.body)
      bodies.push(b)
      return respond(style, steps[Math.min(i++, steps.length - 1)], b.stream === true, init.body.length)
    }) as any,
    ...opts,
  } as any)
  return { client, bodies, raw }
}

const emptyTk = () => createToolkit({ builtins: false })
const noop = defineTool({ name: "noop", description: "noop", inputSchema: { type: "object", properties: {} }, run: async () => "ok" })
async function runVia(mode: "run" | "stream", client: any, prompt: string, tk: any) {
  if (mode === "run") return client.run(prompt, { toolkit: tk })
  let r: any
  for await (const ev of client.stream(prompt, { toolkit: tk })) if (ev.type === "done") r = ev.result
  return r
}
const userTexts = (b: any) => b.messages.filter((m: any) => m.role === "user").map((m: any) => (typeof m.content === "string" ? m.content : JSON.stringify(m.content)))

// ---- verify-and-retry, all four loops ----
for (const style of ["openai", "anthropic"] as Style[]) {
  for (const mode of ["run", "stream"] as const) {
    test(`verify: fail twice then pass (${style} ${mode})`, async () => {
      let n = 0
      const seen: number[] = []
      const { client, bodies } = mock(style, [{ text: "a1" }, { text: "a2" }, { text: "a3" }], {
        maxTurns: 6,
        verify: ({ text, turn }: any) => { seen.push(turn); return ++n < 3 ? { ok: false, output: "red " + text } : { ok: true, output: "green" } },
      })
      const r = await runVia(mode, client, "go", await emptyTk())
      assert.equal(r.status, "done")
      assert.equal(r.text, "a3")
      assert.deepEqual(r.verify, { passed: true, retries: 2, output: "green" })
      assert.equal(r.turns, 3)
      assert.deepEqual(seen, [0, 1, 2])
      assert.ok(userTexts(bodies[1]).includes("red a1"))
      assert.ok(userTexts(bodies[2]).includes("red a2"))
    })

    test(`verify: retries exhausted -> incomplete/verify (${style} ${mode})`, async () => {
      const { client } = mock(style, [{ text: "x" }], { maxTurns: 10, maxVerifyRetries: 2, verify: () => ({ ok: false, output: "nope" }) })
      const r = await runVia(mode, client, "go", await emptyTk())
      assert.equal(r.status, "incomplete")
      assert.equal(r.limit, "verify")
      assert.equal(r.resumable, true)
      assert.deepEqual(r.verify, { passed: false, retries: 2, output: "nope" })
      assert.equal(r.turns, 3)
    })

    test(`verify: works on the last allowed turn (${style} ${mode})`, async () => {
      const ok = mock(style, [{ text: "x" }], { maxTurns: 1, verify: () => ({ ok: true, output: "" }) })
      const r1 = await runVia(mode, ok.client, "go", await emptyTk())
      assert.equal(r1.status, "done")
      assert.equal(r1.verify.passed, true)
      const bad = mock(style, [{ text: "x" }], { maxTurns: 1, verify: () => ({ ok: false, output: "no" }) })
      const r2 = await runVia(mode, bad.client, "go", await emptyTk())
      assert.equal(r2.status, "incomplete")
      assert.equal(r2.limit, "verify")
      assert.equal(r2.verify.retries, 0)
      assert.equal(bad.bodies.length, 1)
    })
  }
}

test("verify: a throw counts as ok:false with the error text", async () => {
  let n = 0
  const { client, bodies } = mock("openai", [{ text: "x" }], { verify: async () => { if (n++ === 0) throw new Error("boom"); return { ok: true } } })
  const r = await client.run("go", { toolkit: await emptyTk() })
  assert.equal(r.status, "done")
  assert.equal(r.verify.retries, 1)
  assert.ok(userTexts(bodies[1]).includes("boom"))
})

test("verify: runs only when the model stops without tool calls", async () => {
  let calls = 0
  const { client } = mock("openai", [{ call: "noop" }, { call: "noop" }, { text: "done" }], { verify: () => { calls++; return { ok: true } } })
  const tk = (await emptyTk()).register(noop)
  const r = await client.run("go", { toolkit: tk })
  assert.equal(calls, 1)
  assert.equal(r.verify.passed, true)
})

test("absent verify: byte-identical requests, no verify/conversationId fields", async () => {
  const plain = mock("openai", [{ call: "noop" }, { text: "fin" }])
  const withV = mock("openai", [{ call: "noop" }, { text: "fin" }], { verify: () => ({ ok: true }) })
  const r0 = await plain.client.run("go", { toolkit: (await emptyTk()).register(noop) })
  const r1 = await withV.client.run("go", { toolkit: (await emptyTk()).register(noop) })
  assert.deepEqual(plain.raw, withV.raw)
  assert.equal("verify" in r0, false)
  assert.equal("conversationId" in r0, false)
  assert.equal(r0.status, "done")
  assert.equal(r0.resumable, false)
  assert.equal(r1.text, r0.text)
})

// ---- resume + turn-atomic history ----
function atomic(messages: any[]): void {
  for (let i = 0; i < messages.length; i++) {
    const m = messages[i]
    if (m.role === "assistant" && Array.isArray(m.tool_calls) && m.tool_calls.length) {
      const got = new Set<string>()
      for (let j = i + 1; j < messages.length && messages[j].role === "tool"; j++) got.add(messages[j].tool_call_id)
      for (const c of m.tool_calls) assert.ok(got.has(c.id), "assistant tool call " + c.id + " stored without its result")
    }
  }
}

test("resume: maxTurns stop persists history; same id continues", async () => {
  const { client, bodies } = mock("openai", [{ call: "noop" }, { call: "noop" }, { text: "finished" }], { maxTurns: 2 })
  const tk = (await emptyTk()).register(noop)
  const r1 = await client.ask("long job", { toolkit: tk, id: "job" })
  assert.equal(r1.status, "incomplete")
  assert.equal(r1.limit, "maxTurns")
  assert.equal(r1.resumable, true)
  assert.equal(r1.conversationId, "job")
  const stored = (await client.conversationStore().get("job")) ?? []
  assert.deepEqual(stored, r1.messages)
  atomic(stored)
  const r2 = await client.ask("continue", { toolkit: tk, id: "job" })
  assert.equal(r2.status, "done")
  assert.equal(r2.resumable, false)
  assert.equal(r2.conversationId, "job")
  assert.ok(userTexts(bodies[2]).includes("long job") && userTexts(bodies[2]).includes("continue"))
})

test("resume: verify stop persists and streaming carries conversationId", async () => {
  const { client } = mock("openai", [{ text: "x" }], { maxTurns: 10, maxVerifyRetries: 0, verify: () => ({ ok: false, output: "no" }) })
  let r: any
  for await (const ev of client.stream("go", { toolkit: await emptyTk(), id: "v1" })) if (ev.type === "done") r = ev.result
  assert.equal(r.limit, "verify")
  assert.equal(r.conversationId, "v1")
  assert.equal(((await client.conversationStore().get("v1")) ?? []).length, r.messages.length)
  assert.equal("conversationId" in (await client.run("x", { toolkit: await emptyTk() })), false)
})

for (const style of ["openai", "anthropic"] as Style[]) {
  test(`atomic: a cancel mid-turn never stores a tool call without its results (${style})`, async () => {
    const ac = new AbortController()
    const slow = defineTool({ name: "slow", description: "slow", inputSchema: { type: "object", properties: {} }, run: async () => { ac.abort(); await new Promise(() => {}); return "never" } })
    const { client } = mock(style, [{ call: "noop" }, { call: "slow" }, { text: "unreached" }])
    const tk = (await emptyTk()).register(noop, slow)
    await assert.rejects(client.ask("go", { toolkit: tk, id: "c", signal: ac.signal }))
    const stored = (await client.conversationStore().get("c")) ?? []
    assert.ok(stored.length > 0)
    if (style === "openai") atomic(stored)
    else {
      for (let i = 0; i < stored.length; i++) {
        const uses = Array.isArray(stored[i].content) && stored[i].role === "assistant" ? stored[i].content.filter((b: any) => b.type === "tool_use") : []
        if (!uses.length) continue
        const res = new Set((stored[i + 1]?.content ?? []).filter((b: any) => b.type === "tool_result").map((b: any) => b.tool_use_id))
        for (const u of uses) assert.ok(res.has(u.id), "tool_use " + u.id + " stored without its result")
      }
    }
  })
}

test("atomic: a failing LLM call mid-run stores only whole turns", async () => {
  let i = 0
  const client = createClient({
    baseUrl: "http://mock.invalid", style: "openai", model: "m", apiKey: "YOUR_KEY_HERE", retries: 0,
    fetch: (async (_u: any, init: any) => (i++ < 1 ? respond("openai", { call: "noop" }, false, init.body.length) : new Response("bad", { status: 400 }))) as any,
  } as any)
  const tk = (await emptyTk()).register(noop)
  await assert.rejects(client.ask("go", { toolkit: tk, id: "f" }))
  atomic((await client.conversationStore().get("f")) ?? [])
})

// ---- cacheHitShare ----
async function llmEvent(style: Style, usage: object, stream = false) {
  const events: MetricEvent[] = []
  const client = createClient({
    baseUrl: "http://mock.invalid", style, model: "m", apiKey: "YOUR_KEY_HERE", onMetric: (e: MetricEvent) => events.push(e),
    fetch: (async () => stream
      ? sse(style === "openai" ? [{ choices: [{ delta: { content: "hi" } }] }, { choices: [{ delta: {}, finish_reason: "stop" }], usage }] : [
        { type: "message_start", message: { usage } },
        { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } },
        { type: "content_block_delta", index: 0, delta: { type: "text_delta", text: "hi" } },
        { type: "content_block_stop", index: 0 },
        { type: "message_delta", delta: { stop_reason: "end_turn" }, usage: { output_tokens: 1 } },
        { type: "message_stop" }])
      : J(style === "openai" ? { choices: [{ message: { role: "assistant", content: "hi" }, finish_reason: "stop" }], usage } : { content: [{ type: "text", text: "hi" }], stop_reason: "end_turn", usage })) as any,
  } as any)
  await runVia(stream ? "stream" : "run", client, "x", await emptyTk())
  return events.find((e) => e.event === "llm") as Extract<MetricEvent, { event: "llm" }>
}

test("cacheHitShare: openai = cached / prompt", async () => {
  assert.equal((await llmEvent("openai", { prompt_tokens: 1000, completion_tokens: 1, total_tokens: 1001, prompt_tokens_details: { cached_tokens: 900 } })).cacheHitShare, 0.9)
  assert.equal((await llmEvent("openai", { prompt_tokens: 1000, completion_tokens: 1, total_tokens: 1001, prompt_tokens_details: { cached_tokens: 900 } }, true)).cacheHitShare, 0.9)
})
test("cacheHitShare: anthropic = read / (prompt + read + write)", async () => {
  const u = { input_tokens: 100, output_tokens: 1, cache_read_input_tokens: 800, cache_creation_input_tokens: 100 }
  assert.equal((await llmEvent("anthropic", u)).cacheHitShare, 0.8)
  assert.equal((await llmEvent("anthropic", u, true)).cacheHitShare, 0.8)
})
test("cacheHitShare: 0 with no cache data and on error", async () => {
  assert.equal((await llmEvent("openai", { prompt_tokens: 10, completion_tokens: 1, total_tokens: 11 })).cacheHitShare, 0)
  const events: MetricEvent[] = []
  const client = createClient({ baseUrl: "http://mock.invalid", style: "openai", model: "m", apiKey: "YOUR_KEY_HERE", retries: 0, onMetric: (e: MetricEvent) => events.push(e), fetch: (async () => new Response("x", { status: 400 })) as any } as any)
  await assert.rejects(client.run("x", { toolkit: await emptyTk() }))
  const e = events.find((x) => x.event === "llm") as any
  assert.equal(e.status, "error")
  assert.equal(e.cacheHitShare, 0)
})

// ---- compaction keeps the system + tools prefix byte-identical ----
test("compaction: system prompt and tools prefix stay byte-identical across compacted turns", async () => {
  const big = defineTool({ name: "big", description: "big", inputSchema: { type: "object", properties: {} }, run: async () => "payload ".repeat(400) })
  const steps: Step[] = [...Array.from({ length: 6 }, () => ({ call: "big" }) as Step), { text: "end" }]
  const { client, bodies } = mock("openai", steps, {
    maxTurns: 12, systemPrompt: "You are stable.",
    hooks: { beforeLLM: agents.compactor({ maxTokens: 1500, keepTail: 600, summarize: (older: any[]) => "summary of " + older.length }) },
  })
  const tk = (await emptyTk()).register(big, noop)
  const r = await client.run("go", { toolkit: tk })
  assert.equal(r.status, "done")
  assert.ok(bodies.some((b) => JSON.stringify(b.messages).includes("summary of")), "compaction must have fired")
  const sys0 = JSON.stringify(bodies[0].messages[0])
  const tools0 = JSON.stringify(bodies[0].tools)
  for (const b of bodies) {
    assert.equal(JSON.stringify(b.messages[0]), sys0)
    assert.equal(JSON.stringify(b.tools), tools0)
  }
})

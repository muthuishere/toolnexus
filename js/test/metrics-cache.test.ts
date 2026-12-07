/**
 * #261 item 1: the "llm" metric event and Prometheus output carry per-call cache tokens.
 * Hermetic (mock fetch, no network).
 */
import { test } from "node:test"
import assert from "node:assert/strict"
import { createClient, createToolkit, type MetricEvent } from "../dist/index.js"

const J = (b: unknown) => new Response(JSON.stringify(b), { status: 200, headers: { "content-type": "application/json" } })
const SSE = (lines: unknown[]) =>
  new Response(lines.map((l) => "data: " + JSON.stringify(l) + "\n\n").join("") + "data: [DONE]\n\n", { status: 200, headers: { "content-type": "text/event-stream" } })

function anthropicBody(usage: object) { return { content: [{ type: "text", text: "hi" }], stop_reason: "end_turn", usage } }
function openaiBody(usage: object) { return { choices: [{ message: { role: "assistant", content: "hi" }, finish_reason: "stop" }], usage } }

async function run(style: "openai" | "anthropic", respond: (stream: boolean) => Response, stream = false) {
  const events: MetricEvent[] = []
  const client = createClient({
    baseUrl: "http://mock.invalid", style, model: "m", apiKey: "YOUR_KEY_HERE",
    fetch: (async (_u: any, init: any) => respond(JSON.parse(init.body).stream === true)) as any,
    onMetric: (e: MetricEvent) => events.push(e),
  } as any)
  const tk = await createToolkit({ builtins: false })
  if (stream) { for await (const _ of client.stream("x", { toolkit: tk })) { /* drain */ } } else await client.run("x", { toolkit: tk })
  const llm = events.find((e) => e.event === "llm") as Extract<MetricEvent, { event: "llm" }>
  return { llm, prom: client.metrics() }
}

test("metrics: anthropic cache tokens on llm event + Prometheus", async () => {
  const { llm, prom } = await run("anthropic", () => J(anthropicBody({ input_tokens: 100, output_tokens: 5, cache_read_input_tokens: 900, cache_creation_input_tokens: 40 })))
  assert.equal(llm.promptTokens, 100)
  assert.equal(llm.cacheReadTokens, 900)
  assert.equal(llm.cacheWriteTokens, 40)
  assert.match(prom, /type="cache_read"\} 900/)
  assert.match(prom, /type="cache_write"\} 40/)
})

test("metrics: openai cached_tokens (included in promptTokens)", async () => {
  const { llm, prom } = await run("openai", () => J(openaiBody({ prompt_tokens: 1000, completion_tokens: 5, total_tokens: 1005, prompt_tokens_details: { cached_tokens: 900 } })))
  assert.equal(llm.promptTokens, 1000)
  assert.equal(llm.cacheReadTokens, 900)
  assert.equal(llm.cacheWriteTokens, 0)
  assert.match(prom, /type="cache_read"\} 900/)
  assert.doesNotMatch(prom, /cache_write/)
})

test("metrics: no cache data -> zeros and no cache_ series", async () => {
  const { llm, prom } = await run("openai", () => J(openaiBody({ prompt_tokens: 10, completion_tokens: 2, total_tokens: 12 })))
  assert.equal(llm.cacheReadTokens, 0)
  assert.equal(llm.cacheWriteTokens, 0)
  assert.doesNotMatch(prom, /cache_/)
})

test("metrics: streaming anthropic reports per-call cache delta", async () => {
  const { llm, prom } = await run("anthropic", () => SSE([
    { type: "message_start", message: { usage: { input_tokens: 100, output_tokens: 1, cache_read_input_tokens: 900, cache_creation_input_tokens: 40 } } },
    { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } },
    { type: "content_block_delta", index: 0, delta: { type: "text_delta", text: "hi" } },
    { type: "content_block_stop", index: 0 },
    { type: "message_delta", delta: { stop_reason: "end_turn" }, usage: { output_tokens: 5 } },
    { type: "message_stop" },
  ]), true)
  assert.equal(llm.cacheReadTokens, 900)
  assert.equal(llm.cacheWriteTokens, 40)
  assert.match(prom, /type="cache_read"\} 900/)
})

test("metrics: streaming openai cached_tokens", async () => {
  const { llm } = await run("openai", () => SSE([
    { choices: [{ delta: { content: "hi" } }] },
    { choices: [{ delta: {}, finish_reason: "stop" }], usage: { prompt_tokens: 1000, completion_tokens: 5, total_tokens: 1005, prompt_tokens_details: { cached_tokens: 900 } } },
  ]), true)
  assert.equal(llm.promptTokens, 1000)
  assert.equal(llm.cacheReadTokens, 900)
})

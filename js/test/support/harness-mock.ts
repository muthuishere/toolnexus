import { strict as assert } from "node:assert"
import test from "node:test"

/** A fetch that replays scripted assistant messages (a function sees the request), and records bodies. */
export function scripted(steps: any[]) {
  const sent: any[] = []
  const raw: string[] = []
  let i = 0
  const fetchImpl = async (_url: string, init: any) => {
    raw.push(init.body)
    const req = JSON.parse(init.body)
    sent.push(req)
    const s = steps[Math.min(i, steps.length - 1)]
    i++
    const message = typeof s === "function" ? s(req) : s
    return new Response(
      JSON.stringify({
        choices: [{ index: 0, message, finish_reason: message.tool_calls ? "tool_calls" : "stop" }],
        usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 },
      }),
      { status: 200, headers: { "content-type": "application/json" } },
    )
  }
  return { fetchImpl, sent, raw }
}
export const say = (content: string) => ({ role: "assistant", content })
export const call = (id: string, name: string, args: any) => ({
  role: "assistant", content: null,
  tool_calls: [{ id, type: "function", function: { name, arguments: JSON.stringify(args) } }],
})
export const baseOpts = (fetchImpl: any) => ({
  baseUrl: "http://scripted.invalid", style: "openai" as const, model: "test-model",
  apiKey: "YOUR_KEY_HERE", fetch: fetchImpl, maxTurns: 10,
})
export function captureStderr() {
  const orig = process.stderr.write.bind(process.stderr)
  const chunks: string[] = []
  ;(process.stderr as any).write = (c: any) => { chunks.push(String(c)); return true }
  return { chunks, restore: () => { (process.stderr as any).write = orig } }
}
void test; void assert

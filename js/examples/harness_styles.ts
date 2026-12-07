// Opt-in harness styles (SPEC 8D), hermetic (no network, no key). Run:
//   npm run build && node --experimental-strip-types examples/harness_styles.ts
//
// A local stub plays an OpenAI-style model. FreehandClient gets bash + history; CodeModeClient gets
// REPL + Poll over a toolkit holding one native tool, add. Codemode needs node on PATH.
import assert from "node:assert"
import http from "node:http"
import { createClient, createToolkit, defineTool } from "toolnexus"
import { FreehandClient } from "toolnexus/harness/freehand"
import { CodeModeClient } from "toolnexus/harness/codemode"

type Reply = Record<string, unknown>
async function stub(replies: Reply[]) {
  const bodies: any[] = []
  const server = http.createServer((req, res) => {
    let raw = ""
    req.on("data", (c) => (raw += c))
    req.on("end", () => {
      bodies.push(JSON.parse(raw))
      const r = replies[bodies.length - 1]
      res.writeHead(200, { "content-type": "application/json" })
      res.end(JSON.stringify({
        choices: [{ message: { content: null, ...r }, finish_reason: r.tool_calls ? "tool_calls" : "stop" }],
        usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
      }))
    })
  })
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r))
  return { server, bodies, baseUrl: `http://127.0.0.1:${(server.address() as any).port}` }
}
const call = (id: string, name: string, args: object) => ({
  tool_calls: [{ id, type: "function", function: { name, arguments: JSON.stringify(args) } }],
})
const toolResult = (b: any) => String(b.messages.filter((m: any) => m.role === "tool").at(-1)?.content)
const clientOpts = (baseUrl: string) => ({ baseUrl, style: "openai" as const, model: "stub", apiKey: "YOUR_KEY_HERE" })

// 1. Freehand: bash + history.
{
  const s = await stub([call("c1", "bash", { command: "echo hi" }), { content: "bash said hi" }])
  const fh = await FreehandClient.create({ client: clientOpts(s.baseUrl), acknowledgeTrusted: true })
  const res = await fh.run("say hi from the shell")
  console.log("freehand tools:", s.bodies[0].tools.map((t: any) => t.function.name).join(", "))
  console.log("freehand answer:", res.text)
  assert.equal(res.text, "bash said hi")
  assert.deepEqual(s.bodies[0].tools.map((t: any) => t.function.name).sort(), ["bash", "history"])
  assert.match(toolResult(s.bodies[1]), /hi/)
  await fh.close()
  s.server.close()
}

// 2. Codemode: REPL + Poll over a toolkit with one native tool.
{
  const s = await stub([call("c1", "REPL", { code: "log(await tools.add({a:2,b:3}))" }), { content: "the sum is 5" }])
  const tk = await createToolkit({
    builtins: false,
    extraTools: [defineTool({
      name: "add", description: "Add two numbers.",
      inputSchema: { type: "object", required: ["a", "b"], properties: { a: { type: "number" }, b: { type: "number" } } },
      run: ({ a, b }) => String(Number(a) + Number(b)),
    })],
  })
  const cm = await CodeModeClient.create({ client: clientOpts(s.baseUrl), tools: tk, acknowledgeTrusted: true })
  const res = await cm.run("add 2 and 3")
  console.log("codemode tools:", s.bodies[0].tools.map((t: any) => t.function.name).join(", "))
  console.log("codemode answer:", res.text)
  assert.equal(res.text, "the sum is 5")
  assert.deepEqual(s.bodies[0].tools.map((t: any) => t.function.name).sort(), ["Poll", "REPL"])
  assert.equal(toolResult(s.bodies[1]).trim(), "5")
  await cm.close()
  await tk.close()
  s.server.close()
}
console.log("ok")

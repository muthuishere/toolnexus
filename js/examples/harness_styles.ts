// Opt-in harness styles (SPEC 8D), hermetic (no network, no real key). Run:
//   npm run build && node --experimental-strip-types examples/harness_styles.ts
//
// A local stub plays an OpenAI-style model. A harness plugs a style onto YOUR client with
// client.withHarness(...): freehand shows the model only bash (other tools via tn-tool), codemode shows the model only REPL + Poll
// (scripts call toolkit tools as ops.<name>(args) and print(...)). Codemode needs node or bun on PATH.
import assert from "node:assert"
import http from "node:http"
import { createClient, createToolkit, defineTool } from "toolnexus"
import { freehand } from "toolnexus/harness/freehand"
import { codemode } from "toolnexus/harness/codemode"

type Reply = Record<string, unknown>
async function stub(replies: Reply[]) {
  const bodies: any[] = []
  let i = 0
  const server = http.createServer((req, res) => {
    let raw = ""
    req.on("data", (c) => (raw += c))
    req.on("end", () => {
      bodies.push(JSON.parse(raw))
      const r = replies[Math.min(i++, replies.length - 1)]
      res.setHeader("content-type", "application/json")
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
const toolNames = (b: any) => b.tools.map((t: any) => t.function.name)
const clientOpts = (baseUrl: string) => ({ baseUrl, style: "openai" as const, model: "stub", apiKey: "YOUR_KEY_HERE" })

// 1. Freehand on the host's client: the model sees ONE tool, bash. The host's other tools stay reachable from
//    bash through tn-tool (here: add), and each such call passes the host's BeforeTool hook like a model call.
{
  const s = await stub([call("c1", "bash", { command: "tn-tool call add '{\"a\":2,\"b\":3}'" }), { content: "bash said 5" }])
  const seen: string[] = []
  const client = createClient({
    ...clientOpts(s.baseUrl),
    systemPrompt: "HOST PROMPT",
    hooks: { beforeTool: (ev) => { seen.push(`${ev.name}:${ev.id}`) } },
  }).withHarness(freehand({ acknowledgeTrusted: true }))
  const tk = await createToolkit({
    builtins: false,
    extraTools: [defineTool({
      name: "add", description: "Add two numbers.",
      inputSchema: { type: "object", required: ["a", "b"], properties: { a: { type: "number" }, b: { type: "number" } } },
      run: ({ a, b }) => String(Number(a) + Number(b)),
    })],
  })
  const res = await client.run("add 2 and 3 from the shell", { toolkit: tk })
  console.log("freehand tools:", toolNames(s.bodies[0]).join(", "))
  console.log("freehand host hook saw:", seen.join(", "))
  console.log("freehand answer:", res.text)
  assert.equal(res.text, "bash said 5")
  assert.deepEqual(toolNames(s.bodies[0]), ["bash"])
  assert.deepEqual(seen, ["bash:c1", "add:c1.1"])
  assert.ok(String(s.bodies[0].messages[0].content).startsWith("HOST PROMPT"))
  assert.match(toolResult(s.bodies[1]), /^5/)
  await client.close()
  await tk.close()
  s.server.close()
}

// 2. Codemode: the model sees only REPL + Poll; the script calls the native add tool as ops.add and prints.
{
  const s = await stub([call("c1", "REPL", { code: "print(await ops.add({a:2,b:3}))" }), { content: "the sum is 5" }])
  const tk = await createToolkit({
    builtins: false,
    extraTools: [defineTool({
      name: "add", description: "Add two numbers.",
      inputSchema: { type: "object", required: ["a", "b"], properties: { a: { type: "number" }, b: { type: "number" } } },
      run: ({ a, b }) => String(Number(a) + Number(b)),
    })],
  })
  const client = createClient(clientOpts(s.baseUrl)).withHarness(codemode({ acknowledgeTrusted: true }))
  const res = await client.run("add 2 and 3", { toolkit: tk })
  console.log("codemode tools:", toolNames(s.bodies[0]).join(", "))
  console.log("codemode answer:", res.text)
  assert.equal(res.text, "the sum is 5")
  assert.deepEqual(toolNames(s.bodies[0]).sort(), ["Poll", "REPL"])
  assert.equal(toolResult(s.bodies[1]).trim(), "5")
  await client.close()
  await tk.close()
  s.server.close()
}
console.log("ok")

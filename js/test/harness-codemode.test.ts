/** CodeModeClient (js/src/harness/codemode.ts): hermetic, scripted LLM, real node subprocess. Mirrors golang/harness/codemode. */
import { strict as assert } from "node:assert"
import test from "node:test"
import { createClient, createToolkit, defineTool } from "../dist/index.js"
import { CodeModeClient } from "../dist/harness/codemode.js"
import { scripted, say, call, baseOpts, captureStderr } from "./support/harness-mock.ts"

async function inner() {
  const calls: string[] = []
  const tk = await createToolkit({ builtins: false })
  tk.register(
    defineTool({ name: "add", description: "add two numbers", inputSchema: { type: "object", properties: { a: { type: "number" }, b: { type: "number" } } },
      run: async (a) => { calls.push("add"); return String((a.a as number) + (a.b as number)) } }),
    defineTool({ name: "boom", description: "always fails", inputSchema: { type: "object", properties: {} }, run: async () => { throw new Error("kaput") } }),
  )
  return { tk, calls }
}
const toolResults = (req: any) => req.messages.filter((m: any) => m.role === "tool").map((m: any) => m.content)
const alive = (pid: number) => { try { process.kill(pid, 0); return true } catch { return false } }

test("codemode: warning printed once, silenced by acknowledgeTrusted", async () => {
  const { tk } = await inner()
  const { fetchImpl } = scripted([say("x")])
  const cap = captureStderr()
  try {
    const a = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true })
    assert.equal(cap.chunks.length, 0)
    const b = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk })
    const c = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk })
    assert.equal(cap.chunks.length, 1)
    assert.match(cap.chunks[0], /codemode: trusted mode/)
    await Promise.all([a.close(), b.close(), c.close()])
  } finally { cap.restore() }
})

test("codemode: model sees exactly REPL + Poll; inner tools only named in the prompt", async () => {
  const { tk } = await inner()
  const { fetchImpl, sent } = scripted([say("hi")])
  const cm = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true })
  await cm.run("go")
  assert.deepEqual(sent[0].tools.map((t: any) => t.function.name), ["REPL", "Poll"])
  assert.match(sent[0].messages[0].content, /Available tools: add, boom$/)
  await cm.close()
})

test("codemode: Promise.all fan-out through RPC to the wrapped toolkit", async () => {
  const { tk, calls } = await inner()
  const code = "const [x,y]=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',x,y)"
  const { fetchImpl, sent } = scripted([call("c1", "REPL", { code }), say("done")])
  const cm = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true })
  const r = await cm.run("go")
  assert.equal(r.status, "done")
  assert.deepEqual(toolResults(sent[1]), ["sum 3 30"])
  assert.equal(calls.length, 2)
  await cm.close()
})

test("codemode: detach:true then Poll; Poll with nothing pending", async () => {
  const { tk } = await inner()
  const code = "log('bg', await tools.add({a:2,b:3}))"
  const { fetchImpl, sent } = scripted([
    call("c1", "Poll", {}), call("c2", "REPL", { code, detach: true }), call("c3", "Poll", {}), say("done"),
  ])
  const cm = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true })
  await cm.run("go")
  assert.deepEqual(toolResults(sent[3]), ["(no pending events)", "script 1 detached; call Poll", "script 1: bg 5"])
  await cm.close()
})

test("codemode: a throwing script and a failing inner tool come back as text", async () => {
  const { tk } = await inner()
  const { fetchImpl, sent } = scripted([
    call("c1", "REPL", { code: "throw new Error('nope')" }),
    call("c2", "REPL", { code: "log(await tools.boom({}))" }),
    say("done"),
  ])
  const cm = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true })
  const r = await cm.run("go")
  assert.equal(r.status, "done")
  const res = toolResults(sent[2])
  assert.equal(res[0], "error: nope")
  assert.match(res[1], /kaput/)
  await cm.close()
})

test("codemode: a hanging script times out and the child is killed (no orphan)", async () => {
  const { tk } = await inner()
  const code = "log('pid', process.pid); setInterval(()=>{},1000); await new Promise(()=>{})"
  const { fetchImpl, sent } = scripted([call("c1", "REPL", { code }), say("done")])
  const cm = await CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, acknowledgeTrusted: true, scriptTimeoutMs: 600 })
  const t0 = Date.now()
  await cm.run("go")
  assert.ok(Date.now() - t0 < 10_000)
  const out = toolResults(sent[1])[0] as string
  assert.match(out, /error: script timed out$/)
  const pid = Number(/pid (\d+)/.exec(out)![1])
  for (let i = 0; i < 50 && alive(pid); i++) await new Promise((r) => setTimeout(r, 20))
  assert.equal(alive(pid), false, "child process must be gone")
  await cm.close()
})

test("codemode: missing runtime is a clear error at construction", async () => {
  const { tk } = await inner()
  const { fetchImpl } = scripted([say("x")])
  await assert.rejects(
    CodeModeClient.create({ client: baseOpts(fetchImpl), tools: tk, node: "definitely-not-a-runtime-xyz", acknowledgeTrusted: true }),
    /codemode: runtime "definitely-not-a-runtime-xyz" not found/,
  )
})

test("codemode: inner calls skip hooks (only the outer REPL call is hooked); default client unchanged", async () => {
  const { tk } = await inner()
  const seen: string[] = []
  const hooks = { beforeTool: (ev: any) => { seen.push(ev.name) } }
  const { fetchImpl } = scripted([call("c1", "REPL", { code: "log(await tools.add({a:1,b:1}))" }), say("done")])
  const cm = await CodeModeClient.create({ client: { ...baseOpts(fetchImpl), hooks }, tools: tk, acknowledgeTrusted: true })
  await cm.run("go")
  assert.ok(seen.includes("REPL"), "outer REPL call is hooked")
  assert.ok(!seen.includes("add"), "inner add must not pass beforeTool: " + JSON.stringify(seen))
  await cm.close()
  // a plain client over the same toolkit still exposes the real tools to the model
  const plain = scripted([say("ok")])
  await createClient(baseOpts(plain.fetchImpl)).run("go", { toolkit: tk })
  assert.deepEqual(plain.sent[0].tools.map((t: any) => t.function.name), ["add", "boom"])
})

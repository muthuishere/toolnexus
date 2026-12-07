// Spike: three opt-in harness styles on the PUBLIC toolnexus JS API only.
//   node spike.mjs freehand | codemode | verify
import http from "node:http"
import { spawn } from "node:child_process"
import { createClient, createToolkit, defineTool } from "../../../js/dist/index.js"

const call = (id, name, args) => ({ role: "assistant", content: null, tool_calls: [{ id, type: "function", function: { name, arguments: JSON.stringify(args) } }] })
const say = (t) => ({ role: "assistant", content: t })

// scripted OpenAI-shaped mock LLM; steps[i](req) -> assistant message
async function mock(steps, sizes) {
  let i = 0
  const srv = http.createServer((rq, rs) => {
    const chunks = []
    rq.on("data", (c) => chunks.push(c))
    rq.on("end", () => {
      const body = Buffer.concat(chunks)
      const req = JSON.parse(body.toString())
      const n = Math.min(i++, steps.length - 1)
      sizes?.push(body.length)
      const msg = steps[n](req)
      rs.setHeader("content-type", "application/json")
      rs.end(JSON.stringify({
        choices: [{ message: msg, finish_reason: msg.tool_calls ? "tool_calls" : "stop" }],
        usage: { prompt_tokens: body.length >> 2, completion_tokens: 10, total_tokens: (body.length >> 2) + 10 },
      }))
    })
  })
  await new Promise((r) => srv.listen(0, "127.0.0.1", r))
  return { url: "http://127.0.0.1:" + srv.address().port, close: () => srv.close() }
}

const client = (url, o = {}) => createClient({ baseUrl: url, style: "openai", model: "mock", apiKey: "YOUR_KEY_HERE", ...o })
const newTK = async (...tools) => (await createToolkit({ builtins: false })).register(...tools)
const tool = (name, description, props, run) => defineTool({ name, description, inputSchema: { type: "object", properties: props }, run })

async function freehand() {
  const big = "noisy-build-log-line\n".repeat(400)
  const script = (prune) => [
    () => call("c1", "bash", { command: "make build" }),
    () => call("c2", "bash", { command: "make test" }),
    ...(prune ? [() => call("c3", "history", { prune: true })] : []),
    () => call("c4", "bash", { command: "echo ok" }),
    () => say("done"),
  ]
  const run = async (prune) => {
    const sizes = []
    const srv = await mock(script(prune), sizes)
    let pruned = false
    const bash = tool("bash", "Run a shell command.", { command: { type: "string" } }, async () => big)
    const hist = tool("history", "Prune stale tool output from your own context.", { prune: { type: "boolean" } }, async () => { pruned = true; return "pruned" })
    const c = client(srv.url, {
      systemPrompt: "You have a shell. Context is yours to manage.", maxTurns: 10,
      hooks: { beforeLLM: (ev) => {
        if (!pruned) return
        const messages = ev.messages.map((m, i) => (m && m.role === "tool" && i < ev.messages.length - 2) ? { ...m, content: "[pruned by model]" } : m)
        return { messages }
      } },
    })
    const res = await c.run("build and test", { toolkit: await newTK(bash, ...(prune ? [hist] : [])) })
    srv.close()
    return { sizes, res }
  }
  const a = await run(false), b = await run(true)
  console.log("default  request bytes per turn:", JSON.stringify(a.sizes), "status", a.res.status)
  console.log("freehand request bytes per turn:", JSON.stringify(b.sizes), "status", b.res.status)
  console.log("last-turn bytes default vs freehand:", a.sizes.at(-1), "vs", b.sizes.at(-1))
}

async function codemode() {
  let tk, next = 0
  const events = [], running = new Set()
  const prelude = `const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});
const log=(...a)=>console.log(a.join(' '));`
  const work = (code) => new Promise((resolve) => {
    const p = spawn("node", ["-e", prelude + "(async()=>{" + code + "\n})().then(()=>process.exit(0))"])
    let out = "", buf = ""
    p.stdout.on("data", async (d) => {
      buf += d
      let k
      while ((k = buf.indexOf("\n")) >= 0) {
        const l = buf.slice(0, k); buf = buf.slice(k + 1)
        if (l.startsWith("@@")) {
          const rpc = JSON.parse(l.slice(2))
          let txt
          try { txt = (await tk.execute(rpc.name, rpc.args)).output } catch (e) { txt = "error: " + e.message }
          p.stdin.write(JSON.stringify({ id: rpc.id, result: txt }) + "\n")
        } else out += l + "\n"
      }
    })
    p.on("close", () => resolve(out))
  })
  const repl = tool("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
    { code: { type: "string" }, detach: { type: "boolean" } },
    async (a) => {
      const sid = ++next
      if (a.detach) {
        const pr = work(a.code).then((o) => { events.push({ sid, o }); running.delete(pr) })
        running.add(pr)
        return "script " + sid + " detached"
      }
      return work(a.code)
    })
  const poll = tool("Poll", "Wait for detached scripts; returns their output.", {}, async () => {
    await Promise.all([...running])
    const s = events.splice(0).map((e) => "script " + e.sid + ": " + e.o.trim())
    return s.join("\n")
  })
  const add = tool("add", "add two numbers", { a: { type: "number" }, b: { type: "number" } }, async (a) => String(a.a + a.b))
  tk = await newTK(repl, poll, add)
  const js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
  const sentTools = []
  const srv = await mock([
    (r) => { sentTools.push((r.tools || []).map((t) => t.function.name)); return call("c1", "REPL", { code: js }) },
    () => call("c2", "REPL", { code: js, detach: true }),
    () => call("c3", "Poll", {}),
    () => say("done"),
  ])
  const c = client(srv.url, { maxTurns: 8, hooks: { beforeLLM: (ev) => ({ messages: ev.messages, tools: ev.tools.filter((t) => t.function?.name !== "add") }) } })
  const res = await c.run("add things", { toolkit: tk })
  for (const m of res.messages) if (m.role === "tool") console.log("tool result:", String(m.content).trim())
  console.log("tools visible to model on turn 1:", JSON.stringify(sentTools[0]))
  console.log("status", res.status, "turns", res.turns)
  srv.close()
}

async function verify() {
  let fails = 2, retries = 0
  const srv = await mock([() => say("first attempt"), () => say("second attempt"), () => say("third attempt")])
  const c = client(srv.url, { maxTurns: 10, hooks: { afterRound: (ev) => {
    if (!ev.final || fails === 0 || retries >= 3) return
    fails--; retries++
    return { inject: ["verify failed (#" + retries + "): tests red, fix and finish"] }
  } } })
  const res = await c.run("do it", { toolkit: await newTK() })
  console.log("verify-retry: status", res.status, "turns", res.turns, "retries", retries, "text", res.text)
  srv.close()

  const loop = []
  for (let i = 0; i < 6; i++) loop.push(() => call("t" + i, "noop", {}))
  loop.push(() => say("finished"))
  const srv2 = await mock(loop)
  const noop = tool("noop", "noop", {}, async () => "ok")
  const c2 = client(srv2.url, { maxTurns: 3 })
  const tk = await newTK(noop)
  const r1 = await c2.ask("long job", { toolkit: tk, id: "job-1" })
  console.log("resume run1: status", r1.status, "limit", r1.limit, "turns", r1.turns)
  const stored = (await c2.conversationStore().get("job-1")) ?? []
  const ids = new Set(stored.filter((m) => m.role === "tool").map((m) => String(m.tool_call_id)))
  let dangling = 0
  for (const m of stored) for (const t of m.tool_calls ?? []) if (!ids.has(String(t.id))) dangling++
  console.log("stored msgs", stored.length, "dangling tool calls", dangling)
  for (let i = 2; i <= 3; i++) {
    try {
      const r = await c2.ask("continue", { toolkit: tk, id: "job-1" })
      console.log("resume run", i, ": status", r.status, "turns", r.turns, "text", r.text)
    } catch (e) { console.log("resume run", i, ": ERROR", e.message) }
  }
  srv2.close()
}

const m = { freehand, codemode, verify }[process.argv[2]]
await m()
process.exit(0)

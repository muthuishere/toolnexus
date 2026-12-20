/** FreehandClient (js/src/harness/freehand.ts): hermetic, scripted LLM, no network. Mirrors golang/harness/freehand. */
import { strict as assert } from "node:assert"
import test from "node:test"
import { createClient, createToolkit, defineTool } from "../dist/index.js"
import { FreehandClient, FREEHAND_SYSTEM_PROMPT_WITH_HISTORY, TRANSCRIPT_PLACEHOLDER } from "../dist/harness/freehand.js"
import { scripted, say, call, baseOpts, captureStderr } from "./support/harness-mock.ts"

test("freehand: trusted-mode warning is silenced by acknowledgeTrusted, printed once otherwise", async () => {
  const cap = captureStderr()
  try {
    const { fetchImpl } = scripted([say("x")])
    const a = await FreehandClient.create({ client: baseOpts(fetchImpl), acknowledgeTrusted: true })
    assert.equal(cap.chunks.length, 0, "acknowledged: silent")
    const b = await FreehandClient.create({ client: baseOpts(fetchImpl) })
    const c = await FreehandClient.create({ client: baseOpts(fetchImpl) })
    assert.equal(cap.chunks.length, 1, "unacknowledged: exactly one warning for the process")
    assert.match(cap.chunks[0], /freehand: trusted mode/)
    await Promise.all([a.close(), b.close(), c.close()])
  } finally { cap.restore() }
})

test("freehand: model sees exactly bash + history and the tiny prompt", async () => {
  const { fetchImpl, sent } = scripted([say("hi")])
  const f = await FreehandClient.create({ client: baseOpts(fetchImpl), acknowledgeTrusted: true })
  const r = await f.run("go")
  assert.equal(r.status, "done")
  assert.deepEqual(sent[0].tools.map((t: any) => t.function.name), ["bash", "history"])
  assert.equal(sent[0].messages[0].role, "system")
  // the pinned prompt (with the history sentence), the transcript path filled in
  const sys: string = sent[0].messages[0].content
  assert.ok(!sys.includes(TRANSCRIPT_PLACEHOLDER) && /transcript\.json/.test(sys))
  assert.equal(sys.split("\n")[0], FREEHAND_SYSTEM_PROMPT_WITH_HISTORY.split("\n")[0])
  assert.deepEqual(sent[0].tools[0].function.parameters.required, ["command"])
  await f.close()
})

test("freehand: bash runs a real command; failures carry the exit marker", async () => {
  const { fetchImpl, sent } = scripted([
    call("c1", "bash", { command: "echo hello-from-bash" }),
    call("c2", "bash", { command: "echo oops; exit 3" }),
    say("done"),
  ])
  const f = await FreehandClient.create({ client: baseOpts(fetchImpl), acknowledgeTrusted: true })
  await f.run("go")
  const tools = sent[2].messages.filter((m: any) => m.role === "tool")
  assert.match(tools[0].content, /^hello-from-bash\n\n\[exit 0, \d+\.\ds\]$/)
  assert.match(tools[1].content, /^oops\n\n\[exit 3, \d+\.\ds\]$/)
  await f.close()
})

test("freehand: prune stubs old tool output, prefix byte-identical, last turn kept, no orphans", async () => {
  const cmd = "yes noisy-build-log-line | head -n 400"
  const fh = scripted([
    call("c1", "bash", { command: cmd }), call("c2", "bash", { command: cmd }),
    call("c3", "history", { prune: true }), call("c4", "bash", { command: "echo ok" }), say("done"),
  ])
  const f = await FreehandClient.create({ client: baseOpts(fh.fetchImpl), acknowledgeTrusted: true })
  const r = await f.run("go")
  assert.equal(r.status, "done")
  assert.equal(fh.sent.length, 5)
  const bytes = fh.raw.map((b) => b.length)
  // the request right after history is far smaller than the one before it
  assert.ok(bytes[3] < bytes[2] / 4, "prune shrinks the next request: " + JSON.stringify(bytes))
  // before prune nothing is stubbed
  assert.ok(!fh.raw[2].includes("[pruned by model"))
  // system + tools prefix byte-identical on every request
  const prefix = (req: any) => JSON.stringify([req.messages[0], req.tools])
  for (const q of fh.sent) assert.equal(prefix(q), prefix(fh.sent[0]))
  // after prune: old outputs stubbed, the last two messages are untouched
  const m3 = fh.sent[3].messages
  assert.equal(m3.filter((m: any) => typeof m.content === "string" && m.content.startsWith("[pruned by model: call ")).length, 2)
  assert.ok(!String(m3.at(-1).content).startsWith("[pruned by model"), "latest tool result (history ack) is live")
  // never orphan: every assistant tool_call still has its tool result with the same id
  for (const q of fh.sent.slice(1)) {
    const ids = new Set(q.messages.filter((m: any) => m.role === "tool").map((m: any) => m.tool_call_id))
    for (const m of q.messages) for (const t of m.tool_calls ?? []) assert.ok(ids.has(t.id), "orphaned " + t.id)
  }
  // the fresh "echo ok" output on turn 5 is inside the last-2 window, so it is kept
  assert.match(fh.sent[4].messages.filter((m: any) => m.role === "tool").at(-1).content, /^ok\n\n\[exit 0, \d+\.\ds\]$/)
  await f.close()
})

test("freehand: default client is unchanged (no hooks, no prune, nothing stubbed)", async () => {
  const { fetchImpl, sent } = scripted([call("c1", "bash", { command: "echo a" }), call("c2", "history", {prune: true}), say("x"), say("x")])
  const tk = await createToolkit({ builtins: false })
  tk.register(defineTool({ name: "bash", description: "d", inputSchema: { type: "object", properties: {} }, run: async () => "out" }),
    defineTool({ name: "history", description: "d", inputSchema: { type: "object", properties: {} }, run: async () => "ok" }))
  await createClient(baseOpts(fetchImpl)).run("go", { toolkit: tk })
  for (const q of sent) assert.ok(!JSON.stringify(q).includes("[pruned by model]"))
})

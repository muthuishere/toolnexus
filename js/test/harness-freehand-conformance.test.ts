/** Shared freehand conformance fixtures (conformance/freehand/*.json, OpenSpec freehand-minimal-default task 3.8).
 * Every case of every file is loaded by relative path and compared byte for byte (deep JSON equality). Go generates
 * the fixtures; this port only reads them. */
import { strict as assert } from "node:assert"
import { spawnSync } from "node:child_process"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import test, { after } from "node:test"
import { fileURLToPath } from "node:url"
import { Toolkit, toOpenAI, toAnthropic, pending, type Hooks, type Tool } from "../dist/index.js"
import { runInfoStore, type RunInfo } from "../dist/runinfo.js"
import { FreehandAdapter, History, Meter, freehandTools, stubText, FREEHAND_ADAPTER_PROMPT, FREEHAND_ONE_TOOL_PROMPT, FREEHAND_SYSTEM_PROMPT, FREEHAND_SYSTEM_PROMPT_WITH_HISTORY } from "../dist/harness/freehand-adapter.js"
import { Bridge, ToolSet } from "../dist/harness/freehand-bridge.js"
import * as T from "../dist/harness/freehand-text.js"
import { RunState, freehandEnv, skillLines } from "../dist/harness/freehand-transcript.js"

const here = path.dirname(fileURLToPath(import.meta.url))
const confDir = path.resolve(here, "../../conformance/freehand")
type Case = { name: string; op?: string; note?: string; input: any; expected: any }
const load = (f: string): { cases: Case[] } => JSON.parse(fs.readFileSync(path.join(confDir, f + ".json"), "utf8"))

// the encoding/json error text no other runtime can reproduce (see the README)
function norm(v: any): any {
  if (typeof v === "string") {
    return v.replace(/(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*/g, (s) => (s.endsWith("not a JSON object") ? s : s.slice(0, s.indexOf(": ") + 2) + "<DETAIL>"))
  }
  if (Array.isArray(v)) return v.map(norm)
  if (v && typeof v === "object") return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, norm(x)]))
  return v
}
const rt = (v: any) => (v === undefined ? undefined : JSON.parse(JSON.stringify(v)))

function suite(file: string, run: (c: Case) => any | Promise<any>) {
  const doc = load(file)
  let pass = 0
  for (const c of doc.cases) {
    test(`${file}: ${c.name}`, async () => {
      const got = norm(rt(await run(c)))
      assert.deepStrictEqual(got, norm(c.expected))
      pass++
    })
  }
  after(() => console.log(`conformance ${file}.json: ${pass}/${doc.cases.length} cases passed`))
}

const confDate = (s: string) => {
  const [y, m, d] = (s || "2026-01-02").split("-").map(Number)
  return new Date(y, m - 1, d, 12).getTime()
}
const pin = (osn: string, now: number, gitRoot: string) => {
  const old = { ...freehandEnv }
  freehandEnv.now = () => now
  freehandEnv.osName = () => osn
  freehandEnv.gitRoot = () => gitRoot
  return () => Object.assign(freehandEnv, old)
}
const A = { acknowledgeTrusted: true }
const confOptions = (m: any = {}) => ({ ...A, keepTools: !!m.keepTools, hideOtherBuiltins: !!m.hideOtherBuiltins, keepHistoryTool: !!m.keepHistoryTool, prompt: m.prompt || undefined, promptMode: m.promptMode || undefined })

// ------------------------------------------------------------------- prompts.json
suite("prompts", async (c) => {
  const i = c.input
  switch (c.op) {
    case "const": {
      const consts: Record<string, string> = {
        SystemPrompt: FREEHAND_SYSTEM_PROMPT, SystemPromptWithHistory: FREEHAND_SYSTEM_PROMPT_WITH_HISTORY, HistorySentence: T.HISTORY_SENTENCE,
        KeepToolsPrompt: FREEHAND_ONE_TOOL_PROMPT, KeepToolsAdapterPrompt: FREEHAND_ADAPTER_PROMPT, BashDescription: T.BASH_DESCRIPTION,
        SkillsHeader: T.SKILLS_HEADER, AttachmentsHeader: T.ATTACHMENTS_HEADER, TranscriptPlaceholder: T.TRANSCRIPT_PLACEHOLDER, HooksNotice: T.HOOKS_NOTICE,
        BashLegacyDescription: freehandTools({}, new History(4))[0].description,
      }
      assert.ok(i.name in consts, "unknown const " + i.name)
      return consts[i.name]
    }
    case "tools_line": return T.toolsLine(i.n, i.servers)
    case "core_text": return new FreehandAdapter(confOptions(i)).coreText()
    case "compose": {
      const o = confOptions(i.options)
      const system = new FreehandAdapter(o).prompt(i.base)
      return i.transcriptPath && !o.keepTools ? system.split(T.TRANSCRIPT_PLACEHOLDER).join(i.transcriptPath) : system
    }
    case "swap_core": return T.swapCore(i.system, i.core, i.repl, i.mode)
    case "tool_definition": {
      const t: Tool = i.name === "bash" ? new FreehandAdapter(A).bashTool() : i.name === "history" ? new History(4).tool() : freehandTools({}, new History(4))[0]
      return { name: t.name, description: t.description, inputSchema: t.inputSchema, openai: toOpenAI([t])[0], anthropic: toAnthropic([t])[0] }
    }
    case "history_tool": {
      const r = await new History(4).tool().execute(i.args)
      return { output: r.output, isError: r.isError, metadata: r.metadata ?? null }
    }
    case "history_stub": return stubText(i.id)
  }
  throw new Error("unknown op " + c.op)
})

// ------------------------------------------------------------------- context_block.json
suite("context_block", (c) => {
  const i = c.input
  const restore = pin(i.os, confDate(i.date), i.gitRoot)
  try {
    const host = { o: {}, shell: [i.shell], workDir: () => i.cwd, coreText: () => "" }
    const st = new RunState(host, i.stateDir, "openai", 0)
    st.info = { skills: skillLines(i.skills), bridged: i.bridgedTools, servers: i.servers }
    return st.contextBlock(i.attachments.map((a: any) => ({ type: a.type ?? "", blob: a.blob, mimeType: a.mimeType, name: a.name, bytes: a.bytes })))
  } finally {
    restore()
  }
})

// ------------------------------------------------------------------- bash_result.json
suite("bash_result", async (c) => {
  const i = c.input
  switch (c.op) {
    case "result": {
      const a = new FreehandAdapter({ ...A, toolOutputMaxChars: i.toolOutputMaxChars })
      const out = i.outputRepeat ? i.outputRepeat.text.repeat(i.outputRepeat.count) + (i.outputRepeat.suffix ?? "") : i.output
      return T.bashResult(out, a.maxChars(), i.outputFile, i.timedOut, i.timeoutSeconds, i.exitCode, i.elapsedMs)
    }
    case "output_file": {
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), "fh-conf-out-"))
      try {
        const st = new RunState({ o: {}, shell: ["sh"], workDir: () => dir, coreText: () => "" }, dir, "openai", 0)
        return i.turns.map((turn: number) => {
          st.meta.calls = turn
          return path.relative(dir, st.saveOutput("x")).split(path.sep).join("/")
        })
      } finally {
        fs.rmSync(dir, { recursive: true, force: true })
      }
    }
    case "run": {
      const a = new FreehandAdapter({ ...A, shell: ["sh", "-c"], toolOutputMaxChars: i.toolOutputMaxChars, defaultTimeoutS: i.defaultTimeoutS })
      const r = await a.bashTool().execute(i.args)
      return { output: r.output.replace(/\[exit (-?\d+), \d+\.\ds\]$/, "[exit $1, <S>s]"), isError: r.isError }
    }
  }
  throw new Error("unknown op " + c.op)
})

// ------------------------------------------------------------------- tn_tool.json
const RUN_TOKEN = "abcdef01"

function confTool(m: any): Tool {
  const res = m.result ?? {}
  return {
    name: m.name, description: m.description ?? "", inputSchema: m.inputSchema ?? (undefined as any), source: m.source || "custom",
    execute: async (args, ctx) => {
      if (res.panic) throw new Error("boom")
      if (res.pending) return pending({ id: "req-1", kind: "approval", prompt: "Need approval" })
      const out: any = { output: res.output ?? "", isError: !!res.isError }
      if (res.echoArgs) out.output = T.compactJSON(args)
      if (res.echoCallId) out.output = ctx?.callId ?? ""
      if (res.parts) out.parts = res.parts.map((p: any) => ({ type: p.type, mimeType: p.mimeType, data: p.dataBase64, name: p.name }))
      return out
    },
  }
}

function confHooks(h: any): Hooks | undefined {
  if (!h) return undefined
  const hooks: Hooks = {}
  if (h.beforeTool) {
    const bt = h.beforeTool
    hooks.beforeTool = (ev) => {
      if (bt.error) throw new Error(bt.error)
      if (bt.describe) return { result: { output: `BeforeTool name=${ev.name} id=${ev.id} parent=${ev.parentId} args=${T.compactJSON(ev.args)}`, isError: false } }
      if (bt.result) return { result: { output: bt.result.output ?? "", isError: !!bt.result.isError } }
      if (bt.args) return { args: bt.args }
    }
  }
  if (h.afterTool) {
    const at = h.afterTool
    hooks.afterTool = () => {
      if (at.error) throw new Error(at.error)
      if (at.output) return { result: { output: at.output, isError: false } }
    }
  }
  return hooks
}

suite("tn_tool", async (c) => {
  const i = c.input
  switch (c.op) {
    case "script": return T.TN_TOOL_SCRIPT
    case "usage": return T.TN_TOOL_USAGE
    case "list_desc": return T.listDesc(i.description)
    case "dispatch": {
      const state = fs.mkdtempSync(path.join(os.tmpdir(), "fh-conf-state-"))
      try {
        const tools: Tool[] = (i.tools ?? []).map(confTool)
        const tk = Toolkit.empty()
        tk.register(...tools)
        const st = new RunState({ o: {}, shell: ["sh"], workDir: () => state, coreText: () => "" }, state, "openai", 0)
        const b = new Bridge(state, { n: 0 })
        b.runs.set(RUN_TOKEN, { signal: new AbortController().signal, set: new ToolSet(tk, tools), parent: i.parent, hooks: confHooks(i.hooks), save: (p) => st.saveToolParts(p) })
        if (i.bridgeClosed) b.ctl.abort()
        let body = i.bodyRaw
        if (!body) {
          const req = i.request
          body = `{"op":"${req.op}","parent":"${i.parent}","run":"${req.run || RUN_TOKEN}"`
          body += `,"name":"${req.name}"`
          if (typeof req.args === "string") body += `,"args":${req.args}`
          body += "}"
        }
        const { status, out } = await b.dispatch(body)
        let code = 0, stream = "stdout"
        if (status === "err") code = 1
        else if (status.startsWith("exit ")) {
          code = Number(status.slice(5))
          stream = "stderr"
        }
        return { status, exitCode: code, stream, output: out.split(state).join("{STATE}") }
      } finally {
        fs.rmSync(state, { recursive: true, force: true })
      }
    }
    case "script_run": {
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), "fh-conf-sh-"))
      try {
        const script = path.join(dir, "tn-tool")
        fs.writeFileSync(script, T.TN_TOOL_SCRIPT, { mode: 0o700 })
        const bridgeDir = path.join(dir, "bridge")
        fs.mkdirSync(bridgeDir, { mode: 0o700 })
        const env: Record<string, string> = { PATH: process.env.PATH ?? "" }
        if (i.bridge === "fifo") {
          const r = spawnSync("mkfifo", [path.join(bridgeDir, "req")])
          assert.equal(r.status, 0)
          env.TOOLNEXUS_BRIDGE = bridgeDir
        } else if (i.bridge === "nofifo") env.TOOLNEXUS_BRIDGE = bridgeDir
        const r = spawnSync("sh", [script, ...(i.args ?? [])], { env, encoding: "utf8" })
        return { exitCode: r.status, stdout: r.stdout, stderr: r.stderr }
      } finally {
        fs.rmSync(dir, { recursive: true, force: true })
      }
    }
  }
  throw new Error("unknown op " + c.op)
})

// ------------------------------------------------------------------- transcript.json and meter.json (sessions)
let runSeq = 0

async function session(i: any): Promise<any> {
  const ctxIn = i.context ?? {}
  const restore = pin(ctxIn.os, confDate(ctxIn.date), ctxIn.gitRoot ?? "")
  const cwd = fs.mkdtempSync(path.join(os.tmpdir(), "fh-conf-cwd-"))
  const state = fs.mkdtempSync(path.join(os.tmpdir(), "fh-conf-state-"))
  try {
    const sub = (v: any) => JSON.parse(JSON.stringify(v).split("{CWD}").join(JSON.stringify(cwd).slice(1, -1)).split("{STATE}").join(JSON.stringify(state).slice(1, -1)))
    const unsub = (v: any) => JSON.parse(JSON.stringify(v).split(JSON.stringify(cwd).slice(1, -1)).join("{CWD}").split(JSON.stringify(state).slice(1, -1)).join("{STATE}"))
    i = sub(i)
    for (const [name, v] of Object.entries<any>(i.files ?? {})) fs.writeFileSync(path.join(cwd, name), Buffer.from(v.base64, "base64"), { mode: 0o600 })
    const style = i.style || "openai"
    const ov = i.options ?? {}
    let curCost: number | undefined
    let edits: any[] = []
    const o: any = {
      ...A, stateDir: state, dir: cwd, noMeter: !!ov.noMeter, contextWindow: ov.contextWindow ?? 0, imageMaxBytes: ov.imageMaxBytes ?? 0,
      keepHistoryTool: !!ov.keepHistoryTool, shell: ["bash", "-lc"], // a real shell to construct; the fixture's name is set below
      onTranscriptEdit: (e: any) => edits.push({ turn: e.turn, when: e.when, itemsBefore: e.itemsBefore, itemsAfter: e.itemsAfter, result: e.result, reason: e.reason }),
    }
    if (ov.cost) o.cost = () => curCost
    const adapter: any = new FreehandAdapter(o)
    // the shell program may be a fixture name that is not installed: only its base name is printed
    ;(adapter as any).shell = [ctxIn.shell || "bash", "-lc"]
    const hooks = adapter.hooks() as Hooks
    const t0 = confDate(ctxIn.date)
    const info = (): RunInfo => ({ id: "conf-" + ++runSeq, conversationId: "", style, signal: new AbortController().signal })
    let ri = info()
    const attach = () => {
      ri = info()
      const st: RunState = adapter.attachRun(ri, Toolkit.empty(), undefined, false)
      assert.ok(st, "no run state")
      st.info = { skills: skillLines(ctxIn.skills ?? []), bridged: ctxIn.bridgedTools ?? 0, servers: ctxIn.servers ?? [] }
      st.start = t0
      return st
    }
    let st = attach()
    const results: any[] = []
    const lines: string[] = []
    for (const step of i.steps) {
      edits = []
      const res: any = {}
      freehandEnv.now = () => t0 + (step.elapsedMs ?? 0)
      await runInfoStore.run(ri, async () => {
        switch (step.do) {
          case "sync":
            if (step.when === "after-round") await hooks.afterRound!({ turn: step.turn, final: false, text: "", messages: step.messages })
            else {
              const ov2: any = await hooks.beforeLLM!({ messages: step.messages, tools: [], model: "m", turn: step.turn })
              if (ov2) res.send = ov2.send
            }
            break
          case "usage": {
            const u = step.usage
            curCost = typeof step.cost === "number" ? step.cost : undefined
            await hooks.afterLLM!({ response: {}, model: "m", turn: 0, usage: { promptTokens: u.prompt, completionTokens: u.completion, totalTokens: u.prompt + u.completion, cacheReadTokens: u.cacheRead, cacheWriteTokens: u.cacheWrite } })
            const line = st.pending?.line ?? ""
            res.line = line
            lines.push(line)
            break
          }
          case "edit":
            fs.writeFileSync(path.join(state, "transcript.json"), typeof step.file === "string" ? step.file : JSON.stringify(step.file, null, 2), { mode: 0o600 })
            break
          case "rejected": {
            const o2 = await adapter.onRejected({ turn: 0, status: step.status, body: step.body, messages: [] })
            res.retried = !!o2
            if (o2) res.send = o2.send
            break
          }
          case "newrun":
            adapter.endRun(ri)
            st = attach()
            break
          default:
            throw new Error("unknown step " + step.do)
        }
      })
      try {
        const tf = JSON.parse(fs.readFileSync(path.join(state, "transcript.json"), "utf8"))
        res.items = tf.items ?? null
      } catch (e) {
        if (fs.existsSync(path.join(state, "transcript.json"))) res.items = "<not JSON>"
      }
      const bdir = path.join(state, "blobs")
      if (fs.existsSync(bdir)) {
        const blobs = fs.readdirSync(bdir).sort().filter((n) => fs.statSync(path.join(bdir, n)).isFile()).map((n) => ({ name: n, bytes: fs.statSync(path.join(bdir, n)).size }))
        if (blobs.length) res.blobs = blobs
      }
      if (edits.length) res.edits = edits
      results.push(unsub(norm(rt(res))))
    }
    return i.project === "lines" ? lines : results
  } finally {
    restore()
    fs.rmSync(cwd, { recursive: true, force: true })
    fs.rmSync(state, { recursive: true, force: true })
  }
}

suite("transcript", (c) => session(c.input))
suite("meter", (c) => {
  if (c.op !== "keeptools_line") return session(c.input)
  const i = c.input
  const m = new Meter(typeof i.cost === "number" ? () => i.cost : i.costUnknown ? () => undefined : undefined)
  if (i.event) {
    const e = i.event
    m.observe({ event: "llm", status: "ok", model: "m", ms: 0, promptTokens: e.prompt ?? 0, completionTokens: e.completion ?? 0, cacheReadTokens: e.cacheRead ?? 0, cacheWriteTokens: e.cacheWrite ?? 0, cacheHitShare: e.cacheHitShare ?? 0 } as any)
  }
  return m.line()
})

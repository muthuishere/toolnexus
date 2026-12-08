/**
 * CodeModeClient: an OPT-IN client style. The model sees only REPL and Poll. Inside REPL every tool
 * of the wrapped toolkit is `tools.<name>(args)`, an RPC (stdio JSON lines, "@@" prefix) to that
 * toolkit's execute, from a node subprocess. Inner calls deliberately skip hooks and permission
 * gating - only the outer REPL call passes them. Built only on the public toolnexus API; import
 * from "toolnexus/harness/codemode" (not re-exported by the package root).
 */
import { spawn } from "node:child_process"
import { accessSync, constants } from "node:fs"
import path from "node:path"
import { createClient, type Client, type ClientOptions, type RunResult } from "../client.js"
import { createToolkit, type Toolkit } from "../toolkit.js"
import { defineTool } from "../native.js"

// SPEC §8D.1: the Harness adapter over a CodeRuntime (node or bun). The CodeModeClient below is the older stand-alone client.
export * from "./codemode-adapter.js"

export const CODEMODE_PROMPT =
  "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: "

export interface CodeModeOptions {
  client: ClientOptions
  /** The real toolkit exposed inside the REPL (MCP, skills, builtins...). */
  tools: Toolkit
  /** The JS runtime binary, default "node". */
  node?: string
  /** Caps one script, default 120000 ms. */
  scriptTimeoutMs?: number
  /** Silences the one-time trusted-mode warning. */
  acknowledgeTrusted?: boolean
}

const prelude = `const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));`

let warned = false

function lookPath(bin: string): boolean {
  const exts = process.platform === "win32" ? ["", ".exe", ".cmd", ".bat"] : [""]
  const dirs = bin.includes("/") || bin.includes(path.sep) ? [""] : (process.env.PATH ?? "").split(path.delimiter)
  for (const d of dirs) for (const e of exts) {
    try {
      accessSync(d ? path.join(d, bin + e) : bin + e, constants.X_OK)
      return true
    } catch {}
  }
  return false
}

export class CodeModeClient {
  private constructor(private readonly c: Client, private readonly front: Toolkit) {}

  static async create(o: CodeModeOptions): Promise<CodeModeClient> {
    if (!o.acknowledgeTrusted && !warned) {
      warned = true
      process.stderr.write(
        "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass beforeTool/afterTool or permission gating; only the outer REPL call does. Set acknowledgeTrusted to silence.\n",
      )
    }
    const node = o.node || "node"
    if (!lookPath(node)) throw new Error(`codemode: runtime "${node}" not found`)
    const limit = o.scriptTimeoutMs && o.scriptTimeoutMs > 0 ? o.scriptTimeoutMs : 120_000
    const events: { id: number; out: string }[] = []
    const running = new Set<Promise<void>>()
    let next = 0

    const runScript = (code: string): Promise<string> =>
      new Promise((resolve) => {
        const ac = new AbortController()
        const p = spawn(node, ["-e", prelude + "(async()=>{" + code + "\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})"], {
          stdio: ["pipe", "pipe", "pipe"],
        })
        let out = ""
        let timedOut = false
        let closed = false
        p.stdin.on("error", () => {})
        const timer = setTimeout(() => {
          timedOut = true
          ac.abort()
          p.kill("SIGKILL")
        }, limit)
        const onLine = (l: string) => {
          if (!l.startsWith("@@")) {
            out += l + "\n"
            return
          }
          let rpc: { id: number; name: string; args?: Record<string, unknown> }
          try {
            rpc = JSON.parse(l.slice(2))
          } catch {
            return
          }
          void (async () => {
            let txt: string
            try {
              txt = (await o.tools.execute(rpc.name, rpc.args ?? {}, { signal: ac.signal })).output
            } catch (e) {
              txt = "error: " + (e instanceof Error ? e.message : String(e))
            }
            if (!closed && !p.stdin.destroyed) p.stdin.write(JSON.stringify({ id: rpc.id, result: txt }) + "\n")
          })()
        }
        // stderr is merged into stdout, as in the reference; each stream keeps its own line buffer.
        for (const s of [p.stdout, p.stderr]) {
          let buf = ""
          s.setEncoding("utf8")
          s.on("data", (d: string) => {
            buf += d
            let k: number
            while ((k = buf.indexOf("\n")) >= 0) {
              const l = buf.slice(0, k)
              buf = buf.slice(k + 1)
              onLine(l)
            }
          })
          s.on("end", () => {
            if (buf) onLine(buf)
            buf = ""
          })
        }
        let spawnErr: Error | undefined
        p.on("error", (e) => (spawnErr = e))
        p.on("close", (code) => {
          closed = true
          clearTimeout(timer)
          ac.abort()
          if (timedOut) out += "error: script timed out\n"
          else if (spawnErr && out.length === 0) out += "error: " + spawnErr.message + "\n"
          else if (code !== 0 && out.length === 0) out += "error: exit status " + code + "\n"
          resolve(out.trim())
        })
      })

    const front = await createToolkit({ builtins: false })
    front.register(
      defineTool({
        name: "REPL",
        description:
          "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
        inputSchema: {
          type: "object",
          required: ["code"],
          properties: { code: { type: "string" }, detach: { type: "boolean" } },
        },
        run: async (a) => {
          const code = String(a.code)
          if (a.detach === true) {
            const id = ++next
            const pr: Promise<void> = runScript(code).then((out) => {
              events.push({ id, out })
              running.delete(pr)
            })
            running.add(pr)
            return `script ${id} detached; call Poll`
          }
          return runScript(code)
        },
      }),
      defineTool({
        name: "Poll",
        description: "Wait for detached scripts to finish and return their output.",
        inputSchema: { type: "object", properties: {} },
        run: async () => {
          await Promise.all([...running])
          const s = events.splice(0).map((e) => `script ${e.id}: ${e.out}`)
          return s.length === 0 ? "(no pending events)" : s.join("\n")
        },
      }),
    )
    const names = o.tools.tools().map((t) => t.name)
    const co: ClientOptions = { ...o.client, systemPrompt: CODEMODE_PROMPT + names.join(", ") }
    return new CodeModeClient(createClient(co), front)
  }

  run(prompt: string, signal?: AbortSignal): Promise<RunResult> {
    return this.c.run(prompt, { toolkit: this.front, ...(signal ? { signal } : {}) })
  }

  close(): Promise<void> {
    return this.front.close()
  }
}

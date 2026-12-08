/**
 * codemode as a Harness adapter (SPEC §8D.1): the model sees only REPL and Poll. Inside REPL every tool of the
 * host's toolkit is an async function `ops.<name>(args)`; scripts keep their top-level declarations between
 * calls, can fan out with Promise.all and can be detached and collected with Poll.
 *
 * It runs over a CodeRuntime (node or bun, one shared protocol-v1 driver), is registered as "codemode", and
 * never replaces the host's hooks or system prompt. Scripts run with the engine's full authority (node and bun
 * are not sandboxes).
 *
 *   const h = codemode({ runtime: "auto", innerHooks: true, hooks: hostHooks, acknowledgeTrusted: true })
 *   const client = createClient(opts).withHarness(h)
 *   await client.close()   // kills the engine children
 */
import { sweepQuiet, createCodeRuntime, CancelledError, SessionLostError, diagnosticString, type CallInfo, type CodeRuntime, type Operation, type RunResult, type Session } from "../coderuntime/index.js"
import type { ClientOverrides, Harness } from "../harness.js"
import { HARNESS_API, registerHarness } from "../harness.js"
import type { Hooks } from "../client.js"
import { Toolkit } from "../toolkit.js"
import type { Tool, ToolContext, ToolResult } from "../types.js"

export interface CodemodeOptions {
  /** "node", "bun" or "auto" (node, then bun; default). */
  runtime?: string
  /** Caps one script (default 120000). The clock pauses while a waiting operation is outstanding; a host watchdog
   * enforces it even on a synchronous infinite loop by killing the engine child. */
  scriptTimeoutMs?: number
  /** Silences the one-time trusted-mode warning. */
  acknowledgeTrusted?: boolean
  /** Routes every inner ops call through hooks.beforeTool/afterTool (and so the host's permission gate), with the REPL
   * call as parentId. Off by default: inner calls then run the toolkit directly with no hook overhead. */
  innerHooks?: boolean
  /** The host's hooks, used for inner calls when innerHooks is on. (A harness is not handed the host's hooks, so pass
   * the same set you gave the client.) */
  hooks?: Hooks
  /** When set, the system prompt lists the available operations; without it the list is carried by the REPL tool
   * description, built per run from the toolkit the loop hands over. */
  tools?: Toolkit
  /** A suggested turn cap, used only when the host left maxTurns unset. */
  maxTurns?: number
  /** Overrides the toolnexus state directory (driver copy, process ledger). */
  stateDir?: string
  /** Injects a ready runtime (tests, custom engines); `runtime` is ignored. */
  codeRuntime?: CodeRuntime
  /** The engine binary, default the runtime's own name. Overrides the binary used for the selected engine. */
  node?: string
}

const promptText =
  'You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns "error: <message>".'

let warned = false

function firstLine(s: string): string {
  s = s.trim()
  const i = s.indexOf("\n")
  if (i >= 0) s = s.slice(0, i)
  if (s.length > 100) s = s.slice(0, 100) + "..."
  return s
}

/** One operation rendered as name({a, b?}) from its input schema. */
function signature(t: Tool): string {
  const props = Object.keys(((t.inputSchema as any)?.properties ?? {}) as object).sort()
  const req = new Set<string>(Array.isArray((t.inputSchema as any)?.required) ? (t.inputSchema as any).required : [])
  const parts = [...props.filter((k) => req.has(k)), ...props.filter((k) => !req.has(k)).map((k) => k + "?")]
  let s = t.name + "({" + parts.join(", ") + "})"
  const d = firstLine(t.description ?? "")
  if (d) s += " - " + d
  return s
}

function format(r: RunResult): string {
  let b = ""
  for (const e of r.events) b += e + "\n"
  switch (r.status) {
    case "done":
      if (r.value !== undefined && r.value !== null) b += (typeof r.value === "string" ? r.value : JSON.stringify(r.value)) + "\n"
      break
    case "check":
      b += "error: check failed\n"
      for (const d of r.diagnostics) b += diagnosticString(d) + "\n"
      break
    case "timeout":
      b += "error: script timed out\n"
      break
    case "cancelled":
      b += "error: cancelled\n"
      break
    default:
      b += "error: " + (r.error || r.status) + "\n"
  }
  const out = b.trim()
  return out === "" ? "(no output)" : out
}

function formatPoll(r: RunResult): string {
  const x = { ...r, done: true }
  if (x.status !== "done" && !x.error) x.error = x.status
  return format(x)
}

/** The codemode Harness. */
export class CodemodeAdapter implements Harness {
  private readonly rt: CodeRuntime
  private readonly ownRT: boolean
  private base?: Toolkit
  private toolMap = new Map<string, Tool>()
  private opKey = ""
  private sess?: Session
  private opening?: Promise<Session>
  private pending: string[] = []
  /** The output of a detach=true script that completed before the engine could hand back a handle; Poll delivers it like any other. */
  private finished = new Map<string, string>()
  private inner = 0
  private closed = false

  constructor(private readonly o: CodemodeOptions = {}) {
    if (!o.acknowledgeTrusted && !warned) {
      warned = true
      let msg = "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority"
      if (o.innerHooks) msg += "; inner ops calls pass beforeTool/afterTool (innerHooks)"
      else
        msg += "; calls made inside REPL scripts do not pass beforeTool/afterTool or permission gating, only the outer REPL call does (set innerHooks to route them)"
      process.stderr.write(msg + ". Set acknowledgeTrusted to silence.\n")
    }
    if (o.codeRuntime) {
      this.rt = o.codeRuntime
      this.ownRT = false
    } else {
      const name = o.node && !o.runtime ? "node" : o.runtime
      // Resolves the engine and checks its version NOW: a missing or too-old node/bun fails creation, not the model's first call.
      this.rt = createCodeRuntime(name || "auto", { stateDir: o.stateDir, defaultTimeoutMs: o.scriptTimeoutMs, command: o.node })
      this.ownRT = true
      void sweepQuiet(o.stateDir)
    }
    if (o.tools) this.setBase(o.tools)
  }

  /** The resolved engine (name and version), for diagnostics. */
  runtime(): CodeRuntime {
    return this.rt
  }

  private setBase(tk: Toolkit): void {
    const m = new Map<string, Tool>()
    for (const t of tk.tools()) if (t.name !== "REPL" && t.name !== "Poll") m.set(t.name, t)
    this.base = tk
    this.toolMap = m
  }

  private names(): string[] {
    return [...this.toolMap.keys()].sort()
  }

  private opList(): string {
    return [...this.toolMap.values()]
      .sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))
      .map((t) => "- ops." + signature(t))
      .join("\n")
  }

  /** Appended to the host's prompt, never replacing it. */
  prompt(base: string): string {
    let p = promptText
    if (this.o.tools) p += "\n\nOperations:\n" + this.opList()
    return base ? base + "\n\n" + p : p
  }

  /** codemode adds none (inner hooks use options.hooks). */
  hooks(): Hooks | undefined {
    return undefined
  }

  clientOverrides(): ClientOverrides {
    return { maxTurns: this.o.maxTurns }
  }

  /** The model sees REPL and Poll only; base's tools become operations inside scripts. base is not modified. */
  tools(base: Toolkit | undefined): Toolkit {
    if (base) this.setBase(base)
    const out = (base ?? Toolkit.empty()).mapTools(() => false)
    out.register(this.replTool(), this.pollTool())
    return out
  }

  /** Kills the engine children and releases the runtime. Idempotent. */
  async close(): Promise<void> {
    if (this.closed) return
    this.closed = true
    const sess = this.sess ?? (await this.opening?.catch(() => undefined))
    this.sess = undefined
    this.opening = undefined
    let first: unknown
    try {
      await sess?.close()
    } catch (e) {
      first = e
    }
    if (this.ownRT) {
      try {
        await this.rt.close()
      } catch (e) {
        first ??= e
      }
    }
    if (first) throw first
  }

  /** The live session, opened (or reopened after a lost one) and taught the current operation set. */
  private async session(): Promise<Session> {
    if (this.closed) throw new Error("codemode: harness is closed")
    const key = this.names().join("\0")
    if (this.opening) await this.opening
    if (!this.sess) {
      this.opening = this.rt.open(this.ops())
      try {
        this.sess = await this.opening
      } finally {
        this.opening = undefined
      }
      this.opKey = key
      return this.sess
    }
    if (key !== this.opKey) {
      await this.sess.setOperations(this.ops())
      this.opKey = key
    }
    return this.sess
  }

  private ops(): Operation[] {
    return this.names().map((n) => {
      const t = this.toolMap.get(n)!
      return { name: n, description: t.description, schema: t.inputSchema as Record<string, unknown>, handler: (call, args, signal) => this.handle(n, call, args, signal) }
    })
  }

  private async dropSession(lost: Session): Promise<void> {
    if (this.sess === lost) {
      this.sess = undefined
      this.pending = []
    }
    await lost.close().catch(() => {})
  }

  /** Runs one operation: through the host's hooks when innerHooks is on, directly on the toolkit otherwise. */
  private async handle(name: string, call: CallInfo, args: Record<string, unknown>, signal: AbortSignal): Promise<unknown> {
    const base = this.base
    const tool = this.toolMap.get(name)
    if (!base) throw new Error(`operation "${name}": no toolkit`)
    const res = this.o.innerHooks && this.o.hooks ? await this.viaHooks(base, tool, name, args, call, signal) : await base.execute(name, args, { signal })
    if (res.isError) throw new Error(res.output)
    return res.output
  }

  private async viaHooks(base: Toolkit, tool: Tool | undefined, name: string, args: Record<string, unknown>, call: CallInfo, signal: AbortSignal): Promise<ToolResult> {
    const h = this.o.hooks!
    const parent = typeof call.context === "string" && call.context ? call.context : "repl"
    const id = `${parent}.${++this.inner}`
    if (h.beforeTool) {
      const ov = await h.beforeTool({ name, args, id, parentId: parent, turn: 0, ...(tool?.hints ? { hints: tool.hints } : {}) })
      if (ov) {
        if (ov.result) return ov.result // denied or answered by the gate; afterTool does not run
        if (ov.args) args = ov.args
      }
    }
    let res = await base.execute(name, args, { signal })
    if (h.afterTool) {
      const ov = await h.afterTool({ name, args, result: res, id, parentId: parent, turn: 0 })
      if (ov?.result) res = ov.result
    }
    return res
  }

  private replTool(): Tool {
    let desc = "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll."
    if (!this.o.tools && this.toolMap.size > 0) desc += " Operations:\n" + this.opList()
    return {
      name: "REPL",
      source: "custom",
      description: desc,
      inputSchema: { type: "object", required: ["code"], properties: { code: { type: "string" }, detach: { type: "boolean" } } },
      execute: (a, ctx) => this.execREPL(a, ctx),
    }
  }

  private async execREPL(args: Record<string, unknown>, ctx?: ToolContext): Promise<ToolResult> {
    const signal = ctx?.signal
    const code = String(args.code)
    const detach = args.detach === true
    let s: Session
    try {
      s = await this.session()
    } catch (e) {
      return { output: "error: " + (e instanceof Error ? e.message : String(e)), isError: true }
    }
    let res: RunResult
    try {
      res = await s.run(code, { timeoutMs: this.o.scriptTimeoutMs, detach, signal, context: ctx?.callId ?? "" })
    } catch (e) {
      if (e instanceof SessionLostError) {
        await this.dropSession(s)
        const msg = e.timeout ? "error: script timed out (" + e.reason + ")" : "error: " + e.reason
        return { output: msg + "; the session state was lost", isError: true }
      }
      if (e instanceof CancelledError || signal?.aborted) return { output: "[cancelled]", isError: true }
      return { output: "error: " + (e instanceof Error ? e.message : String(e)), isError: true }
    }
    if (detach) {
      this.pending.push(res.handle)
      if (!res.detached) this.finished.set(res.handle, format(res))
      return { output: `script ${res.handle} detached; call Poll`, isError: false }
    }
    return { output: format(res), isError: res.status !== "done" }
  }

  private pollTool(): Tool {
    return {
      name: "Poll",
      source: "custom",
      description: "Wait for detached scripts to finish and return their output.",
      inputSchema: {
        type: "object",
        properties: {
          handle: { type: "string", description: "one script (default: all detached scripts)" },
          wait: { type: "boolean", description: "wait for completion (default true); false returns what is available now" },
        },
      },
      execute: (a, ctx) => this.execPoll(a, ctx),
    }
  }

  private forget(h: string): void {
    const i = this.pending.indexOf(h)
    if (i >= 0) this.pending.splice(i, 1)
  }

  private async execPoll(args: Record<string, unknown>, ctx?: ToolContext): Promise<ToolResult> {
    const signal = ctx?.signal
    const s = this.sess
    let handles = [...this.pending]
    if (typeof args.handle === "string" && args.handle) handles = [args.handle]
    const wait = typeof args.wait === "boolean" ? args.wait : true
    if (handles.length === 0) return { output: "(no pending events)", isError: false }
    const lines: string[] = []
    for (const h of handles) {
      const fin = this.finished.get(h)
      if (fin !== undefined) {
        this.finished.delete(h)
        this.forget(h)
        lines.push(`script ${h}: ${fin}`)
        continue
      }
      if (!s) {
        this.forget(h)
        continue
      }
      let r: RunResult | undefined
      for (;;) {
        try {
          r = await s.poll(h, wait ? 5000 : 0)
        } catch (e) {
          if (e instanceof SessionLostError) {
            await this.dropSession(s)
            return { output: "error: " + e.reason + "; the session state was lost", isError: true }
          }
          if (signal?.aborted) return { output: "[cancelled]", isError: true }
          lines.push(`script ${h}: error: ${e instanceof Error ? e.message : e}`)
          this.forget(h)
          r = undefined
          break
        }
        if (r.done || !wait) break
        if (signal?.aborted) return { output: "[cancelled]", isError: true }
      }
      if (!r || r.handle === "") continue
      if (!r.done) {
        // wait=false peek at a script still running
        if (r.events.length > 0) lines.push(`script ${h} (running): ${r.events.join("\n")}`)
        continue
      }
      this.forget(h)
      lines.push(`script ${h}: ${formatPoll(r)}`)
    }
    if (lines.length === 0) return { output: "(no pending events)", isError: false }
    return { output: lines.join("\n"), isError: false }
  }
}

/** Builds the codemode adapter. A missing or too-old engine throws RuntimeUnavailableError here, not on the model's first call.
 * The child itself is spawned on the first REPL call. A quiet sweep kills children left by dead hosts. */
export function codemode(o: CodemodeOptions = {}): CodemodeAdapter {
  return new CodemodeAdapter(o)
}

registerHarness("codemode", HARNESS_API, (cfg) => {
  if (cfg === undefined || cfg === null) return codemode()
  if (typeof cfg === "object") return codemode(cfg as CodemodeOptions)
  throw new Error("toolnexus/codemode: config must be an options object, got " + typeof cfg)
})

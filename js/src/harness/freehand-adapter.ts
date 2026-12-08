/**
 * freehand as a Harness adapter (SPEC §8D.1): a short prompt, a shell tool, and a tool that lets the model drop
 * its own stale tool output. It runs over the HOST's client (HTTP or in-process), toolkit, system prompt and
 * hooks, and registers bash as a normal toolkit tool so permission rules, beforeTool/afterTool and turn
 * cancellation apply to it.
 *
 *   const client = createClient(opts).withHarness(freehand({ acknowledgeTrusted: true }))
 *   await client.run("...", { toolkit })   // MCP tools and skills stay callable
 */
import { spawn } from "node:child_process"
import fs from "node:fs"
import path from "node:path"
import type { Client, Hooks, MetricEvent } from "../client.js"
import { chainHooks, HARNESS_API, registerHarness, type ClientOverrides, type Harness } from "../harness.js"
import { Toolkit } from "../toolkit.js"
import type { Tool, ToolResult } from "../types.js"

/** The text used when `hideOtherBuiltins` makes bash the model's only built-in tool (true FreeHand). */
export const FREEHAND_ONE_TOOL_PROMPT =
  "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly."

/** The default text: it adds bash and history to whatever else the host provides, so it does not claim bash is the only tool. */
export const FREEHAND_ADAPTER_PROMPT =
  "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly."

/** How the freehand prompt joins the host's system prompt. */
export type PromptMode = "append" | "prepend" | "replace"

/** One model call's usage as the meter sees it. */
export interface MeterUsage {
  model: string
  contextTokens: number
  promptTokens: number
  completionTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  cacheHitShare: number
}

export interface MeterOptions {
  /** Prices one call. Return undefined when the price is unknown; the line then says "cost n/a" (never 0). */
  cost?: (u: MeterUsage) => number | undefined
}

/** One batched prune: the call ids whose results were actually replaced by stubs this turn. */
export interface PruneEvent {
  turn: number
  stubbed: string[]
}

export interface FreehandAdapterOptions {
  /** Working directory of bash (default: the process's). */
  dir?: string
  /** The command prefix the bash tool runs ("-c"-style); default ["bash", "-lc"]. Windows is unverified. */
  shell?: string[]
  /** Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a normal tool. */
  acknowledgeTrusted?: boolean
  /** Overrides the freehand prompt text; `promptMode` places it (default append). */
  prompt?: string
  promptMode?: PromptMode
  /** Drops the toolkit's other built-in tools (true FreeHand: one tool). MCP tools, skills and custom tools are kept. */
  hideOtherBuiltins?: boolean
  /** Batches history drops: applied at most once per this many model calls (0/absent = 4; 1 = next call). */
  pruneEveryTurns?: number
  /** Told which ids were actually stubbed when a batch applies. */
  onPrune?: (ev: PruneEvent) => void
  /** Adds one line per turn (context used, cache-hit share, cost) built from the previous call's llm metric event. */
  meter?: MeterOptions
  /** Leaves the host's compactOnOverflow and stopRecovery on (by default freehand turns them off). */
  keepHostCompaction?: boolean
  /** Suggested when the host set none; a host maxTurns always wins. */
  maxTurns?: number
}

/** Thrown at creation when the configured shell is not installed. */
export class ShellMissingError extends Error {
  constructor(readonly shell: string, readonly cause_?: unknown) {
    super(`toolnexus/freehand: shell "${shell}" not found: ${cause_ instanceof Error ? cause_.message : String(cause_ ?? "")}`)
    this.name = "ShellMissingError"
  }
}

function which(bin: string): string | undefined {
  const exts = process.platform === "win32" ? ["", ".exe", ".cmd", ".bat"] : [""]
  const dirs = bin.includes("/") || bin.includes(path.sep) ? [""] : (process.env.PATH ?? "").split(path.delimiter)
  for (const d of dirs) {
    for (const e of exts) {
      const p = d ? path.join(d, bin + e) : bin + e
      try {
        if (fs.statSync(p).isFile()) {
          fs.accessSync(p, fs.constants.X_OK)
          return p
        }
      } catch {
        /* next */
      }
    }
  }
  return undefined
}

// --------------------------------------------------------------------------- history

const stubText = (id: string) => "[pruned by model: call " + id + "]"

type Msg = Record<string, any>

function blocks(content: unknown): Msg[] {
  return Array.isArray(content) ? content.filter((b) => b && typeof b === "object") : []
}

/** The call ids of tool results in transcript order, for both the OpenAI (role "tool") and Anthropic (tool_result blocks) shapes. */
function toolResultIds(msgs: any[]): string[] {
  const ids: string[] = []
  for (const m of msgs) {
    if (!m || typeof m !== "object") continue
    if (m.role === "tool") {
      if (typeof m.tool_call_id === "string" && m.tool_call_id) ids.push(m.tool_call_id)
      continue
    }
    for (const b of blocks(m.content)) {
      if (b.type === "tool_result" && typeof b.tool_use_id === "string" && b.tool_use_id) ids.push(b.tool_use_id)
    }
  }
  return ids
}

/** A copy of msgs with the given ids' results replaced by stubs, and how many it replaced. The input is not mutated. */
function stubMessages(msgs: any[], ids: Set<string>): { out: any[]; n: number } {
  let n = 0
  const out = msgs.map((m) => {
    if (!m || typeof m !== "object") return m
    if (m.role === "tool") {
      if (ids.has(m.tool_call_id)) {
        n++
        return { ...m, content: stubText(m.tool_call_id) }
      }
      return m
    }
    if (!Array.isArray(m.content)) return m
    let changed = false
    const nb = m.content.map((b: any) => {
      if (b && typeof b === "object" && b.type === "tool_result" && ids.has(b.tool_use_id)) {
        changed = true
        n++
        return { ...b, content: stubText(b.tool_use_id) }
      }
      return b
    })
    return changed ? { ...m, content: nb } : m
  })
  return { out, n }
}

/**
 * The shared state of the history tool and its prune hook: the call ids the model asked to drop, queued until
 * the next batch boundary, and the ids already stubbed (re-applied every turn so the prompt prefix stays stable).
 */
export class History {
  private readonly every: number
  private pending: string[] = []
  private pruneAll = false
  private readonly applied = new Set<string>()
  private turn = 0
  private lastApply = 0
  /** `every` is the batch size: queued drops are applied at most once per that many model calls (<=1 applies on the next call). */
  constructor(every: number, private readonly onPrune?: (ev: PruneEvent) => void) {
    this.every = every < 1 ? 1 : every
  }

  /** The model-facing history tool. {"drop":["call_1",...]} queues those results; the deprecated {"prune":true}
   * queues every tool result outside the last two messages. The result's metadata.history carries the queued ids
   * so a host's afterTool hook (which also sees the call's own id) can audit what the model dropped. */
  tool(): Tool {
    return {
      name: "history",
      source: "custom",
      description:
        "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
      inputSchema: {
        type: "object",
        properties: {
          drop: { type: "array", items: { type: "string" }, description: "tool call ids whose results to stub" },
          prune: { type: "boolean", description: "deprecated: stub every tool result except the last two messages" },
        },
      },
      execute: async (a): Promise<ToolResult> => {
        const ids: string[] = []
        if (Array.isArray(a.drop)) for (const v of a.drop) {
          const s = String(v).trim()
          if (s) ids.push(s)
        }
        const prune = a.prune === true
        if (ids.length === 0 && !prune) return { output: "nothing to drop: pass drop=[call ids]", isError: true }
        this.pending.push(...ids)
        if (prune) this.pruneAll = true
        return { output: `ok: ${ids.length} tool result(s) queued to be stubbed`, isError: false, metadata: { history: { drop: ids, pruneAll: prune } } }
      },
    }
  }

  /** The prune hook: rewrites the outgoing messages so applied ids carry stubs. Queued ids are applied only when at
   * least `every` model calls have passed since the last batch, so the prefix changes rarely. Stubbing never removes
   * a message, so no tool result is orphaned. */
  hook(): Hooks {
    return {
      beforeLLM: (ev) => {
        this.turn++
        let stubbed: string[] = []
        if ((this.pending.length > 0 || this.pruneAll) && this.turn - this.lastApply >= this.every) {
          const present = toolResultIds(ev.messages)
          const want = new Set(this.pending)
          if (this.pruneAll) for (const id of toolResultIds(ev.messages.slice(0, Math.max(0, ev.messages.length - 2)))) want.add(id)
          for (const id of present) {
            if (want.has(id) && !this.applied.has(id)) {
              this.applied.add(id)
              stubbed.push(id)
            }
          }
          this.pending = []
          this.pruneAll = false
          this.lastApply = this.turn
          stubbed.sort()
        }
        if (this.applied.size === 0) return
        const { out, n } = stubMessages(ev.messages, this.applied)
        if (this.onPrune && stubbed.length > 0) this.onPrune({ turn: this.turn, stubbed })
        if (n === 0) return
        return { messages: out }
      },
    }
  }
}

/** The exported building block: a prune hook over h, for hosts that compose their own harness. */
export function historyHook(h: History): Hooks {
  return h.hook()
}

// --------------------------------------------------------------------------- bash

function bashTool(dir: string | undefined, shell: string[]): Tool {
  return {
    name: "bash",
    source: "custom",
    description: "Run a shell command; returns combined stdout/stderr.",
    inputSchema: {
      type: "object",
      required: ["command"],
      properties: { command: { type: "string" }, timeout_seconds: { type: "number" } },
    },
    execute: (a, ctx) =>
      new Promise<ToolResult>((resolve) => {
        const secs = typeof a.timeout_seconds === "number" && a.timeout_seconds > 0 ? a.timeout_seconds : 120
        const signal = ctx?.signal
        if (signal?.aborted) return resolve({ output: "\n[cancelled]", isError: true })
        // Its own process group on POSIX, so a cancel or timeout also stops the children the shell started
        // (killing only the shell leaves `sleep` holding the pipe).
        const posix = process.platform !== "win32"
        const p = spawn(shell[0], [...shell.slice(1), String(a.command)], { cwd: dir || undefined, stdio: ["ignore", "pipe", "pipe"], detached: posix })
        let out = ""
        let timedOut = false
        let cancelled = false
        let settled = false
        const killGroup = () => {
          try {
            if (posix && p.pid) process.kill(-p.pid, "SIGKILL")
            else p.kill("SIGKILL")
          } catch {
            /* gone */
          }
        }
        p.stdout!.on("data", (d) => (out += d))
        p.stderr!.on("data", (d) => (out += d))
        const timer = setTimeout(() => {
          timedOut = true
          killGroup()
        }, secs * 1000)
        const onAbort = () => {
          cancelled = true
          killGroup()
        }
        signal?.addEventListener("abort", onAbort, { once: true })
        let grace: ReturnType<typeof setTimeout> | undefined
        const finish = (code: number | null, err?: Error) => {
          if (settled) return
          settled = true
          clearTimeout(timer)
          if (grace) clearTimeout(grace)
          signal?.removeEventListener("abort", onAbort)
          if (cancelled) resolve({ output: out + "\n[cancelled]", isError: true })
          else if (err) resolve({ output: out + "\n[exit: " + err.message + "]", isError: false })
          else if (timedOut) resolve({ output: out + "\n[exit: signal: killed]", isError: false })
          else if (code !== 0) resolve({ output: out + "\n[exit: exit status " + code + "]", isError: false })
          else resolve({ output: out, isError: false })
        }
        p.on("error", (e) => finish(null, e))
        // 'exit' fires when the shell dies; a grandchild may still hold the pipes, so stop waiting for them after 2s.
        p.on("exit", (code) => {
          grace = setTimeout(() => finish(code), 2000)
          grace.unref?.()
        })
        p.on("close", (code) => finish(code))
      }),
  }
}

// --------------------------------------------------------------------------- meter

const METER_PREFIX = "[meter] "

class Meter {
  private last?: MeterUsage
  constructor(private readonly costFn?: (u: MeterUsage) => number | undefined) {}

  observe = (ev: MetricEvent): void => {
    if (ev.event !== "llm" || ev.status === "error") return
    const u: MeterUsage = {
      model: ev.model,
      promptTokens: ev.promptTokens,
      completionTokens: ev.completionTokens,
      cacheReadTokens: ev.cacheReadTokens,
      cacheWriteTokens: ev.cacheWriteTokens,
      cacheHitShare: ev.cacheHitShare,
      contextTokens: 0,
    }
    u.contextTokens = u.cacheHitShare > 0 && u.cacheReadTokens > 0 ? Math.round(u.cacheReadTokens / u.cacheHitShare) : u.promptTokens + u.cacheWriteTokens
    this.last = u
  }

  line(): string {
    const u = this.last
    if (!u) return ""
    const cache = u.cacheReadTokens + u.cacheWriteTokens > 0 ? `${(u.cacheHitShare * 100).toFixed(0)}%` : "n/a"
    let cost = "n/a"
    const usd = this.costFn?.(u)
    if (usd !== undefined && Number.isFinite(usd)) cost = "$" + usd.toFixed(4)
    return `${METER_PREFIX}context ${humanTokens(u.contextTokens)} tokens | cache hit ${cache} | cost ${cost}`
  }

  /** Appends the meter line as a trailing user message, so the cached prefix is untouched. Nothing is added before the
   * first call has reported usage. The JS loop keeps a beforeLLM replacement in the transcript, so the previous call's
   * meter line is removed before the new one is appended: a request carries exactly one line, always last. (The last
   * line therefore stays in RunResult.messages; Go sends it per request only.) */
  hook(): Hooks {
    return {
      beforeLLM: (ev) => {
        const line = this.line()
        if (!line) return
        const kept = ev.messages.filter((m) => !(m && m.role === "user" && typeof m.content === "string" && m.content.startsWith(METER_PREFIX)))
        return { messages: [...kept, { role: "user", content: line }] }
      },
    }
  }
}

function humanTokens(n: number): string {
  if (n >= 1000) return (n / 1000).toFixed(1).replace(/\.0$/, "") + "k"
  return String(n)
}

// --------------------------------------------------------------------------- adapter

let warned = false

/** The freehand Harness. */
export class FreehandAdapter implements Harness {
  private readonly shell: string[]
  private readonly _history: History
  private readonly _hooks: Hooks | undefined
  private readonly meter?: Meter

  constructor(private readonly o: FreehandAdapterOptions = {}) {
    const shell = o.shell && o.shell.length > 0 ? o.shell : ["bash", "-lc"]
    if (!which(shell[0])) throw new ShellMissingError(shell[0], new Error("executable file not found in PATH"))
    if (!o.acknowledgeTrusted && !warned) {
      warned = true
      process.stderr.write(
        "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledgeTrusted to silence.\n",
      )
    }
    this.shell = shell
    this._history = new History(o.pruneEveryTurns ? o.pruneEveryTurns : 4, o.onPrune)
    const hooks: (Hooks | undefined)[] = [this._history.hook()]
    if (o.meter) {
      this.meter = new Meter(o.meter.cost)
      hooks.push(this.meter.hook())
    }
    this._hooks = chainHooks(...hooks)
  }

  /** base (may be undefined) with bash replacing the builtin bash in place (keeping its hints, so rules keyed on the
   * name still apply) or added when absent, plus history. base is not modified. */
  tools(base: Toolkit | undefined): Toolkit {
    const bash = bashTool(this.o.dir, this.shell)
    let replaced = false
    const out = (base ?? Toolkit.empty()).mapTools((t) => {
      if (t.name === "bash") {
        replaced = true
        return { ...bash, ...(t.hints ? { hints: t.hints } : {}) }
      }
      if (this.o.hideOtherBuiltins && t.source === "builtin") return false
      return t
    })
    if (!replaced) out.register(bash)
    out.register(this._history.tool())
    return out
  }

  prompt(base: string): string {
    const p = this.o.prompt || (this.o.hideOtherBuiltins ? FREEHAND_ONE_TOOL_PROMPT : FREEHAND_ADAPTER_PROMPT)
    if (this.o.promptMode === "replace" || !base) return p
    if (this.o.promptMode === "prepend") return p + "\n\n" + base
    return base + "\n\n" + p
  }

  hooks(): Hooks | undefined {
    return this._hooks
  }

  clientOverrides(): ClientOverrides {
    const ov: ClientOverrides = {
      disableCompaction: !this.o.keepHostCompaction,
      disableStopRecovery: !this.o.keepHostCompaction,
      maxTurns: this.o.maxTurns,
    }
    if (this.meter) ov.onMetric = this.meter.observe
    return ov
  }

  /** Idempotent; holds nothing to release. */
  close(): void {}
}

/** Builds the freehand adapter. Throws ShellMissingError when the shell is absent. */
export function freehand(o: FreehandAdapterOptions = {}): FreehandAdapter {
  return new FreehandAdapter(o)
}

/** freehand + `c.withHarness`: the host's client with freehand layered on. */
export function attachFreehand(c: Client, o: FreehandAdapterOptions = {}): Client {
  return c.withHarness(freehand(o))
}

/** The building blocks without an adapter: the bash tool for o and the history tool of h (h may be shared with historyHook(h)). */
export function freehandTools(o: FreehandAdapterOptions, h: History): Tool[] {
  const shell = o.shell && o.shell.length > 0 ? o.shell : ["bash", "-lc"]
  return [bashTool(o.dir, shell), h.tool()]
}

registerHarness("freehand", HARNESS_API, (cfg) => {
  if (cfg === undefined || cfg === null) return freehand()
  if (typeof cfg === "object") return freehand(cfg as FreehandAdapterOptions)
  throw new Error("toolnexus/freehand: config must be an options object, got " + typeof cfg)
})

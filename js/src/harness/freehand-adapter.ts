/**
 * freehand as a Harness adapter (SPEC §8D, §8D.1): the model gets a shell, its own context and a meter, and
 * decides everything else. It runs over the HOST's client (HTTP or in-process), toolkit, system prompt, hooks,
 * budgets and conversation store, replacing none.
 *
 * By default the model sees exactly one tool, bash. Every other host tool stays callable from bash through the
 * tn-tool command (`tn-tool list [PREFIX] | help NAME | call NAME '<json>'`), gated by the host's hooks like a
 * model call. The model's context is the file <stateDir>/transcript.json: the harness writes it after every turn,
 * and when the model edits it with bash, the edited version is what is sent next. `keepTools` restores the 0.32
 * surface.
 *
 *   const client = createClient(opts).withHarness(freehand({ acknowledgeTrusted: true }))
 *   await client.run("...", { toolkit })   // MCP tools and skills reachable via tn-tool
 *   await client.close()                    // removes the tn-tool bridge and temp state
 */
import { spawn } from "node:child_process"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import type { Client, Hooks, MetricEvent } from "../client.js"
import { chainHooks, HARNESS_API, registerHarness, type ClientOverrides, type Harness, type RejectedEvent } from "../harness.js"
import { runInfo, type RunInfo } from "../runinfo.js"
import { Toolkit } from "../toolkit.js"
import type { Tool, ToolResult } from "../types.js"
import { Bridge, ToolSet, type BridgeRun } from "./freehand-bridge.js"
import {
  BASH_DESCRIPTION, BASH_LEGACY_DESCRIPTION, bashResult, DEFAULT_TIMEOUT_S, DEFAULT_TOOL_OUTPUT_MAX_CHARS, FREEHAND_ADAPTER_PROMPT,
  FREEHAND_ONE_TOOL_PROMPT, FREEHAND_SYSTEM_PROMPT, FREEHAND_SYSTEM_PROMPT_WITH_HISTORY, formatFixed, HOOKS_NOTICE, posixShell,
  swapCore, TRANSCRIPT_PLACEHOLDER, type PromptMode, safeDirName,
} from "./freehand-text.js"
import { RunState, skillLines, type CtxInfo, type MeterUsage, type StateHost, type TranscriptEdit } from "./freehand-transcript.js"
import { compareCodePoints } from "../order.js"
import crypto from "node:crypto"

export { FREEHAND_ADAPTER_PROMPT, FREEHAND_ONE_TOOL_PROMPT, FREEHAND_SYSTEM_PROMPT, FREEHAND_SYSTEM_PROMPT_WITH_HISTORY, HOOKS_NOTICE, BASH_DESCRIPTION, TRANSCRIPT_PLACEHOLDER }
export { toolsLine, formatFixed } from "./freehand-text.js"
export type { PromptMode, MeterUsage, TranscriptEdit }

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
  /** The command prefix the bash tool runs ("-c"-style); default ["bash", "-lc"]. It may run commands elsewhere
   * (["docker","exec","-i","c","bash","-lc"]); then set `transcriptPathInShell`. Windows is unverified. */
  shell?: string[]
  /** Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a normal tool and every host rule still applies. It does not silence the separate notice `freehand()` prints (once per process) when no `hooks` is set. */
  acknowledgeTrusted?: boolean
  /** Replaces the pinned system prompt (it may use {transcript_path}); `promptMode` places it (default append). */
  prompt?: string
  promptMode?: PromptMode
  /** Restores the 0.32 surface: every host tool stays a model tool, bash replaces the builtin bash, history is added,
   * no tn-tool bridge, no transcript file, and the core skills catalog is sent as without a harness. */
  keepTools?: boolean
  /** Adds the history tool (drop=[call ids] stubs results) to the one-tool surface, and its sentence to the prompt. */
  keepHistoryTool?: boolean
  /** Names host tools (builtin or not) that stay model tools beside bash on the default surface: offered as they
   * are, not bridged, not counted in the tools line. Unknown names, "bash" and "history" are ignored; `keepTools` ignores it. */
  modelTools?: string[]
  /** Drops the toolkit's other built-in tools under `keepTools`. @deprecated The default surface already drops them. */
  hideOtherBuiltins?: boolean
  /** Gate calls made through tn-tool (beforeTool, then the tool, then afterTool; ids <bash call id>.<n>, parentId the
   * bash call id). By default a run's tn-tool calls pass the host hooks of the client running it (`RunInfo.hostHooks`),
   * however the adapter was layered; a set `hooks` overrides them. With neither, tn-tool calls run directly. */
  hooks?: Hooks
  /** Batches history drops (keepTools, keepHistoryTool): applied at most once per this many model calls (0/absent = 4; 1 = next call). */
  pruneEveryTurns?: number
  /** Told which ids were actually stubbed when a batch applies. */
  onPrune?: (ev: PruneEvent) => void
  /** The 0.32 (keepTools) meter line. @deprecated The default surface always meters; use `cost`. */
  meter?: MeterOptions
  /** Leaves stop recovery on. By default freehand turns it off; the host's reactive overflow compaction
   * (`compactOnOverflow`) stays as the last resort. Under `keepTools` it also keeps `compactOnOverflow`. The JS client
   * has no threshold compaction, so there is nothing else for it to keep. */
  keepHostCompaction?: boolean
  /** Suggested when the host set none; a host maxTurns always wins. */
  maxTurns?: number
  /** Holds transcript.json, blobs/ and outputs/. Empty: a private directory under the OS temp dir per run (per
   * conversation id when known), removed on close. Set: used as given (a subdirectory per conversation id when known),
   * kept on close, and a resumed conversation continues from it. */
  stateDir?: string
  /** bash's timeout when the model sets none (0/absent = 120). */
  defaultTimeoutS?: number
  /** Cuts longer bash output in the middle (0/absent = 40000; negative = no cap). The full output is always kept under outputs/. */
  toolOutputMaxChars?: number
  /** Caps an image the model adds by path (0/absent = 20 MiB). */
  imageMaxBytes?: number
  /** Turns the meter note off. */
  noMeter?: boolean
  /** Prices one model call; undefined = unknown (the cost segment is then omitted, never shown as zero). */
  cost?: (u: MeterUsage) => number | undefined
  /** The model's window in tokens, for the meter (0/absent = unknown). */
  contextWindow?: number
  /** Receives each model call's usage and meter line. */
  onMeter?: (u: MeterUsage) => void
  /** Told of every adopted, refused or rolled-back edit of transcript.json. */
  onTranscriptEdit?: (e: TranscriptEdit) => void
  /** Removes environment variables matching these glob patterns (e.g. "*KEY*") from bash's environment. */
  excludeEnv?: string[]
  /** The transcript path the prompt names, when `shell` runs somewhere that sees the state directory under another path. */
  transcriptPathInShell?: string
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

export const stubText = (id: string) => "[pruned by model: call " + id + "]"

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
        return { output: `ok: ${ids.length} tool result(s) queued to be stubbed`, isError: false, metadata: { history: { drop: ids.length > 0 ? ids : null, pruneAll: prune } } }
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

function legacyBashTool(dir: string | undefined, shell: string[]): Tool {
  return {
    name: "bash",
    source: "custom",
    description: BASH_LEGACY_DESCRIPTION,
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

export class Meter {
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
    const cache = u.cacheReadTokens + u.cacheWriteTokens > 0 ? `${formatFixed(u.cacheHitShare * 100, 0)}%` : "n/a"
    let cost = "n/a"
    const usd = this.costFn?.(u)
    if (usd !== undefined && Number.isFinite(usd)) cost = "$" + formatFixed(usd, 4)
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
  if (n >= 1000) return formatFixed(n / 1000, 1).replace(/\.0$/, "") + "k"
  return String(n)
}

// --------------------------------------------------------------------------- adapter

let warned = false
let hooksWarned = false

/** Where the one-time stderr notices go (tests redirect it). */
export const freehandWarn = { write: (s: string): void => void process.stderr.write(s) }

/** Re-arms the one-time notices (tests). */
export function resetFreehandNoticesForTest(): void {
  warned = false
  hooksWarned = false
}

function globMatch(pattern: string, name: string): boolean {
  let re = "^"
  for (let i = 0; i < pattern.length; i++) {
    const c = pattern[i]
    if (c === "*") re += "[^/]*"
    else if (c === "?") re += "[^/]"
    else if (c === "[") {
      const j = pattern.indexOf("]", i + 2)
      if (j < 0) return false
      let cls = pattern.slice(i + 1, j)
      if (cls.startsWith("^")) cls = "^" + cls.slice(1)
      re += "[" + cls.replace(/\\/g, "\\\\") + "]"
      i = j
    } else if (c === "\\" && i + 1 < pattern.length) re += pattern[++i].replace(/[.*+?^${}()|[\]\\]/g, "\\$&")
    else re += c.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")
  }
  try {
    return new RegExp(re + "$").test(name)
  } catch {
    return false
  }
}

function filterEnv(env: NodeJS.ProcessEnv, patterns: string[] | undefined): Record<string, string> {
  const out: Record<string, string> = {}
  for (const [k, v] of Object.entries(env)) {
    if (v === undefined) continue
    if (patterns?.some((p) => globMatch(p, k))) continue
    out[k] = v
  }
  return out
}

function numberArg(args: Record<string, unknown>, key: string): number | undefined {
  const v = args[key]
  if (typeof v === "number" && Number.isFinite(v)) return v
  if (typeof v === "string" && v.trim() !== "" && Number.isFinite(Number(v))) return Number(v)
  return undefined
}

/** The freehand Harness. */
export class FreehandAdapter implements Harness, StateHost {
  readonly shell: string[]
  private readonly _history: History
  private readonly _hooks: Hooks | undefined
  private readonly meter?: Meter

  private bridge?: Bridge
  private bridgeErr?: unknown
  private readonly seq = { n: 0 }
  private fallbackWarned = false
  private stateWarned = false
  private runs = new Map<string, RunState>()
  private busy = new Map<string, number>()
  private tempRoot = ""

  constructor(readonly o: FreehandAdapterOptions = {}) {
    const shell = o.shell && o.shell.length > 0 ? o.shell : ["bash", "-lc"]
    if (!which(shell[0])) throw new ShellMissingError(shell[0], new Error("executable file not found in PATH"))
    if (!o.acknowledgeTrusted && !warned) {
      warned = true
      freehandWarn.write(
        "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledgeTrusted to silence.\n",
      )
    }
    this.shell = shell
    this._history = new History(o.pruneEveryTurns ? o.pruneEveryTurns : 4, o.onPrune)
    if (o.keepTools) {
      const hooks: (Hooks | undefined)[] = [this._history.hook()]
      if (o.meter) {
        this.meter = new Meter(o.meter.cost)
        hooks.push(this.meter.hook())
      }
      this._hooks = chainHooks(...hooks)
    } else {
      this._hooks = this.transcriptHooks()
    }
  }

  // ------------------------------------------------------------------------- tools

  /** The toolkit for a caller without a run (the loop uses `toolsForRun`). */
  tools(base: Toolkit | undefined): Toolkit {
    return this.toolsForRun(runInfo(), base)
  }

  /**
   * By default the result offers exactly bash (then history with `keepHistoryTool`, then `modelTools`). Builtins
   * other than bash are dropped; every other tool of base is bridged: reachable from bash through tn-tool, not
   * offered to the model. It also opens the run's state (transcript.json) and carries the run's system prompt (the
   * transcript path filled in) in place of the core skills catalog. With `keepTools` it is the 0.32 mapping. base
   * is not modified.
   */
  toolsForRun(run: RunInfo | undefined, base: Toolkit | undefined): Toolkit {
    const tk = base ?? Toolkit.empty()
    if (this.o.keepTools) return this.keepTools(tk)
    let bashHints: Tool["hints"]
    const relays: Tool[] = [], bridged: Tool[] = [], kept: Tool[] = []
    for (const t of tk.tools()) {
      if (this.keepModelTool(t.name)) kept.push(t)
      else if (t.name === "bash") bashHints = t.hints // replaced in place, keeping its hints (rules keyed on the name still apply)
      else if ((t.source as string) === "relay") relays.push(t)
      else if (t.source === "builtin") continue
      else bridged.push(t)
    }
    let br: Bridge | undefined
    let set: ToolSet | undefined
    let fellBack = false
    if (bridged.length > 0) {
      try {
        br = this.ensureBridge()
        set = new ToolSet(tk, bridged)
      } catch (e) {
        if (!this.fallbackWarned) {
          this.fallbackWarned = true
          freehandWarn.write(`toolnexus/freehand: ${e instanceof Error ? e.message : String(e)}; offering the host tools as model tools (keepTools) instead\n`)
        }
        fellBack = true
      }
    }
    const st = this.attachRun(run, tk, set, fellBack)
    if (fellBack) return this.fallbackTools(tk)
    const bash = this.bashTool(br, set)
    if (bashHints) bash.hints = bashHints
    const out = tk.mapTools(() => false)
    out.register(bash)
    if (this.o.keepHistoryTool) out.register(this._history.tool())
    out.register(...kept, ...relays)
    const p = this.o.transcriptPathInShell || st?.transcriptPath || ""
    out.setSystemPrompt((system) => (p === "" ? system : system.split(TRANSCRIPT_PLACEHOLDER).join(p)))
    return out
  }

  private keepModelTool(name: string): boolean {
    if (name === "bash" || name === "history") return false
    return (this.o.modelTools ?? []).includes(name)
  }

  /** The keepTools surface for a run whose bridge could not start, with the keepTools prompt (and the core skills
   * catalog, as keepTools sends it) in place of the freehand text `prompt` placed. */
  private fallbackTools(base: Toolkit): Toolkit {
    const out = this.keepTools(base)
    const core = this.coreText()
    let keep = this.o.prompt || ""
    if (keep === "") keep = this.o.hideOtherBuiltins ? FREEHAND_ONE_TOOL_PROMPT : FREEHAND_ADAPTER_PROMPT
    const catalog = base.skillsPrompt(), mode = this.o.promptMode
    out.setSystemPrompt((system) => {
      system = swapCore(system, core, keep, mode)
      if (catalog === "") return system
      return system === "" ? catalog : system + "\n\n" + catalog
    })
    return out
  }

  private ensureBridge(): Bridge {
    if (this.bridge) return this.bridge
    if (this.bridgeErr) throw this.bridgeErr
    try {
      this.bridge = Bridge.start(this.seq)
    } catch (e) {
      this.bridgeErr = e
      throw e
    }
    return this.bridge
  }

  /** The tn-tool directory: "" before the first run with bridged tools and after close. */
  bridgeDir(): string {
    return this.bridge?.dir ?? ""
  }

  /** The 0.32 mapping: base with bash replacing the builtin bash in place (keeping its hints) or added when absent, plus history. */
  private keepTools(base: Toolkit): Toolkit {
    const bash = legacyBashTool(this.o.dir, this.shell)
    let replaced = false
    const out = base.mapTools((t) => {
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

  /** The prompt text `prompt` places: `prompt` option, else the pinned prompt (with the history sentence under
   * `keepHistoryTool`; keepTools: the 0.32 text). */
  coreText(): string {
    if (this.o.prompt) return this.o.prompt
    if (!this.o.keepTools) return this.o.keepHistoryTool ? FREEHAND_SYSTEM_PROMPT_WITH_HISTORY : FREEHAND_SYSTEM_PROMPT
    return this.o.hideOtherBuiltins ? FREEHAND_ONE_TOOL_PROMPT : FREEHAND_ADAPTER_PROMPT
  }

  prompt(base: string): string {
    const p = this.coreText()
    if (this.o.promptMode === "replace" || !base) return p
    if (this.o.promptMode === "prepend") return p + "\n\n" + base
    return base + "\n\n" + p
  }

  hooks(): Hooks | undefined {
    return this._hooks
  }

  clientOverrides(): ClientOverrides {
    if (this.o.keepTools) {
      const ov: ClientOverrides = { disableCompaction: !this.o.keepHostCompaction, disableStopRecovery: !this.o.keepHostCompaction, maxTurns: this.o.maxTurns }
      if (this.meter) ov.onMetric = this.meter.observe
      return ov
    }
    return { disableStopRecovery: !this.o.keepHostCompaction, maxTurns: this.o.maxTurns, onRejected: (ev) => this.onRejected(ev) }
  }

  /** Stops the tn-tool bridge (cancelling in-flight calls), removes its directory and the private state directories.
   * A host-supplied stateDir is kept. Idempotent. */
  async close(): Promise<void> {
    const br = this.bridge, root = this.tempRoot
    this.bridge = undefined
    this.tempRoot = ""
    this.runs = new Map()
    this.busy = new Map()
    await br?.close()
    if (root) fs.rmSync(root, { recursive: true, force: true })
  }

  // ------------------------------------------------------------------------- runs

  /** The directory bash runs in, absolute. */
  workDir(): string {
    return path.resolve(this.o.dir || process.cwd())
  }

  /** The state of the run the caller is inside (undefined without one). */
  private runFor(): RunState | undefined {
    const ri = runInfo()
    return ri ? this.runs.get(ri.id) : undefined
  }

  /** Opens the run's state: its directory, the stored transcript of a resumed conversation, and the facts for the
   * first-message context block. */
  private attachRun(run: RunInfo | undefined, base: Toolkit, set: ToolSet | undefined, fellBack: boolean): RunState | undefined {
    const id = run?.id ?? ""
    const have = this.runs.get(id)
    if (have) return have
    let dir: string
    try {
      dir = this.stateDirFor(run)
    } catch (e) {
      if (!this.stateWarned) {
        this.stateWarned = true
        freehandWarn.write(`toolnexus/freehand: cannot create the state directory (${e instanceof Error ? e.message : String(e)}); this run has no transcript.json\n`)
      }
      return undefined
    }
    const st = new RunState(this, dir, run?.style === "anthropic" ? "anthropic" : "openai", freehandNow())
    this.runs.set(id, st)
    this.busy.set(dir, (this.busy.get(dir) ?? 0) + 1)
    st.info = this.contextInfo(base, set, fellBack)
    return st
  }

  /** Picks (and creates) the run's state directory. */
  private stateDirFor(run: RunInfo | undefined): string {
    let base = this.o.stateDir ?? ""
    let priv = false
    if (!base) {
      if (!this.tempRoot) this.tempRoot = path.resolve(fs.mkdtempSync(path.join(os.tmpdir(), "toolnexus-freehand-state-")))
      base = this.tempRoot
      priv = true
    }
    const sha = (s: string) => crypto.createHash("sha256").update(s).digest("hex")
    let dir: string
    if (run?.conversationId) dir = path.join(base, safeDirName(run.conversationId, sha))
    else if (priv || (this.busy.get(base) ?? 0) > 0) dir = path.join(base, safeDirName(run?.id || `run-${Date.now()}`, sha))
    else dir = base
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    return dir
  }

  /** Called by the client when the run (or stream) returns: the transcript is flushed and the run forgotten (a
   * conversation's next run reloads it from disk), so the run's state directory is free for the next run at once. */
  endRun(run: RunInfo): void {
    const st = this.runs.get(run.id)
    if (!st) return
    try {
      st.flush()
    } finally {
      this.runs.delete(run.id)
      const n = (this.busy.get(st.dir) ?? 1) - 1
      if (n <= 0) this.busy.delete(st.dir)
      else this.busy.set(st.dir, n)
    }
  }

  private contextInfo(base: Toolkit, set: ToolSet | undefined, fellBack: boolean): CtxInfo {
    const ci: CtxInfo = { skills: [], bridged: 0, servers: [] }
    if (!set || fellBack) return ci
    ci.bridged = set.names.length
    ci.servers = Object.keys(base.mcpStatus()).sort(compareCodePoints)
    const sk = set.byKey.get("skill")
    if (sk && sk.source === "skill") ci.skills = skillLines(base.skills())
    return ci
  }

  // ------------------------------------------------------------------------- hooks

  private transcriptHooks(): Hooks {
    return {
      beforeLLM: (ev) => {
        const st = this.runFor()
        if (!st) return
        let send = st.beforeCall(ev.messages)
        if (this.o.keepHistoryTool) {
          const ov = this._history.hook().beforeLLM?.({ messages: send, tools: [], model: "", turn: ev.turn })
          const m = (ov as { messages?: any[] } | void | undefined)?.messages
          if (m) send = m
        }
        return { send }
      },
      afterLLM: (ev) => {
        this.runFor()?.observe(ev.model, ev.usage)
      },
      afterRound: (ev) => {
        this.runFor()?.afterRound(ev)
      },
    }
  }

  /** Restores the last transcript the provider accepted when it refused a request that carried an adopted edit,
   * and retries the call once with it. */
  private onRejected(ev: RejectedEvent): { send: any[] } | undefined {
    const st = this.runFor()
    if (!st) return undefined
    const send = st.rejected(ev.status, ev.body)
    return send ? { send } : undefined
  }

  // ------------------------------------------------------------------------- bash

  /** The hooks a tn-tool call of the current run passes: `hooks`, else the host hooks of the client running that run. */
  private bridgeHooks(): Hooks | undefined {
    return this.o.hooks ?? runInfo()?.hostHooks
  }

  maxChars(): number {
    const n = this.o.toolOutputMaxChars ?? 0
    return n < 0 ? 0 : n === 0 ? DEFAULT_TOOL_OUTPUT_MAX_CHARS : n
  }

  /** The freehand shell tool. With a bridge and a non-empty set, every command gets the tn-tool directory on PATH
   * (prepended in the command itself too, since a login shell's profile may reset PATH) and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN
   * in its env. Its result is the combined output cut by the output cap, then a tail line; the full output is kept in
   * <stateDir>/outputs/t<TTT>_c<K>.txt. */
  bashTool(br?: Bridge, set?: ToolSet): Tool {
    const shell = this.shell
    return {
      name: "bash",
      source: "custom",
      description: BASH_DESCRIPTION,
      inputSchema: {
        type: "object",
        required: ["command"],
        properties: {
          command: { type: "string", description: "the command line, run by bash -lc" },
          timeout_s: { type: "integer", description: "seconds before the command is killed (default 120)" },
        },
      },
      execute: (args, tc) =>
        new Promise<ToolResult>((resolve) => {
          let secs = this.o.defaultTimeoutS && this.o.defaultTimeoutS > 0 ? this.o.defaultTimeoutS : DEFAULT_TIMEOUT_S
          const a = numberArg(args, "timeout_s")
          const b = numberArg(args, "timeout_seconds")
          if (a !== undefined && a > 0) secs = Math.trunc(a)
          else if (b !== undefined && b > 0) secs = Math.trunc(b)
          const parent = tc?.signal
          const st = this.runFor()
          let command = typeof args.command === "string" ? args.command : String(args.command)
          const ac = new AbortController()
          let env = filterEnv(process.env, this.o.excludeEnv)
          let leave = () => {}
          if (br && set) {
            const callId = tc?.callId || "bash"
            const entered = br.enter({
              signal: ac.signal,
              set,
              parent: callId,
              hooks: this.o.hooks ?? this.bridgeHooks(),
              turn: () => st?.meta.calls ?? 0,
              save: st ? (parts) => st.saveToolParts(parts) : undefined,
            } satisfies BridgeRun)
            leave = entered.leave
            env = { ...env, TOOLNEXUS_BRIDGE: br.dir, TOOLNEXUS_CALL_ID: callId, TOOLNEXUS_RUN: entered.token, PATH: br.dir + path.delimiter + (process.env.PATH ?? "") }
            if (posixShell(shell[0])) command = `PATH="$TOOLNEXUS_BRIDGE:$PATH"; export PATH; ` + command
          }
          if (parent?.aborted) {
            leave()
            return resolve({ output: "\n[cancelled]", isError: true })
          }
          const posix = process.platform !== "win32"
          // One pipe for both streams (the shell's stderr is pointed at its stdout before it starts), so the combined
          // output keeps the order the command wrote it in.
          const argv = posix ? ["-c", 'exec "$@" 2>&1', "sh", ...shell, command] : [...shell.slice(1), command]
          const p = spawn(posix ? "sh" : shell[0], argv, { cwd: this.o.dir || undefined, env, stdio: ["ignore", "pipe", "pipe"], detached: posix })
          const chunks: Buffer[] = []
          let timedOut = false
          let cancelled = false
          let settled = false
          const t0 = performance.now()
          const killGroup = () => {
            try {
              if (posix && p.pid) process.kill(-p.pid, "SIGKILL")
              else p.kill("SIGKILL")
            } catch {
              /* gone */
            }
          }
          p.stdout!.on("data", (d: Buffer) => chunks.push(d))
          p.stderr!.on("data", (d: Buffer) => chunks.push(d))
          const timer = setTimeout(() => {
            timedOut = true
            ac.abort()
            killGroup()
          }, secs * 1000)
          const onAbort = () => {
            cancelled = true
            ac.abort()
            killGroup()
          }
          parent?.addEventListener("abort", onAbort, { once: true })
          let grace: ReturnType<typeof setTimeout> | undefined
          // a shell ended by signal N is 128+N, as a shell reports a killed child; -1 is an unknown end
          const exitCode = (code: number | null, sig: NodeJS.Signals | null) => code ?? (sig ? 128 + os.constants.signals[sig] : null)
          const finish = (code: number | null, errored: boolean) => {
            if (settled) return
            settled = true
            clearTimeout(timer)
            if (grace) clearTimeout(grace)
            parent?.removeEventListener("abort", onAbort)
            leave()
            const elapsed = performance.now() - t0
            const out = Buffer.concat(chunks).toString("utf8")
            const outFile = st ? st.saveOutput(out) : ""
            if (cancelled) return resolve({ output: out + "\n[cancelled]", isError: true })
            resolve({ output: bashResult(out, this.maxChars(), outFile, timedOut, secs, errored || code === null ? -1 : code, elapsed), isError: false })
          }
          p.on("error", () => finish(null, true))
          // 'exit' fires when the shell dies; a grandchild may still hold the pipes, so stop waiting for them after 2s.
          p.on("exit", (code, sig) => {
            grace = setTimeout(() => finish(exitCode(code, sig), false), 2000)
            grace.unref?.()
          })
          p.on("close", (code, sig) => finish(exitCode(code, sig), false))
        }),
    }
  }
}

/** The clock of a run's elapsed time (see `freehandEnv` in freehand-transcript). */
import { freehandEnv } from "./freehand-transcript.js"
function freehandNow(): number {
  return freehandEnv.now()
}

/** Builds the freehand adapter. Throws ShellMissingError when the shell is absent. Calls made through tn-tool pass
 * `hooks`; use `attachFreehand` to gate them with the host client's hooks. Without `hooks` it prints a one-time notice. */
export function freehand(o: FreehandAdapterOptions = {}): FreehandAdapter {
  const a = new FreehandAdapter(o)
  if (!o.keepTools && !o.hooks && !hooksWarned) {
    hooksWarned = true
    freehandWarn.write(HOOKS_NOTICE + "\n")
  }
  return a
}

/** freehand + `c.withHarness`: the host's client with freehand layered on. Calls made through tn-tool pass c's hooks
 * (`hooks` overrides). */
export function attachFreehand(c: Client, o: FreehandAdapterOptions = {}): Client {
  return c.withHarness(new FreehandAdapter(o))
}

/** The building blocks without an adapter: the 0.32 bash tool for o and the history tool of h (h may be shared with historyHook(h)). */
export function freehandTools(o: FreehandAdapterOptions, h: History): Tool[] {
  const shell = o.shell && o.shell.length > 0 ? o.shell : ["bash", "-lc"]
  return [legacyBashTool(o.dir, shell), h.tool()]
}

registerHarness("freehand", HARNESS_API, (cfg) => {
  if (cfg === undefined || cfg === null) return freehand()
  if (typeof cfg === "object") return freehand(cfg as FreehandAdapterOptions)
  throw new Error("toolnexus/freehand: config must be an options object, got " + typeof cfg)
})

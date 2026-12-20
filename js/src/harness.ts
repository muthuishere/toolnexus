/**
 * The harness seam (SPEC §8D.1). A Harness is a "style" layered on the host's client: it adds to the
 * host's toolkit, appends to the host's system prompt and chains after the host's hooks. It never
 * replaces any of them, and a client with no harness is byte-identical to one built before the seam.
 */
import type { ClientOptions, Hooks, LLMOverride, MetricEvent } from "./client.js"
import type { RunInfo } from "./runinfo.js"
import type { Toolkit } from "./toolkit.js"

/** The version of the Harness interface. A harness built for another value is refused at registration. */
export const HARNESS_API = 1

/** What a harness may ask of the client. A host's explicit budgets always win over these. */
export interface ClientOverrides {
  /** Clears `ClientOptions.compactOnOverflow` (the style manages its own context). */
  disableCompaction?: boolean
  /** Turns `ClientOptions.stopRecovery` off. */
  disableStopRecovery?: boolean
  /** A suggested cap, used ONLY when the host left `maxTurns` unset (or 0). */
  maxTurns?: number
  /** Chained after the host's `onMetric` (host first). */
  onMetric?: (ev: MetricEvent) => void
  /** Offered a request the provider refused with a status that is not a context overflow (e.g. 400 or
   * 422), at most once per turn, before reactive compaction. An override with `messages` and/or `send`
   * retries the call once with it; undefined lets the error take its usual path. Layered harnesses are
   * asked in order; the first answer wins. */
  onRejected?: (ev: RejectedEvent) => LLMOverride | undefined | void | Promise<LLMOverride | undefined | void>
}

/** Passed to `ClientOverrides.onRejected`. */
export interface RejectedEvent {
  turn: number
  /** The provider's status and (redacted, capped) body. */
  status: number
  body: string
  /** What the refused request carried (`LLMOverride.send` when set). */
  messages: any[]
}

/** The seam between the tool-calling loop and a harness style. */
export interface Harness {
  /** The toolkit the loop runs for this turn: base plus the harness's tools (and any replaced or
   * hidden ones). `base` may be undefined. Called once per run, so it must be cheap and must not mutate base. */
  tools(base: Toolkit | undefined): Toolkit | undefined
  /** Optional: when present the client calls it, with the run (`RunInfo`), instead of `tools`. */
  toolsForRun?(run: RunInfo, base: Toolkit | undefined): Toolkit | undefined
  /** Optional: called synchronously when the run (or stream) returns, before control goes back to the caller. */
  endRun?(run: RunInfo): void
  /** Receives the host's system prompt and returns the one to use. */
  prompt(base: string): string
  /** Chained after the host's hooks (see `chainHooks`). May be undefined. */
  hooks(): Hooks | undefined
  /** Options the harness wants on the client; may be undefined. */
  clientOverrides(): ClientOverrides | undefined
  /** Releases what the harness holds. MUST be idempotent. */
  close(): void | Promise<void>
}

export type HarnessFactory = (config?: unknown) => Harness

export interface HarnessInfo {
  name: string
  api: number
}

/** Thrown when a harness name is not registered. */
export class UnknownHarnessError extends Error {
  constructor(readonly harnessName: string, readonly registered: string[]) {
    super(`toolnexus: unknown harness "${harnessName}" (registered: [${registered.join(" ")}])`)
    this.name = "UnknownHarnessError"
  }
}

/** Thrown when a harness is built for another HARNESS_API. */
export class HarnessApiError extends Error {
  constructor(readonly harnessName: string, readonly got: number, readonly want: number) {
    super(`toolnexus: harness "${harnessName}" targets harnessApi ${got}, this build is ${want}`)
    this.name = "HarnessApiError"
  }
}

const registry = new Map<string, { api: number; factory: HarnessFactory }>()

/** Registers a harness style under `name`. `api` is the HARNESS_API it was built for; any other value is
 * refused. Registering a name twice replaces the earlier factory. */
export function registerHarness(name: string, api: number, factory: HarnessFactory): void {
  if (!name || typeof factory !== "function") throw new Error("toolnexus: registerHarness needs a name and a factory")
  if (api !== HARNESS_API) throw new HarnessApiError(name, api, HARNESS_API)
  registry.set(name, { api, factory })
}

function harnessNames(): string[] {
  return [...registry.keys()].sort()
}

/** Builds the harness registered under `name` with `config`. */
export function lookupHarness(name: string, config?: unknown): Harness {
  const e = registry.get(name)
  if (!e) throw new UnknownHarnessError(name, harnessNames())
  return e.factory(config)
}

/** The registered harnesses (name + harnessApi), sorted by name. Empty means only the default loop exists. */
export function harnesses(): HarnessInfo[] {
  return harnessNames().map((name) => ({ name, api: registry.get(name)!.api }))
}

/** Merges h into opts without overwriting anything the host set. Returns a new options object. */
export function applyHarness(opts: ClientOptions, h: Harness): ClientOptions {
  const out: ClientOptions = { ...opts }
  const hooks = chainHooks(opts.hooks, h.hooks())
  if (hooks) out.hooks = hooks
  else delete out.hooks
  out.systemPrompt = h.prompt(opts.systemPrompt ?? "")
  const ov = h.clientOverrides()
  if (ov) {
    if (ov.disableCompaction) delete out.compactOnOverflow
    if (ov.disableStopRecovery) out.stopRecovery = false
    if (!opts.maxTurns && ov.maxTurns && ov.maxTurns > 0) out.maxTurns = ov.maxTurns
    if (ov.onRejected) {
      const prev = out.onRejected
      const mine = ov.onRejected
      out.onRejected = prev
        ? async (ev) => {
            const o = await prev(ev)
            return o ? o : mine(ev)
          }
        : mine
    }
    if (ov.onMetric) {
      const host = opts.onMetric
      const mine = ov.onMetric
      out.onMetric = (ev) => {
        host?.(ev)
        mine(ev)
      }
    }
  }
  delete out.harness
  delete out.harnessName
  delete out.harnessConfig
  return out
}

/**
 * Composes hook sets in argument order (put the host first): beforeLLM, beforeTool and afterTool run in
 * sequence, each seeing the previous one's rewrite (a beforeTool result short-circuits the rest); afterLLM
 * all run; afterRound injections are concatenated. A throw aborts, as for a single hook. Undefined sets and
 * fields are skipped; the result is undefined when nothing is set.
 */
export function chainHooks(...sets: (Hooks | undefined | null)[]): Hooks | undefined {
  const live = sets.filter((h): h is Hooks => !!h)
  if (live.length === 0) return undefined
  if (live.length === 1) return live[0]
  const out: Hooks = {}
  const bl = live.filter((h) => h.beforeLLM)
  const al = live.filter((h) => h.afterLLM)
  const bt = live.filter((h) => h.beforeTool)
  const at = live.filter((h) => h.afterTool)
  const ar = live.filter((h) => h.afterRound)
  if (bl.length) {
    out.beforeLLM = async (ev) => {
      let merged: { messages?: any[]; tools?: any[]; model?: string | null; send?: any[] } | undefined
      let cur = ev
      for (const h of bl) {
        const ov = await h.beforeLLM!(cur)
        if (!ov) continue
        merged ??= {}
        if (ov.messages) {
          merged.messages = ov.messages
          cur = { ...cur, messages: ov.messages }
        }
        if (ov.tools) {
          merged.tools = ov.tools
          cur = { ...cur, tools: ov.tools }
        }
        if (ov.model) {
          merged.model = ov.model
          cur = { ...cur, model: ov.model }
        }
        if (ov.send) merged.send = ov.send
      }
      return merged
    }
  }
  if (al.length) {
    out.afterLLM = async (ev) => {
      for (const h of al) await h.afterLLM!(ev)
    }
  }
  if (bt.length) {
    out.beforeTool = async (ev) => {
      let merged: { args?: Record<string, unknown>; result?: any } | undefined
      let cur = ev
      for (const h of bt) {
        const ov = await h.beforeTool!(cur)
        if (!ov) continue
        merged ??= {}
        if (ov.result) {
          merged.result = ov.result
          return merged
        }
        if (ov.args) {
          merged.args = ov.args
          cur = { ...cur, args: ov.args }
        }
      }
      return merged
    }
  }
  if (at.length) {
    out.afterTool = async (ev) => {
      let merged: { result?: any } | undefined
      let cur = ev
      for (const h of at) {
        const ov = await h.afterTool!(cur)
        if (!ov) continue
        merged ??= {}
        if (ov.result) {
          merged.result = ov.result
          cur = { ...cur, result: ov.result }
        }
      }
      return merged
    }
  }
  if (ar.length) {
    out.afterRound = async (ev) => {
      let merged: { inject?: string[] } | undefined
      for (const h of ar) {
        const inj = await h.afterRound!(ev)
        if (!inj) continue
        merged ??= {}
        merged.inject = [...(merged.inject ?? []), ...(inj.inject ?? [])]
      }
      return merged
    }
  }
  return out
}

/**
 * The run a hook, tool or harness call belongs to (SPEC §8D.1). The client scopes every run, ask and
 * stream to one `RunInfo`; read it from a hook or a tool with `runInfo()`. It lets a harness keep per-run
 * state when one client serves several runs at once.
 */
import { AsyncLocalStorage } from "node:async_hooks"
import type { ClientStyle, Hooks } from "./client.js"

export interface RunInfo {
  /** Unique per run in this process. */
  id: string
  /** The `ask` / `stream` id; empty for `run`. */
  conversationId: string
  /** The client's provider style. */
  style: ClientStyle
  /** The host's own hooks on the client running this run, before any harness's hooks were chained on
   * (undefined when none). A harness that runs tool calls on the model's behalf (freehand's tn-tool)
   * gates them with these, so they are per run and per client however the harness was layered. */
  hostHooks?: Hooks
  /** Aborted when the run (or stream) returns; with no harness layered on the client it never aborts. */
  signal: AbortSignal
}

/** @internal the client's scope; use {@link runInfo}. */
export const runInfoStore = new AsyncLocalStorage<RunInfo>()

/** The run the caller is inside (a hook, a tool or anything they await), or undefined outside a run. */
export function runInfo(): RunInfo | undefined {
  return runInfoStore.getStore()
}

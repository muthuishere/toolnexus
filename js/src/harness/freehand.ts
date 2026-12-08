/**
 * FreehandClient: an OPT-IN client style modelled on Microsoft's FreeHand. A tiny prompt, one shell
 * tool, and a tool that lets the model prune its own history. Built only on the public toolnexus
 * API; core is untouched. Import from "toolnexus/harness/freehand" — it is not re-exported by the
 * package root, so a program that never imports it pulls in nothing.
 */
import { spawn } from "node:child_process"
import { createClient, type Client, type ClientOptions, type RunResult } from "../client.js"
import { createToolkit, type Toolkit } from "../toolkit.js"
import { defineTool } from "../native.js"

// SPEC §8D.1: the Harness adapter (layers on the host's client via `client.withHarness`). The FreehandClient below is the older stand-alone client.
export * from "./freehand-adapter.js"

/** Describes only how the runtime works. */
export const FREEHAND_PROMPT =
  "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly."

export interface FreehandOptions {
  client: ClientOptions
  /** The interpreter, default ["bash", "-lc"]. */
  shell?: string[]
  /** Working directory for commands. */
  dir?: string
  /** Silences the one-time trusted-mode warning. */
  acknowledgeTrusted?: boolean
}

let warned = false

export class FreehandClient {
  private constructor(private readonly c: Client, private readonly tk: Toolkit) {}

  static async create(o: FreehandOptions): Promise<FreehandClient> {
    if (!o.acknowledgeTrusted && !warned) {
      warned = true
      process.stderr.write(
        "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set acknowledgeTrusted to silence.\n",
      )
    }
    const shell = o.shell && o.shell.length > 0 ? o.shell : ["bash", "-lc"]
    let pruned = false
    const tk = await createToolkit({ builtins: false })
    tk.register(
      defineTool({
        name: "bash",
        description: "Run a shell command; returns combined stdout/stderr.",
        inputSchema: {
          type: "object",
          required: ["command"],
          properties: { command: { type: "string" }, timeout_seconds: { type: "number" } },
        },
        run: (a, ctx) =>
          new Promise<string>((resolve) => {
            const secs = typeof a.timeout_seconds === "number" && a.timeout_seconds > 0 ? a.timeout_seconds : 120
            const p = spawn(shell[0], [...shell.slice(1), String(a.command)], {
              cwd: o.dir || undefined,
              stdio: ["ignore", "pipe", "pipe"],
            })
            let out = ""
            let timedOut = false
            p.stdout.on("data", (d) => (out += d))
            p.stderr.on("data", (d) => (out += d))
            const timer = setTimeout(() => {
              timedOut = true
              p.kill("SIGKILL")
            }, secs * 1000)
            const onAbort = () => p.kill("SIGKILL")
            ctx?.signal?.addEventListener("abort", onAbort, { once: true })
            const done = (code: number | null, err?: Error) => {
              clearTimeout(timer)
              ctx?.signal?.removeEventListener("abort", onAbort)
              if (err) resolve(out + "\n[exit: " + err.message + "]")
              else if (timedOut) resolve(out + "\n[exit: signal: killed]")
              else if (code !== 0) resolve(out + "\n[exit: exit status " + code + "]")
              else resolve(out)
            }
            p.on("error", (e) => done(null, e))
            p.on("close", (code) => done(code))
          }),
      }),
      defineTool({
        name: "history",
        description: "Prune stale tool output from your own context (prune=true).",
        inputSchema: { type: "object", properties: { prune: { type: "boolean" } } },
        run: async () => {
          pruned = true
          return "ok: older tool output will be stubbed"
        },
      }),
    )
    const co: ClientOptions = {
      ...o.client,
      systemPrompt: FREEHAND_PROMPT,
      hooks: {
        beforeLLM: (ev) => {
          if (!pruned) return
          // Everything but the last two messages: the prefix and the live turn stay untouched. The
          // tool message keeps its tool_call_id, so a stubbed result is never orphaned.
          const messages = ev.messages.map((m, i) =>
            m && typeof m === "object" && m.role === "tool" && i < ev.messages.length - 2
              ? { ...m, content: "[pruned by model]" }
              : m,
          )
          return { messages }
        },
      },
    }
    return new FreehandClient(createClient(co), tk)
  }

  run(prompt: string, signal?: AbortSignal): Promise<RunResult> {
    return this.c.run(prompt, { toolkit: this.tk, ...(signal ? { signal } : {}) })
  }

  /** Release the front toolkit. */
  close(): Promise<void> {
    return this.tk.close()
  }
}

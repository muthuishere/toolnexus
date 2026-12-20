/**
 * freehand's tn-tool bridge (SPEC §8D "Other host tools"): a POSIX sh script in a private directory that
 * talks to the host over named pipes (FIFOs), no network listener. The model's bash reaches every host tool
 * that is not a model tool with `tn-tool list [PREFIX] | help NAME | call NAME '<json>'`, gated by the host's
 * hooks like a model call. Linux and macOS.
 */
import { execFileSync } from "node:child_process"
import crypto from "node:crypto"
import fs from "node:fs"
import net from "node:net"
import os from "node:os"
import path from "node:path"
import type { Hooks } from "../client.js"
import { compareCodePoints } from "../order.js"
import type { Tool, ToolResult } from "../types.js"
import { pendingOf } from "../types.js"
import type { ContentPart } from "../content.js"
import type { Toolkit } from "../toolkit.js"
import { compactJSON, listDesc, TN_TOOL_SCRIPT, TN_TOOL_USAGE } from "./freehand-text.js"

/** The bridged tools of one run. */
export class ToolSet {
  readonly byKey = new Map<string, Tool>()
  readonly names: string[] = []
  constructor(readonly base: Toolkit, tools: Tool[]) {
    for (const t of tools) {
      if (this.byKey.has(t.name)) continue
      this.byKey.set(t.name, t)
      this.names.push(t.name)
    }
    this.names.sort(compareCodePoints)
  }
}

/** What one bash command may reach: the toolkit of the run that owns it, its bridged tools, its cancellation and
 * its call id (the parent of every bridged call it makes). */
export interface BridgeRun {
  /** Aborted when the bash command is cancelled or times out. */
  signal: AbortSignal
  set: ToolSet
  parent: string
  /** The hooks bridged calls pass (undefined: ungated). */
  hooks?: Hooks
  /** The number of model calls so far (the `turn` of the hook events). */
  turn?: () => number
  /** Stores a bridged tool's non-text parts and returns their announcement lines (undefined: parts are not saved). */
  save?: (parts: ContentPart[]) => string[]
}

class HookError extends Error {}
const PENDING = Symbol("pending")

/** How long Close keeps reading request lines already written (they are answered "bridge closed"). */
const DRAIN_WINDOW_MS = 150
/** How long, after Close, a handler still tries to hand tn-tool its reply (so a live tn-tool exits). */
const CLOSE_GRACE_MS = 2000
const CLOSED_REPLY = "tn-tool: bridge closed\n"

export interface Reply {
  run?: BridgeRun
  status: string
  out: string
}

export class Bridge {
  readonly runs = new Map<string, BridgeRun>()
  readonly ctl = new AbortController()
  private sock?: net.Socket
  private buf = ""
  private readonly pending = new Set<Promise<void>>()
  private closed = false

  /** `seq` numbers the bridged calls (<parent>.<n>), shared per adapter. */
  constructor(readonly dir: string, readonly seq: { n: number }) {}

  /** Starts a bridge: a private directory holding the script and the request FIFO, read until close. */
  static start(seq: { n: number }): Bridge {
    if (process.platform === "win32") throw new Error("the tn-tool bridge needs named pipes (POSIX); Windows is unsupported")
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "toolnexus-freehand-"))
    const dir = path.resolve(tmp)
    const fail = (e: unknown): never => {
      fs.rmSync(dir, { recursive: true, force: true })
      throw e
    }
    const b = new Bridge(dir, seq)
    try {
      fs.chmodSync(dir, 0o700)
      fs.writeFileSync(path.join(dir, "tn-tool"), TN_TOOL_SCRIPT, { mode: 0o700 })
      fs.chmodSync(path.join(dir, "tn-tool"), 0o700)
      const req = path.join(dir, "req")
      execFileSync("mkfifo", ["-m", "600", req], { stdio: "ignore" })
      // O_RDWR keeps the reader from ever seeing EOF between writers; O_NONBLOCK + net.Socket hands the fd to
      // the event loop, so close() can stop a pending read (a plain fs read would sit in the thread pool).
      const fd = fs.openSync(req, fs.constants.O_RDWR | fs.constants.O_NONBLOCK)
      b.sock = new net.Socket({ fd, readable: true, writable: false })
      b.sock.setEncoding("utf8")
      b.sock.on("data", (d: string) => b.onData(d))
      b.sock.on("error", () => {})
    } catch (e) {
      fail(e)
    }
    return b
  }

  /** Registers one bash command and returns its token; `leave` must be called when the command has finished. */
  enter(run: BridgeRun): { token: string; leave: () => void } {
    const token = crypto.randomBytes(16).toString("hex")
    this.runs.set(token, run)
    return { token, leave: () => void this.runs.delete(token) }
  }

  private onData(d: string): void {
    this.buf += d
    for (;;) {
      const i = this.buf.indexOf("\n")
      if (i < 0) return
      const line = this.buf.slice(0, i)
      this.buf = this.buf.slice(i + 1)
      const p: Promise<void> = this.handle(line).finally(() => this.pending.delete(p))
      this.pending.add(p)
    }
  }

  /** Cancels in-flight calls, atomically replaces the request FIFO with a symlink that cannot be opened (a path
   * through a regular file), so a tn-tool that has not opened req yet fails at once, reads the lines already
   * written for a short window (answered "bridge closed"), waits for every handler and removes the directory. */
  async close(): Promise<void> {
    if (this.closed) return
    this.closed = true
    this.ctl.abort()
    const req = path.join(this.dir, "req"), tomb = path.join(this.dir, "req.closed")
    try {
      fs.symlinkSync("tn-tool/closed", tomb)
      fs.renameSync(tomb, req)
    } catch {
      try {
        fs.rmSync(req, { force: true })
      } catch {
        /* gone */
      }
    }
    await new Promise((r) => setTimeout(r, DRAIN_WINDOW_MS))
    this.sock?.destroy()
    while (this.pending.size > 0) await Promise.all([...this.pending])
    for (let i = 0; i < 3; i++) {
      try {
        fs.rmSync(this.dir, { recursive: true, force: true })
        return
      } catch {
        await new Promise((r) => setTimeout(r, 10))
      }
    }
  }

  private inDir(p: string, prefix: string): boolean {
    return path.dirname(path.normalize(p)) === this.dir && path.basename(p).startsWith(prefix)
  }

  private async handle(line: string): Promise<void> {
    const tab = line.indexOf("\t")
    if (tab < 0) return
    const replyPath = line.slice(0, tab), payload = line.slice(tab + 1)
    if (!this.inDir(replyPath, "r.")) return // no reply path we may write to
    let body: string | undefined
    if (payload.startsWith("@")) {
      const qp = payload.slice(1)
      try {
        if (!this.inDir(qp, "q.") || !fs.lstatSync(qp).isFile()) throw new Error("bad request file")
        body = fs.readFileSync(qp, "utf8")
        fs.rmSync(qp, { force: true })
      } catch {
        body = undefined
      }
    } else {
      body = Buffer.from(payload, "base64").toString("utf8")
    }
    let status = "exit 2", out = "tn-tool: bad request\n"
    let run: BridgeRun | undefined
    if (body !== undefined) ({ run, status, out } = await this.dispatch(body))
    const signal = this.replyContext(run)
    await writeReply(signal.signal, replyPath, Buffer.from(status + "\n" + out, "utf8"))
    signal.done()
  }

  /** Bounds how long the host waits for tn-tool to open its reply FIFO: the bash command's own signal (cancel,
   * timeout; a killed tn-tool never opens it), and a grace after close. A request naming no live command gets a few seconds. */
  private replyContext(run: BridgeRun | undefined): { signal: AbortSignal; done: () => void } {
    const ac = new AbortController()
    const timers: ReturnType<typeof setTimeout>[] = []
    const stop: (() => void)[] = []
    const abort = () => ac.abort()
    if (run) {
      if (run.signal.aborted) abort()
      else {
        run.signal.addEventListener("abort", abort, { once: true })
        stop.push(() => run.signal.removeEventListener("abort", abort))
      }
    } else timers.push(setTimeout(abort, 5000))
    const onClose = () => timers.push(setTimeout(abort, CLOSE_GRACE_MS))
    if (this.ctl.signal.aborted) onClose()
    else {
      this.ctl.signal.addEventListener("abort", onClose, { once: true })
      stop.push(() => this.ctl.signal.removeEventListener("abort", onClose))
    }
    return { signal: ac.signal, done: () => { for (const t of timers) clearTimeout(t); for (const s of stop) s() } }
  }

  /** Runs one request and returns the reply status line and output. */
  async dispatch(body: string): Promise<Reply> {
    // The script puts "args" last and its value raw (the model's text); split it off so a malformed value is
    // reported as such and not as a bad request.
    let s = body
    let rawArgs = "", hasArgs = false
    const i = s.indexOf(',"args":')
    if (i >= 0 && s.endsWith("}")) {
      rawArgs = s.slice(i + ',"args":'.length, s.length - 1)
      s = s.slice(0, i) + "}"
      hasArgs = true
    }
    let env: { op?: string; name?: string; parent?: string; run?: string }
    try {
      const v = JSON.parse(s)
      if (!v || typeof v !== "object" || Array.isArray(v)) throw new Error("not an object")
      env = { op: asStr(v.op), name: asStr(v.name), parent: asStr(v.parent), run: asStr(v.run) }
    } catch {
      return { status: "exit 2", out: TN_TOOL_USAGE + "\n" }
    }
    if (this.ctl.signal.aborted) return { status: "err", out: CLOSED_REPLY }
    const run = this.runs.get(env.run ?? "")
    if (!run) return { status: "exit 2", out: "tn-tool: no tool bridge in this shell\n" }
    const set = run.set
    const name = env.name ?? ""
    const unknown = (): Reply => ({ run, status: "exit 2", out: "tn-tool: unknown tool " + name + "\n" })
    switch (env.op) {
      case "list": {
        let out = ""
        for (const n of set.names) if (n.startsWith(name)) out += n + " - " + listDesc(set.byKey.get(n)!.description) + "\n"
        return { run, status: "ok", out }
      }
      case "help": {
        const t = set.byKey.get(name)
        if (!t) return unknown()
        return { run, status: "ok", out: t.name + "\n" + t.description + "\n" + compactJSON(t.inputSchema) + "\n" }
      }
      case "call": {
        const t = set.byKey.get(name)
        if (!t) return unknown()
        let args: Record<string, unknown> = {}
        if (hasArgs) {
          let v: unknown
          try {
            v = JSON.parse(rawArgs)
          } catch (e) {
            return { run, status: "exit 2", out: "tn-tool: invalid JSON arguments: " + jsonDetail(e) + "\n" }
          }
          if (!v || typeof v !== "object" || Array.isArray(v)) return { run, status: "exit 2", out: "tn-tool: invalid JSON arguments: not a JSON object\n" }
          args = v as Record<string, unknown>
        }
        let res: ToolResult
        try {
          res = await this.call(run, t, args)
        } catch (e) {
          if (this.ctl.signal.aborted) return { run, status: "err", out: CLOSED_REPLY }
          if (e === PENDING) return { run, status: "exit 1", out: "tn-tool: " + t.name + " needs host input and cannot run from bash\n" }
          if (e instanceof HookError) return { run, status: "exit 1", out: "tn-tool: hook error: " + e.message + "\n" }
          return { run, status: "err", out: e instanceof Error ? e.message : String(e) }
        }
        if (this.ctl.signal.aborted) return { run, status: "err", out: CLOSED_REPLY }
        const out = withPartLines(res.output, run, res.parts)
        return { run, status: res.isError ? "err" : "ok", out }
      }
    }
    return { run, status: "exit 2", out: TN_TOOL_USAGE + "\n" }
  }

  /** Runs one bridged call the way the client loop runs a model tool call: beforeTool (the host's permission gate:
   * it may deny, answer or rewrite args), execute (callId = the bridged id), afterTool. Its id is <parent>.<n> and
   * parentId is the bash call id. It is cancelled with the bash command and by close. A hook error is non-fatal
   * (HookError); a suspension throws PENDING without afterTool. No tool metric is emitted. */
  private async call(run: BridgeRun, t: Tool, args: Record<string, unknown>): Promise<ToolResult> {
    const ac = new AbortController()
    const abort = () => ac.abort()
    for (const s of [run.signal, this.ctl.signal]) {
      if (s.aborted) abort()
      else s.addEventListener("abort", abort, { once: true })
    }
    try {
      const id = `${run.parent}.${++this.seq.n}`
      const h = run.hooks
      const turn = run.turn?.() ?? 0
      if (h?.beforeTool) {
        let ov
        try {
          ov = await h.beforeTool({ name: t.name, args, id, parentId: run.parent, turn, hints: t.hints })
        } catch (e) {
          throw new HookError(e instanceof Error ? e.message : String(e))
        }
        if (ov) {
          if (ov.result) return ov.result // denied or answered by the gate; the tool does not run
          if (ov.args) args = ov.args
        }
      }
      const cur = run.set.base.get(t.name)
      if (!cur) return { output: "Unknown tool: " + t.name, isError: true }
      let res: ToolResult
      try {
        res = await cur.execute(args ?? {}, { signal: ac.signal, callId: id })
      } catch (e) {
        res = { output: `tool ${t.name} panicked: ${e instanceof Error ? e.message : String(e)}`, isError: true }
      }
      if (pendingOf(res)) throw PENDING
      if (h?.afterTool) {
        let ov
        try {
          ov = await h.afterTool({ name: t.name, args, result: res, id, parentId: run.parent, turn })
        } catch (e) {
          throw new HookError(e instanceof Error ? e.message : String(e))
        }
        if (ov?.result) res = ov.result
      }
      return res
    } finally {
      run.signal.removeEventListener("abort", abort)
      this.ctl.signal.removeEventListener("abort", abort)
    }
  }
}

function asStr(v: unknown): string {
  return typeof v === "string" ? v : ""
}

/** Appends one announcement line per saved non-text part after a bridged tool's text output. */
function withPartLines(out: string, run: BridgeRun, parts: ContentPart[] | undefined): string {
  if (!parts || parts.length === 0 || !run.save) return out
  const lines = run.save(parts)
  if (lines.length === 0) return out
  if (out !== "" && !out.endsWith("\n")) out += "\n"
  return out + lines.join("\n") + "\n"
}

/** Opens tn-tool's reply FIFO without blocking (retrying until the script has opened its end, or the signal
 * aborts: a killed tn-tool never does) and writes the reply. The path is removed afterwards, so a killed script
 * leaves nothing behind. */
export async function writeReply(signal: AbortSignal, p: string, data: Buffer): Promise<void> {
  try {
    let st: fs.Stats
    try {
      st = fs.lstatSync(p)
    } catch {
      return
    }
    if (!st.isFIFO()) return
    let fd = -1
    for (let delay = 1; ; ) {
      try {
        fd = fs.openSync(p, fs.constants.O_WRONLY | fs.constants.O_NONBLOCK | fs.constants.O_NOFOLLOW)
        break
      } catch (e) {
        const code = (e as NodeJS.ErrnoException).code
        if (code !== "ENXIO" && code !== "EINTR") return
      }
      if (signal.aborted) return
      await new Promise<void>((r) => {
        let t: ReturnType<typeof setTimeout> | undefined
        const done = () => {
          if (t) clearTimeout(t)
          signal.removeEventListener("abort", done)
          r()
        }
        t = setTimeout(done, delay)
        signal.addEventListener("abort", done, { once: true })
      })
      if (signal.aborted) return
      if (delay < 50) delay *= 2
    }
    const w = new net.Socket({ fd, readable: false, writable: true })
    await new Promise<void>((resolve) => {
      const onAbort = () => w.destroy()
      signal.addEventListener("abort", onAbort, { once: true })
      w.on("error", () => {})
      w.on("close", () => {
        signal.removeEventListener("abort", onAbort)
        resolve()
      })
      w.end(data)
    })
  } finally {
    try {
      fs.rmSync(p, { force: true })
    } catch {
      /* gone */
    }
  }
}

/** A JSON.parse failure's text without its parenthesised position (the detail is runtime-specific; SPEC §8D leaves it unpinned). */
function jsonDetail(e: unknown): string {
  return (e instanceof Error ? e.message : String(e)).replace(/\s*\([^)]*\)/g, "").replace(/\n/g, " ")
}

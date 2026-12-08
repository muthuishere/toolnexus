/**
 * Code runtime: executes model-written JavaScript in a long-lived child (node or bun) over runtime
 * protocol v1 (SPEC §8D). A CodeRuntime opens Sessions over a set of Operations (name, schema, handler);
 * scripts reach them as `ops.<name>(args)`. Sessions keep top-level declarations between runs, support
 * detached runs collected with poll, per-run cancellation, and a host-side watchdog (a synchronous
 * infinite loop cannot be interrupted inside the engine, so the host kills the child and reports the
 * session lost). node and bun are NOT sandboxes: a script has the engine's full authority.
 */
import { spawn, spawnSync, type ChildProcess } from "node:child_process"
import { createHash } from "node:crypto"
import fs from "node:fs"
import path from "node:path"
import { atomicWrite, hostStartedAt, procStartTime, removeEntry, rfc3339, sweepQuiet, writeEntry, writeEntryIfPresent, type Entry } from "./ledger.js"
import { stateDir } from "./state.js"

export * from "./ledger.js"
export { stateDir, procsDir } from "./state.js"

/** The runtime protocol version this module speaks. */
export const PROTOCOL_VERSION = 1

/** The oldest engines the driver is supported on. node: the driver header requires >=18. bun: 1.3.14 is
 * the oldest run against the conformance cases, so that is the floor until a lower one is tested. */
export const MIN_VERSIONS: Record<string, string> = { node: "18.0.0", bun: "1.3.14" }

/** Attributes one operation call to the run and session that made it. */
export interface CallInfo {
  id: number
  run: string
  session: string
  name: string
  /** The `context` passed to `Session.run` for the run that made this call. */
  context?: unknown
}

/** One host capability scripts can call as `ops.<name>(args)`. A dotted name (a.b) is reachable as ops.a.b(args).
 * `waiting` marks an operation that blocks on a human or other slow party: while a call to it is outstanding
 * the run's time limit is paused (host watchdog and engine alike). `signal` aborts when the run is cancelled,
 * finished or the session closes. */
export interface Operation {
  name: string
  description?: string
  schema?: Record<string, unknown>
  waiting?: boolean
  handler(call: CallInfo, args: Record<string, unknown>, signal: AbortSignal): unknown | Promise<unknown>
}

/** One pre-flight finding (syntax error or unknown operation). */
export interface Diagnostic {
  line: number
  col: number
  message: string
  hint?: string
}

export function diagnosticString(d: Diagnostic): string {
  return `${d.line}:${d.col} ${d.message}` + (d.hint ? ` (did you mean ${d.hint}?)` : "")
}

export interface RunOptions {
  /** Exposed to the script as the global `input`. */
  input?: unknown
  /** The run's time limit in ms (0/absent = the runtime default). The clock pauses while a waiting call is outstanding. */
  timeoutMs?: number
  /** Return a handle after `detachAfterMs` (0 = immediately) when the run is still going; collect it with `poll`. */
  detach?: boolean
  detachAfterMs?: number
  /** Caps this run: max_calls, max_events. */
  limits?: Record<string, number>
  /** Aborting cancels the run (not the session); `run` then rejects with a CancelledError. */
  signal?: AbortSignal
  /** Opaque value handed back on every CallInfo of this run. */
  context?: unknown
}

/** The outcome of a run or a poll. `status` is running, done, error, cancelled, timeout, limit or check. */
export interface RunResult {
  status: string
  done: boolean
  detached: boolean
  handle: string
  value?: unknown
  error: string
  events: string[]
  diagnostics: Diagnostic[]
  limit: string
}

export interface SessionVar {
  name: string
  info: Record<string, unknown>
}

/** One persistent script scope backed by one engine child. */
export interface Session {
  readonly id: string
  run(src: string, o?: RunOptions): Promise<RunResult>
  /** Reports syntax errors and unknown operation names; runs nothing. */
  check(src: string): Promise<Diagnostic[]>
  /** The events since the last poll and, when done, the outcome of a detached run; waits up to `waitMs`. */
  poll(handle: string, waitMs?: number): Promise<RunResult>
  cancel(handle: string): Promise<boolean>
  vars(): Promise<SessionVar[]>
  /** Clears the session scope (running runs are cancelled). */
  reset(): Promise<void>
  /** Replaces the operation set; the scope is kept. */
  setOperations(ops: Operation[]): Promise<void>
  /** Ends the session and its child. Idempotent. */
  close(): Promise<void>
}

export interface SessionOptions {
  /** Names the session (default: generated). It is the ledger key. */
  id?: string
  /** Session-wide defaults (max_calls, max_events). */
  limits?: Record<string, number>
  /** Receives each print() line as it happens. */
  onLog?: (run: string, text: string) => void
}

/** A resolved engine ready to open sessions. */
export interface CodeRuntime {
  name(): string
  version(): string
  open(ops: Operation[], o?: SessionOptions): Promise<Session>
  /** Ends every session this runtime opened. Idempotent. */
  close(): Promise<void>
}

/** Thrown at creation when an engine is not usable. */
export class RuntimeUnavailableError extends Error {
  constructor(
    readonly runtime: string,
    /** "missing", "too-old" or "broken". */
    readonly reason: "missing" | "too-old" | "broken",
    readonly detail: { version?: string; min?: string; cause?: unknown } = {},
  ) {
    super(RuntimeUnavailableError.describe(runtime, reason, detail))
    this.name = "RuntimeUnavailableError"
  }
  get version(): string {
    return this.detail.version ?? ""
  }
  get min(): string {
    return this.detail.min ?? ""
  }
  private static describe(runtime: string, reason: string, d: { version?: string; min?: string; cause?: unknown }): string {
    const c = d.cause instanceof Error ? d.cause.message : String(d.cause ?? "")
    if (reason === "too-old") return `coderuntime: runtime "${runtime}" version ${d.version} is below the minimum ${d.min}`
    if (reason === "missing") return `coderuntime: runtime "${runtime}" not found on PATH: ${c}`
    return `coderuntime: runtime "${runtime}" unusable: ${c}`
  }
}

/** Thrown when the engine child died or was killed by the host watchdog; the scope is gone and the session must be reopened. */
export class SessionLostError extends Error {
  constructor(readonly session: string, readonly reason: string, /** True when the host watchdog killed an unresponsive child. */ readonly timeout = false) {
    super(`coderuntime: session ${session} lost: ${reason}`)
    this.name = "SessionLostError"
  }
}

/** Thrown by `Session.run` when its signal aborted; `result` is what the engine reported for the stopped run. */
export class CancelledError extends Error {
  constructor(readonly result?: RunResult) {
    super("cancelled")
    this.name = "CancelledError"
  }
}

export interface Config {
  /** Holds the driver copy and the process ledger (default: the toolnexus state directory). */
  stateDir?: string
  /** A run's limit when RunOptions.timeoutMs is unset (default 120000). */
  defaultTimeoutMs?: number
  /** How long past a run's limit the host waits before probing the child and killing it if silent (default 3000). */
  watchdogGraceMs?: number
  /** Bounds control requests (check, cancel, vars, ...); no reply means the child is wedged (default 10000). */
  replyTimeoutMs?: number
  /** How often the ledger entry's lastSeenAt is refreshed (default 30000). */
  heartbeatMs?: number
  /** Overrides the engine binary (a name or path) for a "node" or "bun" runtime; version checks still apply. */
  command?: string
  /** Injectable for tests (defaults: a PATH search, and running the binary with its args). */
  lookPath?: (bin: string) => string
  exec?: (file: string, args: string[]) => string
  /** Runs this driver file instead of the embedded one (tests). */
  driverPath?: string
}

// --------------------------------------------------------------------------- driver

const driverSource = fs.readFileSync(new URL("./driver.mjs", import.meta.url))

/** The hex sha256 of the embedded driver (must equal conformance/code-runtime/driver.mjs). */
export function driverSha256(): string {
  return createHash("sha256").update(driverSource).digest("hex")
}

/** A copy of the embedded driver. */
export function driverBytes(): Buffer {
  return Buffer.from(driverSource)
}

/** Writes the embedded driver to <stateDir>/driver-<sha256>.mjs (atomically, once) and returns its path. The engine
 * is run by path so stdin stays free for the protocol. */
export function ensureDriver(dir?: string): string {
  const d = dir || stateDir()
  fs.mkdirSync(d, { recursive: true })
  const p = path.join(d, `driver-${driverSha256()}.mjs`)
  try {
    if (createHash("sha256").update(fs.readFileSync(p)).digest("hex") === driverSha256()) return p
  } catch {
    /* write below */
  }
  atomicWrite(p, driverSource)
  return p
}

// --------------------------------------------------------------------------- engines

function parseVersion(s: string): [number, number, number] | undefined {
  const m = /(\d+)\.(\d+)(?:\.(\d+))?/.exec(s)
  if (!m) return undefined
  return [Number(m[1]), Number(m[2]), Number(m[3] ?? 0)]
}

function versionLess(a: number[], b: number[]): boolean {
  for (let i = 0; i < 3; i++) if (a[i] !== b[i]) return a[i] < b[i]
  return false
}

function defaultLookPath(bin: string): string {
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
  throw new Error(`executable file not found in PATH (${bin})`)
}

function defaultExec(file: string, args: string[]): string {
  const r = spawnSync(file, args, { encoding: "utf8", timeout: 10_000 })
  if (r.error) throw r.error
  if (r.status !== 0) throw new Error(`exit status ${r.status}`)
  return (r.stdout ?? "") + (r.stderr ?? "")
}

interface Engine {
  name: string
  path: string
  version: string
}

function resolveEngine(name: string, cfg: Config): Engine {
  const bin = cfg.command || name
  let p: string
  try {
    p = (cfg.lookPath ?? defaultLookPath)(bin)
  } catch (e) {
    throw new RuntimeUnavailableError(name, "missing", { cause: e })
  }
  let text: string
  try {
    text = (cfg.exec ?? defaultExec)(p, ["--version"]).trim()
  } catch (e) {
    throw new RuntimeUnavailableError(name, "broken", { cause: new Error(`${bin} --version: ${e instanceof Error ? e.message : e}`) })
  }
  const v = parseVersion(text)
  if (!v) throw new RuntimeUnavailableError(name, "broken", { cause: new Error(`${bin} --version printed "${text}"`) })
  const min = MIN_VERSIONS[name]
  const mv = min ? parseVersion(min) : undefined
  if (mv && versionLess(v, mv)) throw new RuntimeUnavailableError(name, "too-old", { version: v.join("."), min })
  return { name, path: p, version: v.join(".") }
}

export type RuntimeFactory = (cfg: Config) => CodeRuntime

const factories = new Map<string, RuntimeFactory>()

/** Adds a runtime under `name` (replacing an earlier one). A factory MUST throw a RuntimeUnavailableError at once when its engine is missing or too old. */
export function registerRuntime(name: string, f: RuntimeFactory): void {
  factories.set(name, f)
}

/** Registered runtime names, sorted. */
export function runtimeNames(): string[] {
  return [...factories.keys()].sort()
}

/** Resolves the runtime registered under `name` ("node", "bun", "auto"; "" is auto). An unknown name is an error naming the registered ones. */
export function createCodeRuntime(name = "auto", cfg: Config = {}): CodeRuntime {
  const f = factories.get(name || "auto")
  if (!f) throw new Error(`coderuntime: unknown runtime "${name}" (registered: ${runtimeNames().join(", ")})`)
  return f(cfg)
}

for (const n of ["node", "bun"]) registerRuntime(n, (cfg) => new EngineRuntime(resolveEngine(n, cfg), cfg))
registerRuntime("auto", (cfg) => {
  const errs: string[] = []
  for (const n of ["node", "bun"]) {
    try {
      return new EngineRuntime(resolveEngine(n, cfg), cfg)
    } catch (e) {
      errs.push(e instanceof Error ? e.message : String(e))
    }
  }
  throw new RuntimeUnavailableError("auto", "missing", { cause: new Error("no usable engine: " + errs.join("; ")) })
})

// --------------------------------------------------------------------------- engine runtime

export type Wire = Record<string, any>

export class Tail {
  private b = ""
  constructor(private readonly max = 4096) {}
  add(s: string): void {
    this.b += s
    if (this.b.length > this.max) this.b = this.b.slice(this.b.length - this.max)
  }
  toString(): string {
    return this.b.trim()
  }
}

class EngineRuntime implements CodeRuntime {
  private readonly cfg: Required<Pick<Config, "defaultTimeoutMs" | "watchdogGraceMs" | "replyTimeoutMs" | "heartbeatMs">> & Config
  readonly sessions = new Set<EngineSession>()
  private n = 0
  private shut = false
  constructor(private readonly e: Engine, cfg: Config) {
    this.cfg = { defaultTimeoutMs: 120_000, watchdogGraceMs: 3_000, replyTimeoutMs: 10_000, heartbeatMs: 30_000, ...stripUndefined(cfg) }
  }
  name(): string {
    return this.e.name
  }
  version(): string {
    return this.e.version
  }
  config(): typeof this.cfg {
    return this.cfg
  }
  async close(): Promise<void> {
    this.shut = true
    await Promise.all([...this.sessions].map((s) => s.close()))
  }

  /** Spawns one engine child, completes the handshake (version, create, session.open) and records the child in the
   * process ledger before any script runs. */
  async open(ops: Operation[], o: SessionOptions = {}): Promise<Session> {
    if (this.shut) throw new Error("coderuntime: runtime is closed")
    const n = ++this.n
    const id = o.id || `s${process.pid}-${Date.now()}-${n}`
    const driver = this.cfg.driverPath || ensureDriver(this.cfg.stateDir)
    const startedAt = new Date()
    const s = new EngineSession(this, this.cfg, this.e.path, driver, id, o)
    s.setOps(ops)
    try {
      await s.handshake()
    } catch (e) {
      s.kill()
      await s.exited
      throw e
    }
    let procStart = ""
    try {
      procStart = procStartTime(s.pid!)
    } catch {
      /* unverifiable */
    }
    const entry: Entry = {
      pid: s.pid!,
      startedAt: rfc3339(startedAt),
      procStart,
      hostPid: process.pid,
      hostStartedAt: hostStartedAt(),
      runtime: this.e.name,
      runtimeVersion: this.e.version,
      sessionId: id,
      lastSeenAt: rfc3339(startedAt),
    }
    try {
      writeEntry(this.cfg.stateDir, entry)
    } catch (e) {
      s.kill()
      await s.exited
      throw new Error(`coderuntime: writing ledger entry: ${e instanceof Error ? e.message : e}`)
    }
    s.entry = entry
    this.sessions.add(s)
    s.startHeartbeat()
    return s
  }
}

function stripUndefined<T extends object>(o: T): T {
  return Object.fromEntries(Object.entries(o).filter(([, v]) => v !== undefined)) as T
}

/** The process-and-wire layer shared by every session: one engine child running the driver, protocol v1 as JSON lines
 * on its stdin/stdout, stderr kept as a short tail. Exported so conformance tooling can speak the protocol through the
 * same spawn, argv tag and line framing the host itself uses. */
export class DriverChannel {
  readonly tail = new Tail()
  readonly exited: Promise<void>
  hasExited = false
  private readonly child: ChildProcess
  private markExited!: () => void

  constructor(enginePath: string, driverPath: string, procId: string, onMessage: (m: Wire) => void, onExit: () => void = () => {}) {
    this.exited = new Promise<void>((r) => (this.markExited = r))
    const child = spawn(enginePath, [driverPath, "--toolnexus-proc=" + procId], {
      env: { ...process.env, TOOLNEXUS_PROC: procId },
      stdio: ["pipe", "pipe", "pipe"],
    })
    this.child = child
    child.stdin!.on("error", () => {})
    child.stderr!.setEncoding("utf8")
    child.stderr!.on("data", (d: string) => this.tail.add(d))
    child.stdout!.setEncoding("utf8")
    let buf = ""
    child.stdout!.on("data", (d: string) => {
      buf += d
      let i: number
      while ((i = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, i)
        buf = buf.slice(i + 1)
        if (!line) continue
        let m: Wire
        try {
          m = JSON.parse(line)
        } catch {
          continue
        }
        onMessage(m)
      }
    })
    const gone = () => {
      if (this.hasExited) return
      this.hasExited = true
      onExit()
      this.markExited()
    }
    child.on("error", (e) => {
      this.tail.add(e.message)
      gone()
    })
    child.on("close", gone)
  }

  get pid(): number | undefined {
    return this.child.pid
  }

  /** Writes one protocol message; throws when stdin is closed. */
  write(msg: unknown): void {
    const stdin = this.child.stdin!
    if (stdin.destroyed || !stdin.writable) throw new Error("coderuntime: writing to engine: stdin closed")
    stdin.write(JSON.stringify(msg) + "\n")
  }

  /** Closes stdin (the driver exits on it). */
  endInput(): void {
    try {
      this.child.stdin!.end()
    } catch {
      /* gone */
    }
  }

  kill(): void {
    try {
      this.child.kill("SIGKILL")
    } catch {
      /* gone */
    }
  }
}

interface RunState {
  id: string
  ac: AbortController
  limitMs: number
  waiting: number
  detached: boolean
  done: boolean
  context: unknown
}

interface Waiter {
  resolve(m: Wire): void
  reject(e: unknown): void
}

class EngineSession implements Session {
  entry?: Entry
  private readonly chan: DriverChannel
  private readonly waits = new Map<number, Waiter>()
  private ops = new Map<string, Operation>()
  private readonly runs = new Map<string, RunState>()
  private nextId = 0
  private nextRun = 0
  private lost?: SessionLostError
  private closed = false
  private hb?: ReturnType<typeof setInterval>
  private readonly watchers = new Set<ReturnType<typeof setInterval>>()

  constructor(
    private readonly rt: EngineRuntime,
    private readonly cfg: ReturnType<EngineRuntime["config"]>,
    enginePath: string,
    driverPath: string,
    readonly id: string,
    private readonly o: SessionOptions,
  ) {
    this.chan = new DriverChannel(enginePath, driverPath, id, (m) => this.dispatch(m), () => this.onExit())
  }

  get pid(): number | undefined {
    return this.chan.pid
  }

  get exited(): Promise<void> {
    return this.chan.exited
  }

  private onExit(): void {
    this.lose("engine process exited", false)
    removeEntry(this.cfg.stateDir, this.id)
  }

  setOps(ops: Operation[]): void {
    this.ops = new Map(ops.map((o) => [o.name, o]))
  }

  private opsWire(): Wire[] {
    return [...this.ops.values()].map((o) => {
      const w: Wire = { name: o.name }
      if (o.description) w.description = o.description
      if (o.schema) w.schema = o.schema
      if (o.waiting) w.waiting = true
      return w
    })
  }

  async handshake(): Promise<void> {
    const r = await this.request("version", undefined, 15_000).catch((e) => Promise.reject(this.withTail(e)))
    if (!r.result || r.result.protocol !== PROTOCOL_VERSION) {
      throw new Error(`coderuntime: engine driver speaks protocol ${JSON.stringify(r.result)}, host speaks ${PROTOCOL_VERSION}`)
    }
    const p: Wire = { operations: this.opsWire() }
    if (this.o.limits) p.limits = this.o.limits
    try {
      await this.mustOK("create", p)
      await this.mustOK("session.open", { session: this.id })
    } catch (e) {
      throw this.withTail(e)
    }
  }

  private withTail(e: unknown): Error {
    const err = e instanceof Error ? e : new Error(String(e))
    const t = this.chan.tail.toString()
    return t ? new Error(`${err.message} (engine stderr: ${t})`, { cause: err }) : err
  }

  private async mustOK(method: string, params?: Wire): Promise<Wire> {
    const m = await this.request(method, params)
    if (!m.ok) throw new Error(`coderuntime: ${method}: ${m.error}`)
    return m.result ?? {}
  }

  private lostErr(): Error {
    return this.lost ?? new Error("coderuntime: session is closed")
  }

  /** Sends one request; a silent child (no reply within replyTimeoutMs) is wedged, so the session is lost. */
  private request(method: string, params?: Wire, replyTimeoutMs = 0): Promise<Wire> {
    const w = this.send(method, params)
    return this.await_(w, method, replyTimeoutMs)
  }

  private send(method: string, params?: Wire): { id: number; promise: Promise<Wire> } {
    if (this.lost) return { id: 0, promise: Promise.reject(this.lost) }
    if (this.closed) return { id: 0, promise: Promise.reject(new Error("coderuntime: session is closed")) }
    const id = ++this.nextId
    const promise = new Promise<Wire>((resolve, reject) => this.waits.set(id, { resolve, reject }))
    const msg: Wire = { id, method }
    if (params) msg.params = params
    try {
      this.write(msg)
    } catch (e) {
      this.waits.delete(id)
      return { id, promise: Promise.reject(e) }
    }
    return { id, promise }
  }

  private await_(w: { id: number; promise: Promise<Wire> }, method: string, replyTimeoutMs = 0): Promise<Wire> {
    const ms = replyTimeoutMs || this.cfg.replyTimeoutMs
    let timer: ReturnType<typeof setTimeout>
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(() => {
        this.waits.delete(w.id)
        reject(this.lose(`no reply to "${method}" within ${ms}ms (engine wedged)`, true))
      }, ms)
    })
    return Promise.race([w.promise, timeout]).finally(() => clearTimeout(timer))
  }

  private write(msg: unknown): void {
    try {
      this.chan.write(msg)
    } catch (e) {
      throw this.withTail(e)
    }
  }

  private dispatch(m: Wire): void {
    if (m.call && typeof m.call === "object") return this.onCall(m.call)
    if (typeof m.log === "string") {
      this.o.onLog?.(typeof m.run === "string" ? m.run : "", m.log)
      return
    }
    if (typeof m.id === "number") {
      const w = this.waits.get(m.id)
      this.waits.delete(m.id)
      w?.resolve(m)
    }
  }

  private onCall(c: Wire): void {
    const callId = Number(c.id)
    const run = String(c.run ?? "")
    const name = String(c.name ?? "")
    const args = c.args && typeof c.args === "object" && !Array.isArray(c.args) ? (c.args as Record<string, unknown>) : {}
    let waiting = c.waiting === true
    let st = this.runs.get(run)
    const op = this.ops.get(name)
    if (st?.done) st = undefined
    if (op?.waiting) waiting = true
    if (st && waiting) st.waiting++
    const reply = (res: unknown, err?: unknown) => {
      if (st && waiting) st.waiting--
      const msg: Wire = { id: callId }
      if (err !== undefined) {
        msg.ok = false
        msg.error = err instanceof Error ? err.message : String(err)
      } else {
        msg.ok = true
        msg.result = res === undefined ? null : res
      }
      try {
        this.write({ callResult: msg })
      } catch {
        /* the engine is gone */
      }
    }
    if (!st || !op || !op.handler) {
      queueMicrotask(() => reply(undefined, new Error(`operation "${name}" unavailable (run "${run}" finished or unknown)`)))
      return
    }
    const run_ = st
    Promise.resolve()
      .then(() => op.handler({ id: callId, run, session: this.id, name, context: run_.context }, args, run_.ac.signal))
      .then(
        (res) => reply(res),
        (err) => reply(undefined, err ?? new Error("operation failed")),
      )
  }

  /** Marks the session lost, kills the child and fails everything in flight. The first reason wins. */
  lose(reason: string, timeout: boolean): Error {
    if (!this.lost && !this.closed) this.lost = new SessionLostError(this.id, reason, timeout)
    const e = this.lost
    const waits = [...this.waits.values()]
    this.waits.clear()
    if (e) this.kill()
    for (const w of waits) w.reject(e ?? new Error("coderuntime: session is closed"))
    for (const r of this.runs.values()) r.ac.abort()
    this.stopTimers()
    return e ?? new Error("coderuntime: session is closed")
  }

  kill(): void {
    this.chan.kill()
  }

  private stopTimers(): void {
    if (this.hb) clearInterval(this.hb)
    this.hb = undefined
    for (const w of this.watchers) clearInterval(w)
    this.watchers.clear()
  }

  startHeartbeat(): void {
    this.hb = setInterval(() => {
      if (!this.entry) return
      this.entry = { ...this.entry, lastSeenAt: rfc3339(new Date()) }
      try {
        if (!writeEntryIfPresent(this.cfg.stateDir, this.entry)) this.stopTimers()
      } catch {
        this.stopTimers()
      }
    }, this.cfg.heartbeatMs)
    this.hb.unref()
  }

  /** Ends the child cleanly: stdin EOF (the driver exits on it), a short wait, then kill; the ledger entry is removed. Idempotent. */
  async close(): Promise<void> {
    if (this.closed) {
      await this.exited
      return
    }
    this.closed = true
    const waits = [...this.waits.values()]
    this.waits.clear()
    for (const w of waits) w.reject(this.lostErr())
    for (const r of this.runs.values()) r.ac.abort()
    this.stopTimers()
    this.chan.endInput()
    let t: ReturnType<typeof setTimeout>
    await Promise.race([this.exited, new Promise<void>((r) => (t = setTimeout(r, 2000)))])
    clearTimeout(t!)
    if (!this.chan.hasExited) {
      this.kill()
      await this.exited
    }
    removeEntry(this.cfg.stateDir, this.id)
    this.rt.sessions.delete(this)
  }

  // ------------------------------------------------------------------- runs

  private newRun(o: RunOptions): RunState {
    const id = String(++this.nextRun)
    const limitMs = o.timeoutMs && o.timeoutMs > 0 ? o.timeoutMs : this.cfg.defaultTimeoutMs
    const st: RunState = { id, ac: new AbortController(), limitMs, waiting: 0, detached: false, done: false, context: o.context }
    this.runs.set(id, st)
    return st
  }

  private finishRun(st: RunState): void {
    st.done = true
    st.ac.abort()
  }

  async run(src: string, o: RunOptions = {}): Promise<RunResult> {
    const st = this.newRun(o)
    const params: Wire = { session: this.id, run: st.id, src, timeout_ms: st.limitMs }
    if (o.input !== undefined && o.input !== null) params.input = o.input
    if (o.limits && Object.keys(o.limits).length) params.limits = o.limits
    if (o.detach) params.detach_ms = o.detachAfterMs ?? 0
    const w = this.send("run", params)
    w.promise.catch(() => {})
    if (w.id === 0) {
      this.finishRun(st)
      throw await w.promise.then(() => new Error("unreachable"), (e) => e)
    }
    this.watch(st)
    let cancelled = false
    let m: Wire
    try {
      const aborted = new Promise<"abort">((resolve) => {
        if (!o.signal) return
        if (o.signal.aborted) resolve("abort")
        else o.signal.addEventListener("abort", () => resolve("abort"), { once: true })
      })
      const first = await Promise.race([w.promise.then((x) => ({ m: x })), aborted.then(() => "abort" as const)])
      if (first === "abort") {
        // The turn was cancelled: stop this run (not the session), then collect its final reply.
        cancelled = true
        await this.request("cancel", { run: st.id }, 3000).catch(() => {})
        m = await this.await_(w, "run", 3000)
      } else {
        m = first.m
      }
    } catch (e) {
      this.finishRun(st)
      throw e
    }
    const res = parseRun(m)
    res.handle = st.id
    if (res.detached) {
      st.detached = true
      return res
    }
    this.finishRun(st)
    if (cancelled) throw new CancelledError(res)
    return res
  }

  /**
   * The host-side watchdog for one run. A synchronous infinite loop cannot be interrupted inside the engine and
   * silences the driver entirely, so the host enforces the limit too: limit plus a grace period (the engine's own
   * timer fires first on a healthy child), the clock paused while a waiting call is outstanding. On expiry it
   * probes the run with a poll: no reply means the child is wedged, so it is killed and the session marked lost;
   * a reply means the engine is alive and its own timer is authoritative.
   */
  private watch(st: RunState): void {
    const tick = 25
    const deadline = st.limitMs + this.cfg.watchdogGraceMs
    let elapsed = 0
    let last = Date.now()
    let probing = false
    const timer = setInterval(() => {
      const now = Date.now()
      if (st.done || this.lost || this.closed || this.chan.hasExited) {
        clearInterval(timer)
        this.watchers.delete(timer)
        return
      }
      if (st.waiting <= 0) elapsed += now - last
      last = now
      if (elapsed < deadline || probing) return
      probing = true
      this.request("poll", { handle: st.id }, 2000).then(
        (m) => {
          probing = false
          if (m.result) {
            if (m.result.done) this.stopWatch(timer)
          } else if (!m.ok) this.stopWatch(timer) // the engine no longer knows the run
          else elapsed = st.limitMs // alive and not finished: give the engine another grace
          if (m.result && !m.result.done) elapsed = st.limitMs
        },
        () => this.stopWatch(timer), // the session was lost (killed) or is closed
      )
    }, tick)
    timer.unref()
    this.watchers.add(timer)
  }

  private stopWatch(t: ReturnType<typeof setInterval>): void {
    clearInterval(t)
    this.watchers.delete(t)
  }

  async check(src: string): Promise<Diagnostic[]> {
    const res = await this.mustOK("check", { src })
    return diags(res.diagnostics)
  }

  async poll(handle: string, waitMs = 0): Promise<RunResult> {
    const p: Wire = { handle }
    if (waitMs > 0) p.wait_ms = waitMs
    const m = await this.request("poll", p, waitMs + this.cfg.replyTimeoutMs)
    if (!m.ok) throw new Error(`coderuntime: poll ${handle}: ${m.error}`)
    const v: Wire = m.result ?? {}
    const r = emptyResult()
    r.handle = handle
    r.status = v.status ?? ""
    r.done = v.done === true
    r.error = v.error ?? ""
    r.value = v.value
    r.events = strArr(v.events)
    if (r.done) {
      const st = this.runs.get(handle)
      if (st) this.finishRun(st)
    }
    return r
  }

  async cancel(handle: string): Promise<boolean> {
    const st = this.runs.get(handle)
    try {
      const res = await this.mustOK("cancel", { run: handle })
      return res.cancelled === true
    } finally {
      st?.ac.abort()
    }
  }

  async vars(): Promise<SessionVar[]> {
    const res = await this.mustOK("session.vars", { session: this.id })
    const arr: Wire[] = Array.isArray(res.vars) ? res.vars : []
    return arr.map((m) => ({ name: String(m.name ?? ""), info: m })).sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))
  }

  async reset(): Promise<void> {
    await this.mustOK("session.reset", { session: this.id })
  }

  async setOperations(ops: Operation[]): Promise<void> {
    this.setOps(ops)
    const p: Wire = { operations: this.opsWire() }
    if (this.o.limits) p.limits = this.o.limits
    await this.mustOK("create", p)
  }
}

function emptyResult(): RunResult {
  return { status: "", done: false, detached: false, handle: "", error: "", events: [], diagnostics: [], limit: "" }
}

function strArr(v: unknown): string[] {
  return Array.isArray(v) ? v.filter((x): x is string => typeof x === "string") : []
}

function diags(v: unknown): Diagnostic[] {
  if (!Array.isArray(v)) return []
  return v.map((d: Wire) => {
    const x: Diagnostic = { line: Number(d.line ?? 0), col: Number(d.col ?? 0), message: String(d.message ?? "") }
    if (d.hint) x.hint = String(d.hint)
    return x
  })
}

function parseRun(m: Wire): RunResult {
  const r = emptyResult()
  if (m.detached === true) {
    r.detached = true
    r.status = "running"
    return r
  }
  r.status = typeof m.status === "string" ? m.status : ""
  r.error = typeof m.error === "string" ? m.error : ""
  r.limit = typeof m.limit === "string" ? m.limit : ""
  r.events = strArr(m.events)
  if (Array.isArray(m.diagnostics)) {
    r.status = "check"
    r.diagnostics = diags(m.diagnostics)
  }
  if (m.ok === true) {
    r.status = "done"
    r.done = true
    r.value = m.result
    return r
  }
  if (!r.status) r.status = "error"
  r.done = true
  return r
}

/** A quiet sweep of children left by dead hosts (see `reapStale`). */
export { sweepQuiet }

/**
 * The process ledger (SPEC §8D.2): one JSON file per engine child a host started, written before the
 * child runs its first script and removed when it is closed, so a file that outlives its host marks a
 * child that may need reaping. File format is shared with every port.
 */
import { spawnSync } from "node:child_process"
import fs from "node:fs"
import path from "node:path"
import { procsDir } from "./state.js"

export interface Entry {
  pid: number
  startedAt: string
  procStart: string
  hostPid: number
  hostStartedAt: string
  runtime: string
  runtimeVersion: string
  sessionId: string
  lastSeenAt: string
}

/** A ledger entry plus what is true of it right now. */
export interface ProcInfo extends Entry {
  /** The entry file (not part of the JSON). */
  path: string
  /** True for children of this very host process. */
  current: boolean
  hostAlive: boolean
  childAlive: boolean
  /** True when the child's pid is live but its start time differs. */
  pidReused: boolean
}

export interface ReapResult extends ProcInfo {
  /** killed, would-kill, removed or would-remove (child gone, pid reused or start time unverifiable: nothing killed). */
  action: string
  reason: string
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]

/** RFC 3339 UTC at second resolution (the shared ledger format). */
export function rfc3339(d: Date): string {
  return d.toISOString().replace(/\.\d{3}Z$/, "Z")
}

/** The OS start time of pid normalised to RFC 3339 UTC, from `ps -o lstart=` (LC_ALL=C; second resolution; the
 * same call both records and verifies, so the two compare like for like). Throws when it cannot be read. */
export function procStartTime(pid: number): string {
  if (process.platform === "win32") throw new Error("process start time is not available on windows")
  const r = spawnSync("ps", ["-o", "lstart=", "-p", String(pid)], { env: { ...process.env, LC_ALL: "C", LANG: "C" }, encoding: "utf8" })
  if (r.error) throw r.error
  const s = (r.stdout ?? "").split(/\s+/).filter(Boolean).join(" ")
  if (r.status !== 0 || !s) throw new Error("no such process")
  const m = /^\w{3} (\w{3}) (\d+) (\d+):(\d+):(\d+) (\d{4})$/.exec(s)
  if (m) {
    const mon = MONTHS.indexOf(m[1])
    if (mon >= 0) return rfc3339(new Date(Number(m[6]), mon, Number(m[2]), Number(m[3]), Number(m[4]), Number(m[5])))
  }
  return s
}

let hostStart: string | undefined
/** This process's OS start time in the same format as procStart ("" when unreadable). */
export function hostStartedAt(): string {
  if (hostStart === undefined) {
    try {
      hostStart = procStartTime(process.pid)
    } catch {
      hostStart = ""
    }
  }
  return hostStart
}

export function pidAlive(pid: number): boolean {
  if (!(pid > 0)) return false
  try {
    process.kill(pid, 0)
    return true
  } catch (e) {
    return (e as NodeJS.ErrnoException).code === "EPERM"
  }
}

function terminate(pid: number): void {
  try {
    process.kill(pid, "SIGTERM")
  } catch {
    /* gone */
  }
}
function forceKill(pid: number): void {
  try {
    process.kill(pid, "SIGKILL")
  } catch {
    /* gone */
  }
}

export function sanitize(s: string): string {
  return s.replace(/[^a-zA-Z0-9_.-]/g, "_")
}

export function entryPath(dir: string | undefined, sessionId: string): string {
  return path.join(procsDir(dir), sanitize(sessionId) + ".json")
}

/** Atomic write: temp file in the same directory, then rename. */
export function atomicWrite(file: string, data: string | Uint8Array, mode = 0o644): void {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  const tmp = path.join(path.dirname(file), `.tmp-${process.pid}-${Math.random().toString(36).slice(2)}`)
  try {
    fs.writeFileSync(tmp, data, { mode })
    fs.chmodSync(tmp, mode)
    fs.renameSync(tmp, file)
  } catch (e) {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      /* ignore */
    }
    throw e
  }
}

export function writeEntry(dir: string | undefined, e: Entry): void {
  atomicWrite(entryPath(dir, e.sessionId), JSON.stringify(e, null, 2))
}

export function writeEntryIfPresent(dir: string | undefined, e: Entry): boolean {
  if (!fs.existsSync(entryPath(dir, e.sessionId))) return false
  writeEntry(dir, e)
  return true
}

export function removeEntry(dir: string | undefined, sessionId: string): void {
  try {
    fs.rmSync(entryPath(dir, sessionId), { force: true })
  } catch {
    /* ignore */
  }
}

function readEntry(file: string): Entry {
  const e = JSON.parse(fs.readFileSync(file, "utf8")) as Entry
  if (!e || typeof e.pid !== "number" || e.pid <= 0) throw new Error("entry has no pid")
  return e
}

function info(file: string, e: Entry): ProcInfo {
  const hs = hostStartedAt()
  const pi: ProcInfo = { ...e, path: file, current: false, hostAlive: false, childAlive: false, pidReused: false }
  pi.current = e.hostPid === process.pid && (!e.hostStartedAt || !hs || e.hostStartedAt === hs)
  pi.hostAlive = hostAlive(e)
  if (pidAlive(e.pid)) {
    pi.childAlive = true
    // The child counts as ours only when its live start time matches; an unreadable start time
    // cannot be verified, so it is never killed.
    let cur: string | undefined
    let readable = true
    try {
      cur = procStartTime(e.pid)
    } catch {
      readable = false
    }
    if (!readable || !e.procStart || cur !== e.procStart) {
      pi.childAlive = false
      pi.pidReused = readable
    }
  }
  return pi
}

function hostAlive(e: Entry): boolean {
  if (!pidAlive(e.hostPid)) return false
  if (!e.hostStartedAt) return true
  try {
    return procStartTime(e.hostPid) === e.hostStartedAt
  } catch {
    return true
  }
}

/** Reads the ledger under `dir` (default: the state directory), oldest first. Unreadable files are skipped. */
export function listProcs(dir?: string): ProcInfo[] {
  const d = procsDir(dir)
  let names: string[]
  try {
    names = fs.readdirSync(d)
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code === "ENOENT") return []
    throw e
  }
  const out: ProcInfo[] = []
  for (const n of names) {
    if (!n.endsWith(".json")) continue
    const p = path.join(d, n)
    try {
      out.push(info(p, readEntry(p)))
    } catch {
      /* skip */
    }
  }
  return out.sort((a, b) => (a.startedAt < b.startedAt ? -1 : a.startedAt > b.startedAt ? 1 : 0))
}

export interface ReapOptions {
  /** Also reap children whose host has not refreshed its entry for this many ms (0 = only dead hosts). */
  olderThanMs?: number
  /** Report what would happen and change nothing. */
  dryRun?: boolean
  /** SIGTERM-to-SIGKILL grace in ms (default 2000). */
  graceMs?: number
  /** State directory (default: the toolnexus state directory). */
  stateDir?: string
}

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms))

/**
 * Kills children whose host is dead, or whose entry has not been refreshed for longer than `olderThanMs`.
 * It never touches this host's own children. A child is killed only when the live process's start time equals
 * the recorded procStart; on mismatch (pid reuse) or when the process is gone the entry is just removed.
 * Kill is SIGTERM, then SIGKILL after the grace period.
 */
export async function reapStale(o: ReapOptions = {}): Promise<ReapResult[]> {
  const older = o.olderThanMs ?? 0
  const grace = o.graceMs ?? 2000
  const out: ReapResult[] = []
  for (const p of listProcs(o.stateDir)) {
    if (p.current) continue
    let stale = false
    let reason = ""
    if (!p.hostAlive) {
      stale = true
      reason = "host is dead"
    } else if (older > 0) {
      const t = Date.parse(p.lastSeenAt)
      if (Number.isNaN(t) || Date.now() - t > older) {
        stale = true
        reason = "not seen for over " + older + "ms"
      }
    }
    if (!stale) continue
    const r: ReapResult = { ...p, action: "", reason }
    let kill = false
    if (p.pidReused) r.reason = reason + "; pid now belongs to another process (start time differs), nothing killed"
    else if (!p.childAlive) r.reason = reason + "; child already gone or not verifiable"
    else kill = true
    if (kill && o.dryRun) r.action = "would-kill"
    else if (kill) {
      r.action = "killed"
      await killGracefully(p.pid, grace)
    } else if (o.dryRun) r.action = "would-remove"
    else r.action = "removed"
    if (!o.dryRun) {
      try {
        fs.rmSync(p.path, { force: true })
      } catch {
        /* ignore */
      }
    }
    out.push(r)
  }
  return out
}

/** SIGTERM, wait up to grace, then SIGKILL. */
export async function killGracefully(pid: number, graceMs: number): Promise<void> {
  terminate(pid)
  const deadline = Date.now() + graceMs
  while (Date.now() < deadline) {
    if (!pidAlive(pid)) return
    await sleep(25)
  }
  forceKill(pid)
}

/** The sweep run at client creation: dead hosts only, errors ignored. */
export async function sweepQuiet(dir?: string): Promise<void> {
  try {
    await reapStale({ stateDir: dir })
  } catch {
    /* quiet */
  }
}

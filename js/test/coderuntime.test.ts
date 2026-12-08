/** Code runtime host (SPEC §8D, protocol v1) + process ledger (§8D.2). Mirrors golang/coderuntime tests. Engines: node always, bun when installed. */
import { strict as assert } from "node:assert"
import { spawn, spawnSync, type ChildProcess } from "node:child_process"
import { createHash } from "node:crypto"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import test from "node:test"
import { fileURLToPath } from "node:url"
import {
  createCodeRuntime, driverSha256, ensureDriver, runtimeNames, RuntimeUnavailableError, SessionLostError, CancelledError, MIN_VERSIONS,
  listProcs, reapStale, stateDir, procsDir, procStartTime, hostStartedAt, rfc3339, DriverChannel, type Operation, type Config, type CodeRuntime,
} from "../dist/coderuntime/index.js"

const here = path.dirname(fileURLToPath(import.meta.url))
const canonical = path.join(here, "..", "..", "conformance", "code-runtime")
const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms))
const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), "tn-cr-"))
const have = (bin: string) => spawnSync(bin, ["--version"]).status === 0
const ENGINES = ["node", "bun"].filter(have)
const alive = (pid: number) => { try { process.kill(pid, 0); return true } catch { return false } }
const waitDead = async (pid: number, ms = 5000) => { for (let t = 0; t < ms && alive(pid); t += 25) await sleep(25) }

function stdOps(calls: any[] = []): Operation[] {
  return [
    { name: "echo", handler: (c, a) => { calls.push(c); return a } },
    { name: "read", handler: (c, a) => { calls.push(c); return "content:" + a.path } },
    { name: "slow", handler: (c, _a, sig) => new Promise((res, rej) => { calls.push(c); const t = setTimeout(() => res("late"), 1200); sig.addEventListener("abort", () => { clearTimeout(t); rej(new Error("aborted")) }) }) },
    { name: "ask", waiting: true, handler: async (c) => { calls.push(c); await sleep(700); return "answer" } },
    { name: "fail", handler: () => { throw new Error("boom") } },
  ]
}

function newRT(engine: string, mod: Partial<Config> = {}): { rt: CodeRuntime; dir: string } {
  const dir = mod.stateDir ?? tmp()
  return { rt: createCodeRuntime(engine, { stateDir: dir, ...mod }), dir }
}

test("embedded driver is byte-identical to conformance/code-runtime/driver.mjs", () => {
  const canon = fs.readFileSync(path.join(canonical, "driver.mjs"))
  const embedded = fs.readFileSync(fileURLToPath(new URL("../dist/coderuntime/driver.mjs", import.meta.url)))
  const src = fs.readFileSync(path.join(here, "..", "src", "coderuntime", "driver.mjs"))
  assert.equal(createHash("sha256").update(embedded).digest("hex"), createHash("sha256").update(canon).digest("hex"))
  assert.ok(canon.equals(src) && canon.equals(embedded))
  assert.equal(driverSha256(), createHash("sha256").update(canon).digest("hex"))
  const p = ensureDriver(tmp())
  assert.match(path.basename(p), new RegExp("^driver-" + driverSha256() + "\\.mjs$"))
  assert.ok(fs.readFileSync(p).equals(canon))
})

test("runtime unavailable: missing, too old, broken, unknown name; auto falls through", () => {
  assert.deepEqual(runtimeNames(), ["auto", "bun", "node"])
  assert.throws(() => createCodeRuntime("node", { command: "definitely-not-a-runtime-xyz", stateDir: tmp() }), (e: any) =>
    e instanceof RuntimeUnavailableError && e.reason === "missing" && e.runtime === "node")
  const fakeCfg = (out: string): Partial<Config> => ({ lookPath: (b) => "/fake/" + b, exec: () => out })
  assert.throws(() => createCodeRuntime("node", fakeCfg("v16.20.2")), (e: any) => e.reason === "too-old" && e.version === "16.20.2" && e.min === MIN_VERSIONS.node && /below the minimum 18\.0\.0/.test(e.message))
  assert.throws(() => createCodeRuntime("bun", fakeCfg("1.3.13")), (e: any) => e.reason === "too-old" && e.min === "1.3.14")
  assert.throws(() => createCodeRuntime("node", fakeCfg("garbage")), (e: any) => e.reason === "broken")
  assert.throws(() => createCodeRuntime("node", { lookPath: () => "/x", exec: () => { throw new Error("nope") } }), (e: any) => e.reason === "broken")
  assert.throws(() => createCodeRuntime("deno"), /unknown runtime "deno" \(registered: auto, bun, node\)/)
  const ok = createCodeRuntime("node", fakeCfg("v18.0.0"))
  assert.equal(ok.version(), "18.0.0")
  // auto: node too old, bun fine => bun
  const auto = createCodeRuntime("auto", { lookPath: (b) => "/fake/" + b, exec: (f) => (f.endsWith("node") ? "v16.0.0" : "1.4.3") })
  assert.equal(auto.name(), "bun")
  assert.throws(() => createCodeRuntime("auto", { lookPath: () => { throw new Error("none") } }), (e: any) => e instanceof RuntimeUnavailableError && /no usable engine/.test(e.message))
})

for (const engine of ENGINES) {
  test(`[${engine}] session lifecycle, ledger entry, scope persists, ops attributed, close removes the entry`, async () => {
    const calls: any[] = []
    const { rt, dir } = newRT(engine)
    const logs: string[] = []
    const s = await rt.open(stdOps(calls), { id: "life", onLog: (r, t) => logs.push(r + ":" + t) })
    const procs = listProcs(dir)
    assert.equal(procs.length, 1)
    const e = procs[0]
    assert.equal(e.sessionId, "life"); assert.equal(e.runtime, engine); assert.equal(e.hostPid, process.pid)
    assert.ok(e.current && e.hostAlive && e.childAlive && !e.pidReused)
    assert.match(e.startedAt, /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$/)
    assert.equal(e.procStart, procStartTime(e.pid))
    assert.ok(alive(e.pid))
    assert.ok(fs.existsSync(path.join(procsDir(dir), "life.json")))
    const r1 = await s.run("const a = 20\nprint('hi')\n[a, await ops.read({path:'x'})]")
    assert.equal(r1.status, "done"); assert.deepEqual(r1.value, [20, "content:x"]); assert.deepEqual(r1.events, ["hi"])
    assert.deepEqual(logs, ["1:hi"])
    const r2 = await s.run("a + 1")
    assert.equal(r2.value, 21)
    assert.equal(calls[0].session, "life"); assert.equal(calls[0].name, "read"); assert.equal(calls[0].run, "1")
    const bad = await s.run("await ops.fail({})")
    assert.equal(bad.status, "error"); assert.match(bad.error, /boom/)
    assert.deepEqual((await s.vars()).map((v) => v.name), ["a"])
    const pre = await s.run("ops.nope({})")
    assert.equal(pre.status, "check"); assert.equal(pre.done, true); assert.ok(pre.diagnostics.length > 0)
    assert.equal((await s.check("let x = (")).length > 0, true)
    await s.reset()
    assert.deepEqual(await s.vars(), [])
    const pid = e.pid
    await s.close(); await s.close()
    await waitDead(pid)
    assert.equal(alive(pid), false)
    assert.equal(listProcs(dir).length, 0, "entry removed on clean close")
    await rt.close()
  })

  test(`[${engine}] detach, poll, cancel by handle, turn signal cancels a run`, async () => {
    const { rt } = newRT(engine)
    const s = await rt.open(stdOps())
    const d = await s.run("await ops.slow({}); 'finished'", { detach: true })
    assert.ok(d.detached && !d.done && d.handle)
    const p = await s.poll(d.handle, 5000)
    assert.ok(p.done); assert.equal(p.value, "finished")
    const d2 = await s.run("await ops.slow({}); 'never'", { detach: true })
    assert.equal(await s.cancel(d2.handle), true)
    assert.equal(await s.cancel(d2.handle), false)
    const ac = new AbortController()
    setTimeout(() => ac.abort(), 150)
    const t0 = Date.now()
    await assert.rejects(s.run("await ops.slow({}); 'x'", { signal: ac.signal }), (e: any) => e instanceof CancelledError && e.result?.status === "cancelled")
    assert.ok(Date.now() - t0 < 1000)
    assert.equal((await s.run("1+1")).value, 2, "session survives a cancel")
    await rt.close()
  })

  test(`[${engine}] timeout keeps the session; a waiting call pauses the clock; the host watchdog kills a synchronous loop`, async () => {
    const { rt, dir } = newRT(engine, { watchdogGraceMs: 300 })
    const s = await rt.open(stdOps())
    await s.run("const keep = 7")
    const t = await s.run("await new Promise(()=>{})", { timeoutMs: 300 })
    assert.equal(t.status, "timeout")
    assert.equal((await s.run("keep")).value, 7)
    const w = await s.run("await ops.ask({}); 'ok'", { timeoutMs: 400 })
    assert.equal(w.status, "done", "700ms waiting call under a 400ms limit")
    const pid = listProcs(dir)[0].pid
    const t0 = Date.now()
    await assert.rejects(s.run("while(true){}", { timeoutMs: 300 }), (e: any) => e instanceof SessionLostError && e.timeout === true)
    assert.ok(Date.now() - t0 < 5000)
    await waitDead(pid)
    assert.equal(alive(pid), false, "the wedged child is killed")
    await assert.rejects(s.run("1"), SessionLostError)
    await rt.close()
  })

  test(`[${engine}] setOperations keeps scope; an engine that exits is a lost session`, async () => {
    const { rt, dir } = newRT(engine)
    const s = await rt.open([{ name: "one", handler: () => "1" }])
    await s.run("const kept = await ops.one({})")
    await s.setOperations([{ name: "two", handler: () => "2" }])
    assert.equal((await s.run("kept + (await ops.two({}))")).value, "12")
    assert.equal((await s.run("ops.one({})")).status, "check")
    process.kill(listProcs(dir)[0].pid, "SIGKILL")
    await sleep(300)
    await assert.rejects(s.run("1"), SessionLostError)
    assert.equal(listProcs(dir).length, 0)
    await rt.close()
  })
}

// ---------------------------------------------------------------- conformance replay through the host's own transport

function match(exp: any, act: any, p = "$"): string | null {
  if (exp && typeof exp === "object" && !Array.isArray(exp)) {
    if ("$any" in exp) return act === undefined ? p + ": expected a value" : null
    if ("$absent" in exp) return act === undefined ? null : p + ": expected absent, got " + JSON.stringify(act)
    if ("$re" in exp) return typeof act === "string" && new RegExp(exp.$re).test(act) ? null : p + ": " + JSON.stringify(act) + " !~ /" + exp.$re + "/"
    if ("$type" in exp) return typeof act === exp.$type ? null : p + ": type " + typeof act + " != " + exp.$type
    if (act === null || typeof act !== "object") return p + ": expected object, got " + JSON.stringify(act)
    for (const k of Object.keys(exp)) { const e = match(exp[k], act[k], p + "." + k); if (e) return e }
    return null
  }
  if (Array.isArray(exp)) {
    if (!Array.isArray(act) || act.length !== exp.length) return p + ": expected array of " + exp.length + ", got " + JSON.stringify(act)
    for (let i = 0; i < exp.length; i++) { const e = match(exp[i], act[i], p + "[" + i + "]"); if (e) return e }
    return null
  }
  return JSON.stringify(exp) === JSON.stringify(act) ? null : p + ": expected " + JSON.stringify(exp) + ", got " + JSON.stringify(act)
}

/** Replays one conformance case over a DriverChannel (the host's spawn, argv tag and framing). */
async function play(engineBin: string, driver: string, kase: any): Promise<string | null> {
  if (kase.kind === "orphan") return playOrphan(engineBin, driver)
  const waits = new Map<number, (m: any) => void>()
  const calls: any[] = []; const logs: string[] = []
  const stubs = kase.stubs || {}
  let id = 1
  const chan: DriverChannel = new DriverChannel(engineBin, driver, "conf-" + process.pid + "-" + Math.random().toString(36).slice(2), (m) => {
    if (m.call) {
      calls.push(m.call)
      const st = stubs[m.call.name] || { echo: true }
      const reply = () => {
        if (chan.hasExited) return
        let msg: any
        if (st.error !== undefined) msg = { id: m.call.id, ok: false, error: st.error }
        else if (st.echo) msg = { id: m.call.id, ok: true, result: m.call.args }
        else if (st.format !== undefined) msg = { id: m.call.id, ok: true, result: st.format.replace(/\{(\w+)\}/g, (_: string, k: string) => String((m.call.args || {})[k])) }
        else msg = { id: m.call.id, ok: true, result: st.result === undefined ? null : st.result }
        try { chan.write({ callResult: msg }) } catch { /* gone */ }
      }
      if (st.delay_ms) setTimeout(reply, st.delay_ms); else reply()
    } else if (m.log !== undefined) logs.push(m.log)
    else if (m.id !== undefined && waits.has(m.id)) { waits.get(m.id)!(m); waits.delete(m.id) }
  })
  const send = (method: string, params?: any, ms = 4000) => new Promise<any>((res) => {
    const i = id++; waits.set(i, res); chan.write({ id: i, method, params })
    setTimeout(() => { if (waits.has(i)) { waits.delete(i); res({ noReply: true }) } }, ms)
  })
  const bg = new Map<string, Promise<any>>()
  try {
    if (kase.setup !== false) {
      await send("create", { operations: kase.ops || [], limits: kase.limits })
      for (const s of kase.sessions || ["s1"]) await send("session.open", { session: s })
    }
    for (const [n, st] of kase.steps.entries()) {
      const at = "step " + (n + 1) + (st.label ? " (" + st.label + ")" : "") + ": "
      if (st.req) {
        const p = send(st.req.method, st.req.params, st.timeout_ms || 4000)
        if (st.async) { bg.set(st.async, p); continue }
        const r = await p
        if (st.expect_no_reply) { if (!r.noReply) return at + "expected no reply, got " + JSON.stringify(r); continue }
        if (r.noReply) return at + "no reply within " + (st.timeout_ms || 4000) + "ms"
        const e = match(st.expect, r); if (e) return at + e + "  reply=" + JSON.stringify(r).slice(0, 300)
      } else if (st.await) {
        const r = await bg.get(st.await); if (r.noReply) return at + "no reply"
        const e = match(st.expect, r); if (e) return at + e + "  reply=" + JSON.stringify(r).slice(0, 300)
      } else if (st.sleep_ms) await sleep(st.sleep_ms)
      else if (st.expect_calls_include) { for (const c of st.expect_calls_include) if (!calls.some((x) => !match(c, x))) return at + "no call matches " + JSON.stringify(c) }
      else if (st.expect_calls_exclude) { for (const c of st.expect_calls_exclude) if (calls.some((x) => !match(c, x))) return at + "unexpected call " + JSON.stringify(c) }
      else if (st.expect_calls) { const e = match(st.expect_calls, calls); if (e) return at + e }
      else if (st.expect_logs) { const e = match(st.expect_logs, logs); if (e) return at + e }
      else if (st.expect_logs_include) { for (const l of st.expect_logs_include) if (!logs.includes(l)) return at + "log " + JSON.stringify(l) + " missing" }
      else if (st.expect_logs_exclude) { for (const l of st.expect_logs_exclude) if (logs.includes(l)) return at + "unexpected log " + JSON.stringify(l) }
      else if (st.stdin_close) { chan.endInput(); await sleep(st.exit_within_ms || 1500); if (!chan.hasExited) return at + "driver still running after stdin closed" }
      else return at + "unknown step " + JSON.stringify(Object.keys(st))
    }
    return null
  } finally { chan.kill() }
}

async function playOrphan(engineBin: string, driver: string): Promise<string | null> {
  const o: ChildProcess = spawn(process.execPath, [path.join(canonical, "orphan.mjs"), engineBin, driver], { stdio: ["ignore", "pipe", "inherit"] })
  const pid = Number(await new Promise<string>((res) => o.stdout!.once("data", (d) => res(String(d).trim()))))
  await sleep(400); o.kill("SIGKILL"); await sleep(1500)
  if (alive(pid)) { try { process.kill(pid, "SIGKILL") } catch { /* gone */ } return "driver child " + pid + " survived its host being killed" }
  return null
}

const caseFiles = fs.readdirSync(path.join(canonical, "cases")).filter((f) => f.endsWith(".json")).sort()

for (const engine of ENGINES) {
  test(`[${engine}] conformance: every code-runtime case replays green through the host transport`, { timeout: 300_000 }, async () => {
    const bin = engine === "node" ? process.execPath : (spawnSync("which", ["bun"]).stdout.toString().trim() || "bun")
    const driver = ensureDriver(tmp())
    const failures: string[] = []
    let pass = 0
    for (const f of caseFiles) {
      const kase = JSON.parse(fs.readFileSync(path.join(canonical, "cases", f), "utf8"))
      let err: string | null
      try { err = await play(bin, driver, kase) } catch (e: any) { err = "runner error: " + (e?.stack || e) }
      if (err) failures.push(f + ": " + err); else pass++
    }
    console.log(`conformance ${engine}: ${pass}/${caseFiles.length}`)
    assert.equal(caseFiles.length, 42)
    assert.deepEqual(failures, [])
  })

  test(`[${engine}] conformance: shared run.mjs against the embedded driver`, { timeout: 300_000 }, () => {
    const r = spawnSync(process.execPath, [path.join(canonical, "run.mjs"), engine, "--driver", ensureDriver(tmp())], { encoding: "utf8" })
    assert.equal(r.status, 0, r.stdout + r.stderr)
    assert.match(r.stdout, /42 passed, 0 failed/)
  })
}

// ---------------------------------------------------------------- the process ledger

function writeFakeEntry(dir: string, e: Partial<any>): string {
  const full = { pid: 0, startedAt: rfc3339(new Date()), procStart: "", hostPid: 0, hostStartedAt: "", runtime: "node", runtimeVersion: "1.0.0", sessionId: "fake-" + Math.random().toString(36).slice(2), lastSeenAt: rfc3339(new Date()), ...e }
  fs.mkdirSync(procsDir(dir), { recursive: true })
  const p = path.join(procsDir(dir), full.sessionId + ".json")
  fs.writeFileSync(p, JSON.stringify(full))
  return p
}

/** A long-lived process we do not own as a child of the test thread: detached sleeper. */
function sleeper(ignoreTerm = false): ChildProcess {
  const code = ignoreTerm ? "process.on('SIGTERM',()=>{});setInterval(()=>{},1000)" : "setInterval(()=>{},1000)"
  return spawn(process.execPath, ["-e", code], { stdio: "ignore" })
}
async function deadHostPid(): Promise<number> {
  const p = spawn(process.execPath, ["-e", "0"], { stdio: "ignore" })
  await new Promise((r) => p.on("close", r))
  return p.pid!
}

test("reapStale kills an orphan whose host died, only when procStart matches; removes the entry", async () => {
  const dir = tmp()
  const c = sleeper()
  await sleep(200)
  const entry = writeFakeEntry(dir, { pid: c.pid, procStart: procStartTime(c.pid!), hostPid: await deadHostPid(), hostStartedAt: "2020-01-01T00:00:00Z" })
  const exited = new Promise((r) => c.on("exit", r))
  const dry = await reapStale({ stateDir: dir, dryRun: true })
  assert.equal(dry[0].action, "would-kill"); assert.ok(fs.existsSync(entry)); assert.ok(alive(c.pid!))
  const res = await reapStale({ stateDir: dir })
  assert.equal(res[0].action, "killed")
  await exited
  assert.equal(fs.existsSync(entry), false)
  assert.equal(alive(c.pid!), false)
})

test("reapStale escalates to SIGKILL when SIGTERM is ignored", async () => {
  const dir = tmp()
  const c = sleeper(true)
  await sleep(300)
  writeFakeEntry(dir, { pid: c.pid, procStart: procStartTime(c.pid!), hostPid: await deadHostPid() })
  const exited = new Promise((r) => c.on("exit", r))
  const res = await reapStale({ stateDir: dir, graceMs: 300 })
  assert.equal(res[0].action, "killed")
  await exited
  assert.equal(alive(c.pid!), false)
})

test("pid reuse: a live pid with a different start time is never killed; its entry is removed", async () => {
  const dir = tmp()
  const c = sleeper()
  await sleep(200)
  const entry = writeFakeEntry(dir, { pid: c.pid, procStart: "2001-01-01T00:00:00Z", hostPid: await deadHostPid() })
  const pi = listProcs(dir)[0]
  assert.ok(pi.pidReused && !pi.childAlive)
  const res = await reapStale({ stateDir: dir })
  assert.equal(res[0].action, "removed"); assert.match(res[0].reason, /pid now belongs to another process/)
  assert.equal(fs.existsSync(entry), false)
  assert.ok(alive(c.pid!), "the innocent process survives")
  // an unverifiable (empty) procStart is never killed either
  const e2 = writeFakeEntry(dir, { pid: c.pid, procStart: "", hostPid: await deadHostPid() })
  const r2 = await reapStale({ stateDir: dir })
  assert.equal(r2[0].action, "removed"); assert.equal(fs.existsSync(e2), false); assert.ok(alive(c.pid!))
  c.kill("SIGKILL")
})

test("reapStale never touches the current host or a live fresh host; olderThan reaps a stale live host's child; host pid reuse counts as dead", async () => {
  const dir = tmp()
  const c = sleeper()
  await sleep(200)
  const ps = procStartTime(c.pid!)
  writeFakeEntry(dir, { pid: c.pid, procStart: ps, hostPid: process.pid, hostStartedAt: hostStartedAt() })
  assert.deepEqual(await reapStale({ stateDir: dir, olderThanMs: 1 }), [], "current host is never reaped")
  const other = sleeper() // a live "host"
  await sleep(200)
  const fresh = writeFakeEntry(dir, { pid: c.pid, procStart: ps, hostPid: other.pid, hostStartedAt: procStartTime(other.pid!), sessionId: "fresh" })
  assert.deepEqual(await reapStale({ stateDir: dir }), [], "live fresh host is left alone")
  assert.ok(fs.existsSync(fresh))
  const stale = writeFakeEntry(dir, { pid: c.pid, procStart: ps, hostPid: other.pid, hostStartedAt: procStartTime(other.pid!), sessionId: "stale", lastSeenAt: "2020-01-01T00:00:00Z" })
  const dry = await reapStale({ stateDir: dir, olderThanMs: 60_000, dryRun: true })
  assert.deepEqual(dry.map((r) => r.sessionId).sort(), ["stale"])
  assert.ok(fs.existsSync(stale))
  // the host pid is alive but is a different process now (start time differs): dead
  writeFakeEntry(dir, { pid: c.pid, procStart: ps, hostPid: other.pid, hostStartedAt: "2001-01-01T00:00:00Z", sessionId: "hostreuse" })
  const dry2 = await reapStale({ stateDir: dir, dryRun: true })
  assert.deepEqual(dry2.map((r) => r.sessionId), ["hostreuse"])
  other.kill("SIGKILL"); c.kill("SIGKILL")
})

test("a killed host's engine child exits on its own (stdin EOF) and a later sweep clears the stale entry", async () => {
  const dir = tmp()
  const host = path.join(tmp(), "host.mjs")
  fs.writeFileSync(host, `import { createCodeRuntime } from "${new URL("../dist/coderuntime/index.js", import.meta.url).href}"
const rt = createCodeRuntime("node", { stateDir: process.argv[2] })
const s = await rt.open([])
console.log(JSON.stringify({ pid: (await import("node:fs")).readdirSync(process.argv[2] + "/procs").length }))
setInterval(() => {}, 1000)`)
  const h = spawn(process.execPath, [host, dir], { stdio: ["ignore", "pipe", "inherit"] })
  await new Promise((r) => h.stdout!.once("data", r))
  const [e] = listProcs(dir)
  assert.ok(e && alive(e.pid))
  h.kill("SIGKILL")
  await waitDead(e.pid, 8000)
  assert.equal(alive(e.pid), false, "child outlived its killed host")
  const [after] = listProcs(dir)
  assert.ok(after && !after.hostAlive)
  const res = await reapStale({ stateDir: dir })
  assert.equal(res[0].action, "removed")
  assert.equal(listProcs(dir).length, 0)
})

test("stateDir resolution", () => {
  const keep = { ...process.env }
  try {
    process.env.TOOLNEXUS_STATE_DIR = "/x/state"
    assert.equal(stateDir(), "/x/state")
    assert.equal(procsDir(), path.join("/x/state", "procs"))
    delete process.env.TOOLNEXUS_STATE_DIR
    if (process.platform !== "win32") {
      process.env.XDG_STATE_HOME = "/xdg"
      assert.equal(stateDir(), path.join("/xdg", "toolnexus"))
      delete process.env.XDG_STATE_HOME
      assert.ok(stateDir().endsWith(path.join("toolnexus")))
    }
  } finally {
    for (const k of Object.keys(process.env)) if (!(k in keep)) delete process.env[k]
    Object.assign(process.env, keep)
  }
})

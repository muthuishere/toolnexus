// Conformance runner for the code-runtime protocol v1.
// usage: node conformance/code-runtime/run.mjs <node|bun> [--case substring] [--driver path]
// Each cases/*.json starts a fresh driver child, plays the steps and prints PASS or FAIL.
import { spawn } from "node:child_process";
import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const here = dirname(fileURLToPath(import.meta.url));
const args = process.argv.slice(2);
const engine = args[0];
if (engine !== "node" && engine !== "bun") { console.error("usage: run.mjs <node|bun> [--case substr] [--driver path]"); process.exit(2); }
const opt = (n) => { const i = args.indexOf(n); return i >= 0 ? args[i + 1] : undefined; };
const only = opt("--case");
const driverPath = opt("--driver") || process.env.TN_DRIVER || join(here, "driver.mjs");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// match(expected, actual): subset match. Objects match when every expected key matches; arrays
// match element-wise with equal length. {"$any":true}, {"$absent":true}, {"$re":"..."},
// {"$type":"string"} are the only operators.
function match(exp, act, path = "$") {
  if (exp && typeof exp === "object" && !Array.isArray(exp)) {
    if ("$any" in exp) return act === undefined ? path + ": expected a value" : null;
    if ("$absent" in exp) return act === undefined ? null : path + ": expected absent, got " + JSON.stringify(act);
    if ("$re" in exp) return typeof act === "string" && new RegExp(exp.$re).test(act) ? null : path + ": " + JSON.stringify(act) + " !~ /" + exp.$re + "/";
    if ("$type" in exp) return typeof act === exp.$type ? null : path + ": type " + typeof act + " != " + exp.$type;
    if (act === null || typeof act !== "object") return path + ": expected object, got " + JSON.stringify(act);
    for (const k of Object.keys(exp)) { const e = match(exp[k], act[k], path + "." + k); if (e) return e; }
    return null;
  }
  if (Array.isArray(exp)) {
    if (!Array.isArray(act) || act.length !== exp.length) return path + ": expected array of " + exp.length + ", got " + JSON.stringify(act);
    for (let i = 0; i < exp.length; i++) { const e = match(exp[i], act[i], path + "[" + i + "]"); if (e) return e; }
    return null;
  }
  return JSON.stringify(exp) === JSON.stringify(act) ? null : path + ": expected " + JSON.stringify(exp) + ", got " + JSON.stringify(act);
}

function start(kase) {
  const p = spawn(engine, [driverPath], { stdio: ["pipe", "pipe", "inherit"] });
  const h = { p, id: 1, waits: new Map(), calls: [], logs: [], buf: "", exited: false, stubs: kase.stubs || {} };
  p.on("exit", () => { h.exited = true; });
  p.stdout.setEncoding("utf8");
  p.stdout.on("data", (d) => {
    h.buf += d; let i;
    while ((i = h.buf.indexOf("\n")) >= 0) {
      const line = h.buf.slice(0, i); h.buf = h.buf.slice(i + 1); if (!line) continue;
      const m = JSON.parse(line);
      if (m.call) {
        h.calls.push(m.call);
        const st = h.stubs[m.call.name] || { echo: true };
        const reply = () => {
          if (h.exited) return;
          let msg;
          if (st.error !== undefined) msg = { id: m.call.id, ok: false, error: st.error };
          else if (st.echo) msg = { id: m.call.id, ok: true, result: m.call.args };
          else if (st.format !== undefined) msg = { id: m.call.id, ok: true, result: st.format.replace(/\{(\w+)\}/g, (_, k) => String((m.call.args || {})[k])) };
          else msg = { id: m.call.id, ok: true, result: st.result === undefined ? null : st.result };
          p.stdin.write(JSON.stringify({ callResult: msg }) + "\n");
        };
        if (st.delay_ms) setTimeout(reply, st.delay_ms); else reply();
      } else if (m.log !== undefined) h.logs.push(m.log);
      else if (m.id !== undefined && h.waits.has(m.id)) { h.waits.get(m.id)(m); h.waits.delete(m.id); }
    }
  });
  h.send = (method, params, ms = 4000) => new Promise((res) => {
    const id = h.id++; h.waits.set(id, res); p.stdin.write(JSON.stringify({ id, method, params }) + "\n");
    setTimeout(() => { if (h.waits.has(id)) { h.waits.delete(id); res({ noReply: true }); } }, ms);
  });
  return h;
}

async function playOrphan() {
  const o = spawn(process.execPath, [join(here, "orphan.mjs"), engine, driverPath], { stdio: ["ignore", "pipe", "inherit"] });
  const pid = Number(await new Promise((res) => o.stdout.once("data", (d) => res(String(d).trim()))));
  await sleep(400); o.kill("SIGKILL"); await sleep(1500);
  let alive = true; try { process.kill(pid, 0); } catch { alive = false; }
  if (alive) { try { process.kill(pid, "SIGKILL"); } catch { /* gone */ } return "driver child " + pid + " survived its host being killed"; }
  return null;
}

async function play(kase) {
  if (kase.kind === "orphan") return playOrphan();
  const h = start(kase); const bg = new Map();
  try {
    if (kase.setup !== false) {
      await h.send("create", { operations: kase.ops || [], limits: kase.limits });
      for (const s of kase.sessions || ["s1"]) await h.send("session.open", { session: s });
    }
    for (const [n, st] of kase.steps.entries()) {
      const at = "step " + (n + 1) + (st.label ? " (" + st.label + ")" : "") + ": ";
      if (st.req) {
        const p = h.send(st.req.method, st.req.params, st.timeout_ms || 4000);
        if (st.async) { bg.set(st.async, p); continue; }
        const r = await p;
        if (st.expect_no_reply) { if (!r.noReply) return at + "expected no reply, got " + JSON.stringify(r); continue; }
        if (r.noReply) return at + "no reply within " + (st.timeout_ms || 4000) + "ms";
        const e = match(st.expect, r); if (e) return at + e + "  reply=" + JSON.stringify(r).slice(0, 300);
      } else if (st.await) {
        const r = await bg.get(st.await); if (r.noReply) return at + "no reply";
        const e = match(st.expect, r); if (e) return at + e + "  reply=" + JSON.stringify(r).slice(0, 300);
      } else if (st.sleep_ms) await sleep(st.sleep_ms);
      else if (st.expect_calls_include) { for (const c of st.expect_calls_include) if (!h.calls.some((x) => !match(c, x))) return at + "no call matches " + JSON.stringify(c) + "; calls=" + JSON.stringify(h.calls); }
      else if (st.expect_calls_exclude) { for (const c of st.expect_calls_exclude) if (h.calls.some((x) => !match(c, x))) return at + "unexpected call " + JSON.stringify(c); }
      else if (st.expect_calls) { const e = match(st.expect_calls, h.calls); if (e) return at + e; }
      else if (st.expect_logs) { const e = match(st.expect_logs, h.logs); if (e) return at + e; }
      else if (st.expect_logs_include) { for (const l of st.expect_logs_include) if (!h.logs.includes(l)) return at + "log " + JSON.stringify(l) + " missing; logs=" + JSON.stringify(h.logs); }
      else if (st.expect_logs_exclude) { for (const l of st.expect_logs_exclude) if (h.logs.includes(l)) return at + "unexpected log " + JSON.stringify(l); }
      else if (st.stdin_close) { h.p.stdin.end(); await sleep(st.exit_within_ms || 1500); if (!h.exited) return at + "driver still running after stdin closed"; }
      else return at + "unknown step " + JSON.stringify(Object.keys(st));
    }
    return null;
  } finally { try { h.p.kill("SIGKILL"); } catch { /* gone */ } }
}

const files = readdirSync(join(here, "cases")).filter((f) => f.endsWith(".json")).sort();
let pass = 0; let failN = 0; const ver = await new Promise((res) => { const p = spawn(engine, ["--version"]); let s = ""; p.stdout.on("data", (d) => (s += d)); p.on("close", () => res(s.trim())); });
console.log("engine " + engine + " " + ver + "  driver " + driverPath);
for (const f of files) {
  const kase = JSON.parse(readFileSync(join(here, "cases", f), "utf8"));
  if (only && !f.includes(only) && !kase.name.includes(only)) continue;
  let err; try { err = await play(kase); } catch (e) { err = "runner error: " + (e && e.stack || e); }
  if (err) { failN++; console.log("FAIL " + f.replace(/\.json$/, "") + " - " + kase.name + "\n     " + err); } else { pass++; console.log("PASS " + f.replace(/\.json$/, "") + " - " + kase.name); }
}
console.log(pass + " passed, " + failN + " failed");
process.exit(failN ? 1 : 0);

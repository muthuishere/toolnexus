// Shared Code Runtime driver (protocol v1 spike). Runs under node and bun. Dependency-free.
const PROTOCOL = 1;
const engine = typeof Bun !== "undefined" ? "bun" : "node";
const engineVersion = typeof Bun !== "undefined" ? Bun.version : process.versions.node;
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const out = (o) => process.stdout.write(JSON.stringify(o) + "\n");
let opNames = new Set();
let nextCall = 1;
const pending = new Map();
const sessions = new Map();
const runs = new Map();

function lev(a, b) { const d = Array.from({ length: a.length + 1 }, (_, i) => [i]); for (let j = 1; j <= b.length; j++) d[0][j] = j;
  for (let i = 1; i <= a.length; i++) for (let j = 1; j <= b.length; j++) d[i][j] = Math.min(d[i-1][j]+1, d[i][j-1]+1, d[i-1][j-1]+(a[i-1]===b[j-1]?0:1)); return d[a.length][b.length]; }
function suggest(n) { let best = null, bd = 3; for (const o of opNames) { const x = lev(n, o); if (x < bd) { bd = x; best = o; } } return best; }

const PARAMS = new Set(["S", "ops", "call", "print", "input"]);
const NOTEXPR = /^(return|throw|if|for|while|do|switch|try|catch|finally|class|break|continue|import|export|\}|\))\b|^[}\])]/;
function rewrite(src) {
  const lines = src.split("\n"); let depth = 0; const res = []; let lastTop = -1;
  for (let line of lines) {
    const startDepth = depth;
    if (depth === 0) {
      line = line.replace(/^(\s*)(?:const|let|var)\s+([{\[].*?[}\]])\s*=\s*(.*?);?\s*$/, "$1($2 = $3);");
      line = line.replace(/^(\s*)(?:const|let|var)\s+/, "$1");
      line = line.replace(/^(\s*)(async\s+)?function\s+(\w+)\s*\(/, "$1$3 = $2function $3(");
      if (/^\s*[\[(]/.test(line)) line = ";" + line;
    }
    for (const ch of line.replace(/(["'\x60])(?:\\.|(?!\1).)*\1/g, "")) { if ("{([".includes(ch)) depth++; else if ("})]".includes(ch)) depth--; }
    res.push(line);
    if (startDepth === 0 && line.trim() && !/^\s*\/\//.test(line)) lastTop = res.length - 1;
  }
  if (lastTop >= 0) {
    const t = res[lastTop].trim().replace(/^;/, "");
    if (!NOTEXPR.test(t) && !/^(\w+\s*=\s*(async\s+)?function)/.test(t) && !/^\(.*\s=\s/.test(t) && !/=\s*(async\s*)?\(?[\w, ]*\)?\s*=>/.test(t) && !/^(await\s+)?\w[\w.]*\s*=[^=]/.test(t)) res[lastTop] = "return (" + t.replace(/;$/, "") + ");";
  }
  return res.join("\n");
}
function wrap(code) { return "with(S){ return (async()=>{ " + rewrite(code) + "\n})() }"; }
function scopeProxy(store) {
  return new Proxy(store, {
    has: (_, k) => typeof k === "string" && !PARAMS.has(k),
    get(t, k) { if (k === Symbol.unscopables) return undefined; if (k in t) return t[k]; if (k in globalThis) return globalThis[k]; throw new ReferenceError(String(k) + " is not defined"); },
    set(t, k, v) { t[k] = v; return true; },
  });
}
function makeOps(runId, sessionId) {
  const call = (name, args) => {
    const run = runs.get(runId);
    if (!run || run.dead) return Promise.reject(Object.assign(new Error("run stopped"), { uncatchable: true }));
    const id = nextCall++;
    return new Promise((resolve, reject) => { pending.set(id, { resolve, reject, run: runId }); out({ call: { id, run: runId, session: sessionId, name, args: args ?? {} } }); });
  };
  const mk = (path) => new Proxy(function () {}, { get: (_, k) => mk(path.concat(String(k))), apply: (_, __, a) => call(path.join("."), a[0]) });
  return { call, ops: new Proxy({}, { get: (_, k) => mk([String(k)]) }) };
}
function check(src) {
  const diags = [];
  try { new AsyncFunction("S", "ops", "call", "print", "input", wrap(src)); } catch (e) { diags.push({ line: 1, col: 1, message: String(e.message) }); return diags; }
  const re = /ops\.([A-Za-z_][\w.]*)|ops\[\s*["']([^"']+)["']\s*\]|call\(\s*["']([^"']+)["']/g; let m;
  while ((m = re.exec(src))) { const n = m[1] || m[2] || m[3]; if (!opNames.has(n)) { const pre = src.slice(0, m.index); const line = pre.split("\n").length; diags.push({ line, col: m.index - pre.lastIndexOf("\n"), message: "unknown operation " + n, hint: suggest(n) }); } }
  return diags;
}
function finish(runId, msg) { const r = runs.get(runId); if (!r || r.done) return; r.done = true; r.dead = true; clearTimeout(r.timer);
  for (const [cid, p] of pending) if (p.run === runId) { pending.delete(cid); p.reject(Object.assign(new Error("run stopped"), { uncatchable: true })); }
  out(msg); }
async function handle(m) {
  const { id, method, params = {} } = m;
  try {
    if (method === "version") return out({ id, ok: true, result: { protocol: PROTOCOL, engine, engineVersion } });
    if (method === "create") { opNames = new Set((params.operations || []).map((o) => o.name)); return out({ id, ok: true, result: { operations: opNames.size } }); }
    if (method === "session.open") { sessions.set(params.session, { scope: scopeProxy({}) }); return out({ id, ok: true, result: {} }); }
    if (method === "session.close") { sessions.delete(params.session); return out({ id, ok: true, result: {} }); }
    if (method === "check") return out({ id, ok: true, result: { diagnostics: check(params.src) } });
    if (method === "cancel") { const r = runs.get(params.run); if (r) finish(params.run, { id: r.id, ok: false, error: "cancelled", cancelled: true }); return out({ id, ok: true, result: { cancelled: !!r } }); }
    if (method === "run") {
      const diags = check(params.src);
      if (diags.length) return out({ id, ok: false, error: "check failed", diagnostics: diags });
      const sess = sessions.get(params.session); if (!sess) return out({ id, ok: false, error: "no such session" });
      const runId = params.run; const run = { id, session: params.session, dead: false, done: false }; runs.set(runId, run);
      if (params.timeout_ms > 0) run.timer = setTimeout(() => finish(runId, { id, ok: false, error: "timeout" }), params.timeout_ms);
      const { call, ops } = makeOps(runId, params.session);
      const events = [];
      const print = (...a) => { const t = a.map(String).join(" "); events.push(t); out({ log: t, run: runId }); };
      try {
        const fn = new AsyncFunction("S", "ops", "call", "print", "input", wrap(params.src));
        const value = await fn(sess.scope, ops, call, print, params.input);
        finish(runId, { id, ok: true, result: value === undefined ? null : value, events });
      } catch (e) { finish(runId, { id, ok: false, error: String(e && e.message || e), events }); }
      return;
    }
    out({ id, ok: false, error: "unknown method " + method });
  } catch (e) { out({ id, ok: false, error: String(e.message || e) }); }
}
let buf = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", (d) => { buf += d; let i; while ((i = buf.indexOf("\n")) >= 0) { const line = buf.slice(0, i); buf = buf.slice(i + 1); if (!line.trim()) continue;
  let m; try { m = JSON.parse(line); } catch { continue; }
  if (m.callResult) { const p = pending.get(m.callResult.id); if (p) { pending.delete(m.callResult.id); m.callResult.ok ? p.resolve(m.callResult.result) : p.reject(new Error(m.callResult.error)); } } else handle(m); } });
process.stdin.on("end", () => process.exit(0));
process.stdin.on("close", () => process.exit(0));

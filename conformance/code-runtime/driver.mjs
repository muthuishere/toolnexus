// toolnexus code-runtime driver, runtime protocol v1 (SPEC.md section 8D).
// One dependency-free file that runs unchanged under node (>=18) and bun. It speaks JSON lines
// on stdin/stdout, keeps persistent per-session scope, and turns host operations into ops.name().
// The embedded source is hashed by every port; do not edit one copy.
import { AsyncLocalStorage } from "node:async_hooks";

const PROTOCOL = 1;
const DRIVER_VERSION = "1.0.0";
const engine = typeof Bun !== "undefined" ? "bun" : "node";
const engineVersion = typeof Bun !== "undefined" ? Bun.version : process.versions.node;
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const SCOPE = "__tn_scope";
const out = (o) => process.stdout.write(JSON.stringify(o) + "\n");

// ---------------------------------------------------------------- lexer
// A small ECMAScript scanner: strings, template literals (nested), comments, regex literals,
// numbers, identifiers, punctuators, bracket matching. It does not build a syntax tree; it gives
// the statement splitter enough to find top-level statements.
const KW_BEFORE_REGEX = new Set(["return", "typeof", "instanceof", "in", "of", "new", "delete", "void", "throw", "case", "do", "else", "yield", "await"]);
const PUNCT = [">>>=", "...", "===", "!==", "**=", "<<=", ">>=", ">>>", "&&=", "||=", "??=", "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "?.", "++", "--", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>", "**"];
const OPEN = { "(": ")", "[": "]", "{": "}" };
const CLOSE = { ")": "(", "]": "[", "}": "{" };
const NUM_RE = /(?:0[xX][\da-fA-F_]+|0[oO][0-7_]+|0[bB][01_]+|(?:\d[\d_]*\.?[\d_]*|\.\d[\d_]*)(?:[eE][+-]?\d+)?)n?/y;
const ID_RE = /[#\p{ID_Start}$_][\p{ID_Continue}$‌‍]*/uy;
const isNL = (c) => c === "\n" || c === "\r" || c === "\u2028" || c === "\u2029";
const fail = (message, at) => { throw Object.assign(new Error(message), { at }); };

function regexAllowed(prev, prev2) {
  if (!prev) return true;
  if (prev.t === "p") return !(prev.x === ")" || prev.x === "]" || prev.x === "++" || prev.x === "--");
  if (prev.t === "id") return KW_BEFORE_REGEX.has(prev.x) && !(prev2 && prev2.t === "p" && (prev2.x === "." || prev2.x === "?."));
  return false;
}
function skipString(src, i) {
  const q = src[i]; const start = i; i++;
  while (i < src.length) {
    const c = src[i];
    if (c === "\\") { i += 2; continue; }
    if (c === q) return i + 1;
    if (c === "\n" || c === "\r") break;
    i++;
  }
  return fail("unterminated string literal", start);
}
function skipTemplate(src, i) {
  const start = i; i++;
  while (i < src.length) {
    const c = src[i];
    if (c === "\\") { i += 2; continue; }
    if (c === "`") return i + 1;
    if (c === "$" && src[i + 1] === "{") {
      const sub = lex(src, i + 2, true);
      if (sub.end < 0) fail("unterminated template literal", start);
      i = sub.end + 1; continue;
    }
    i++;
  }
  return fail("unterminated template literal", start);
}
function skipRegex(src, i) {
  const start = i; i++; let cls = false;
  while (i < src.length) {
    const c = src[i];
    if (isNL(c)) break;
    if (c === "\\") { i += 2; continue; }
    if (c === "[") cls = true; else if (c === "]") cls = false;
    else if (c === "/" && !cls) { i++; while (i < src.length && /[\w$]/.test(src[i])) i++; return i; }
    i++;
  }
  return fail("unterminated regular expression", start);
}
// lex(src, pos, stopAtBrace): tokens {t: id|num|str|tpl|re|p, x, s, e, nl, d, open}.
// d is the bracket depth after the token. With stopAtBrace the scan ends at the unmatched "}"
// (used for template substitutions) and end is its index, or -1 when the source ran out.
function lex(src, pos, stopAtBrace) {
  const toks = []; const stack = []; const n = src.length;
  let i = pos; let nl = false; let prev = null; let prev2 = null;
  if (!stopAtBrace && src.startsWith("#!")) while (i < n && !isNL(src[i])) i++;
  while (i < n) {
    const c = src[i];
    if (isNL(c)) { nl = true; i++; continue; }
    if (c === " " || c === "\t" || (c > " " && c < "\u0080" ? false : /\s/.test(c)) || c === "\v" || c === "\f") { i++; continue; }
    if (c === "/" && src[i + 1] === "/") { while (i < n && !isNL(src[i])) i++; continue; }
    if (c === "/" && src[i + 1] === "*") {
      const e = src.indexOf("*/", i + 2); if (e < 0) fail("unterminated comment", i);
      if (/[\n\r\u2028\u2029]/.test(src.slice(i, e))) nl = true;
      i = e + 2; continue;
    }
    let t; let e; const s = i;
    if (c === '"' || c === "'") { e = skipString(src, i); t = "str"; }
    else if (c === "`") { e = skipTemplate(src, i); t = "tpl"; }
    else if (c === "/" && regexAllowed(prev, prev2)) { e = skipRegex(src, i); t = "re"; }
    else if ((c >= "0" && c <= "9") || (c === "." && src[i + 1] >= "0" && src[i + 1] <= "9")) { NUM_RE.lastIndex = i; const m = NUM_RE.exec(src); e = i + m[0].length; t = "num"; }
    else if ((ID_RE.lastIndex = i, ID_RE.test(src)) ) { e = ID_RE.lastIndex; t = "id"; }
    else {
      t = "p"; e = i + 1;
      for (const p of PUNCT) if (src.startsWith(p, i)) { if (p === "?." && src[i + 2] >= "0" && src[i + 2] <= "9") continue; e = i + p.length; break; }
    }
    const x = src.slice(s, e); let d; let open;
    if (t === "p" && OPEN[x]) { stack.push(toks.length); d = stack.length; }
    else if (t === "p" && CLOSE[x]) {
      if (!stack.length) { if (stopAtBrace && x === "}") return { toks, end: s }; fail("unexpected " + x, s); }
      const oi = stack.pop(); if (toks[oi].x !== CLOSE[x]) fail("unexpected " + x + " (expected " + OPEN[toks[oi].x] + " to close " + toks[oi].x + ")", s);
      d = stack.length; open = oi;
    } else d = stack.length;
    const tok = { t, x, s, e, nl, d }; if (open !== undefined) tok.open = open;
    toks.push(tok); nl = false; prev2 = prev; prev = tok; i = e;
  }
  if (stack.length) fail("unclosed " + toks[stack[stack.length - 1]].x, toks[stack[stack.length - 1]].s);
  return { toks, end: stopAtBrace ? -1 : n };
}

// ---------------------------------------------------------------- statements
const CONT_BEFORE = new Set([".", "?.", ",", "?", ":", "=", "=>", "==", "!=", "===", "!==", "<", ">", "<=", ">=", "&&", "||", "??", "*", "/", "%", "**", "&", "|", "^", "<<", ">>", ">>>", "+", "-", "+=", "-=", "*=", "/=", "%=", "**=", "&&=", "||=", "??=", "<<=", ">>=", ">>>=", "&=", "|=", "^="]);
const NOT_CONT_AFTER = new Set([")", "]", "}", "++", "--", ";"]);
const CONT_AFTER_ID = new Set(["else", "do", "try", "finally", "new", "typeof", "void", "delete", "instanceof", "in"]);
const HEAD_KW = new Set(["if", "for", "while", "with", "switch", "catch"]);
const CTL = new Set(["if", "for", "while", "do", "switch", "try", "with", "return", "throw", "break", "continue", "import", "export", "debugger", "else", "catch", "finally"]);
const BLOCKISH = new Set(["function", "class", "if", "for", "while", "try", "switch", "with"]);

function continuesBefore(nx, first) {
  if (nx.t === "p") return CONT_BEFORE.has(nx.x);
  if (nx.t === "id") return nx.x === "else" || nx.x === "catch" || nx.x === "finally" || nx.x === "instanceof" || nx.x === "in" || (nx.x === "while" && first.x === "do");
  return false;
}
function continuesAfter(t, headKw, first) {
  if (t.t === "p") return !NOT_CONT_AFTER.has(t.x);
  if (t.t === "id" && CONT_AFTER_ID.has(t.x)) return true;
  return !!(headKw && HEAD_KW.has(headKw) && !(first.x === "do" && headKw === "while"));
}
function split(toks) {
  const stmts = []; let i = 0;
  while (i < toks.length) {
    const first = toks[i]; let headClose = -1; let headKw = null; let j = i;
    for (; ; j++) {
      const t = toks[j];
      if (t.t === "p" && t.x === ";" && t.d === 0) break;
      if (t.t === "p" && t.x === ")" && t.d === 0) {
        const pv = toks[t.open - 1]; headClose = j;
        headKw = pv && pv.t === "id" ? (pv.x === "await" && toks[t.open - 2] ? toks[t.open - 2].x : pv.x) : null;
      }
      const nx = toks[j + 1];
      if (!nx) break;
      if (t.d > 0) continue;
      if (!nx.nl) {
        const blockish = first.t === "id" ? (BLOCKISH.has(first.x) || (first.x === "async" && toks[i + 1] && toks[i + 1].x === "function")) : first.x === "{";
        if (t.t === "p" && t.x === "}" && blockish && !continuesBefore(nx, first)) break;
        continue;
      }
      if (continuesAfter(t, j === headClose ? headKw : null, first)) continue;
      if (continuesBefore(nx, first)) continue;
      break;
    }
    stmts.push({ first: i, last: j }); i = j + 1;
  }
  return stmts;
}
function kindOf(toks, st) {
  const f = toks[st.first]; const nx = toks[st.first + 1];
  if (f.t === "id") {
    if (f.x === "const" || f.x === "let" || f.x === "var") return "decl";
    if (f.x === "function" || (f.x === "async" && nx && nx.x === "function" && !nx.nl)) return "func";
    if (f.x === "class") return "class";
    if (CTL.has(f.x)) return "ctl";
    if (nx && nx.t === "p" && nx.x === ":" && !CTL.has(f.x)) return "ctl";
    return "expr";
  }
  if (f.t === "p") { if (f.x === ";") return "empty"; if (f.x === "{") return "block"; }
  return "expr";
}
function applyEdits(src, from, to, edits) {
  let res = ""; let at = from;
  for (const ed of edits.slice().sort((a, b) => a.at - b.at)) { res += src.slice(at, ed.at) + ed.ins; at = ed.at + ed.del; }
  return res + src.slice(at, to);
}
// transform(src): rewrites top-level declarations into session-scope assignments, guards ASI and
// returns the last expression statement. Edits stay on their own line, so line numbers are kept.
function transform(src) {
  const { toks } = lex(src, 0, false);
  const stmts = split(toks); const hoist = [];
  stmts.forEach((st, si) => {
    const kind = kindOf(toks, st); const f = toks[st.first]; const edits = []; st.kind = kind;
    if (kind === "decl") {
      let end = st.last; if (toks[end].t === "p" && toks[end].x === ";") end--;
      if (end > st.first) {
        const decls = []; let a = st.first + 1;
        for (let k = a; k <= end; k++) if (toks[k].t === "p" && toks[k].x === "," && toks[k].d === 0) { decls.push([a, k - 1]); a = k + 1; }
        decls.push([a, end]);
        for (const [x, y] of decls) {
          if (y < x) continue; let eq = false;
          for (let k = x; k <= y; k++) if (toks[k].t === "p" && toks[k].x === "=" && toks[k].d === 0) { eq = true; break; }
          if (!eq) edits.push({ at: toks[y].e, del: 0, ins: " = undefined" });
        }
        edits.push({ at: toks[end].e, del: 0, ins: ")" });
        edits.push({ at: f.s, del: f.e - f.s, ins: ";(" });
      }
    } else if (kind === "func") {
      let k = st.first; if (toks[k].x === "async") k++; k++; if (toks[k] && toks[k].x === "*") k++;
      if (toks[k] && toks[k].t === "id") hoist.push(toks[k].x);
    } else if (kind === "class") {
      const nm = toks[st.first + 1];
      if (nm && nm.t === "id" && nm.x !== "extends") {
        edits.push({ at: f.s, del: 0, ins: nm.x + " = " });
        if (!(toks[st.last].t === "p" && toks[st.last].x === ";")) edits.push({ at: toks[st.last].e, del: 0, ins: ";" });
      }
    } else if (kind === "expr") {
      if (si === stmts.length - 1) {
        let end = st.last; if (toks[end].t === "p" && toks[end].x === ";" && end > st.first) end--;
        edits.push({ at: f.s, del: 0, ins: "return (" });
        edits.push({ at: toks[end].e, del: 0, ins: ")" });
      } else if ("([`+-/".includes(src[f.s])) edits.push({ at: f.s, del: 0, ins: ";" });
    }
    st.edits = edits; st.s = f.s; st.e = toks[st.last].e;
  });
  let body = ""; let at = 0; const pieces = [];
  for (const st of stmts) { const text = applyEdits(src, st.s, st.e, st.edits); body += src.slice(at, st.s) + text; at = st.e; pieces.push({ text, pos: st.s }); }
  body += src.slice(at);
  const prelude = hoist.map((h) => SCOPE + "." + h + " = " + h + ";").join("");
  return { body, prelude, pieces, toks };
}
const wrap = (prelude, body) => "with(" + SCOPE + "){ return (async()=>{ " + prelude + body + "\n})() }";
function lineCol(src, pos) { const pre = src.slice(0, pos); const nl = pre.lastIndexOf("\n"); return { line: pre.split("\n").length, col: pos - nl }; }

// ---------------------------------------------------------------- check
function lev(a, b) {
  const d = Array.from({ length: a.length + 1 }, (_, i) => [i]); for (let j = 1; j <= b.length; j++) d[0][j] = j;
  for (let i = 1; i <= a.length; i++) for (let j = 1; j <= b.length; j++) d[i][j] = Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1));
  return d[a.length][b.length];
}
let opNames = new Set(); let waitingOps = new Set();
function suggest(n) {
  let best = null; let bd = Math.min(2, Math.max(1, n.length >> 1)) + 1;
  for (const o of [...opNames].sort()) { const x = lev(n, o); if (x < bd) { bd = x; best = o; } }
  return best;
}
const strVal = (x) => x.slice(1, -1);
function opRefs(toks) {
  const refs = [];
  for (let i = 0; i < toks.length; i++) {
    const t = toks[i]; if (t.t !== "id" || (t.x !== "ops" && t.x !== "call")) continue;
    const pv = toks[i - 1]; if (pv && pv.t === "p" && (pv.x === "." || pv.x === "?.")) continue;
    if (t.x === "call") { const a = toks[i + 1]; const b = toks[i + 2]; if (a && a.x === "(" && b && b.t === "str") refs.push({ names: [strVal(b.x)], pos: t.s, whole: true }); continue; }
    const a = toks[i + 1]; if (!a) continue;
    if (a.t === "p" && a.x === ".") {
      const names = []; let k = i + 1;
      while (toks[k] && toks[k].x === "." && toks[k].t === "p" && toks[k + 1] && toks[k + 1].t === "id") { names.push(toks[k + 1].x); k += 2; }
      if (names.length) refs.push({ names, pos: t.s, whole: false });
    } else if (a.t === "p" && a.x === "[" && toks[i + 2] && toks[i + 2].t === "str" && toks[i + 3] && toks[i + 3].x === "]") refs.push({ names: [strVal(toks[i + 2].x)], pos: t.s, whole: true });
  }
  return refs;
}
// prepare(src): { fn, diagnostics }. Diagnostics are syntax errors first; unknown operations only
// when the source parses.
function prepare(src) {
  let tr;
  try { tr = transform(src); } catch (e) { const lc = lineCol(src, e.at || 0); return { diagnostics: [{ kind: "syntax", line: lc.line, col: lc.col, message: String(e.message) }] }; }
  let fn;
  try { fn = new AsyncFunction(SCOPE, wrap(tr.prelude, tr.body)); } catch (e) {
    let pos = 0; let message = String(e && e.message || e);
    for (const p of tr.pieces) {
      try { new AsyncFunction(SCOPE, "return (async()=>{ " + p.text + "\n})()"); } catch (e2) { pos = p.pos; message = String(e2 && e2.message || e2); break; }
    }
    const lc = lineCol(src, pos); return { diagnostics: [{ kind: "syntax", line: lc.line, col: lc.col, message }] };
  }
  const diagnostics = [];
  for (const r of opRefs(tr.toks)) {
    let k = r.names.length; let known = false;
    if (r.whole) known = opNames.has(r.names[0]); else for (; k > 0; k--) if (opNames.has(r.names.slice(0, k).join("."))) { known = true; break; }
    if (known) continue;
    const name = r.names.join("."); const lc = lineCol(src, r.pos);
    const d = { kind: "unknown-op", line: lc.line, col: lc.col, message: "unknown operation " + name }; const h = suggest(name); if (h) d.hint = h;
    diagnostics.push(d);
  }
  return { fn, diagnostics };
}

// ---------------------------------------------------------------- runs
const als = new AsyncLocalStorage();
const sessions = new Map(); const runs = new Map(); const pending = new Map();
let nextCall = 1; let createLimits = {};
const never = () => new Promise(() => {});

function fmt(a) { return a.map((x) => { if (typeof x === "string") return x; if (x !== null && typeof x === "object") { try { return JSON.stringify(x); } catch { /* fall through */ } } return String(x); }).join(" "); }
function print(...a) {
  const run = als.getStore(); if (!run || run.dead) return;
  const text = fmt(a);
  if (run.limits.max_events > 0 && run.events.length >= run.limits.max_events) { finish(run, "limit", { error: "limit exceeded: max_events", limit: "max_events" }); return; }
  run.events.push(text); out({ log: text, run: run.runId });
}
function armTimer(run) {
  if (!(run.limitMs > 0) || run.status !== "running" || run.waiting > 0) return;
  run.deadline = Date.now() + run.remaining;
  run.timer = setTimeout(() => finish(run, "timeout", { error: "timeout", timeout: true }), run.remaining);
}
function pauseTimer(run) { if (run.timer) { clearTimeout(run.timer); run.timer = null; run.remaining = Math.max(1, run.deadline - Date.now()); } }
// Stops are uncatchable: a stopped run's pending promises are never settled, so no catch or
// finally block in the script can run again, and any later ops call from it hangs.
function call(name, args, opts) {
  const run = als.getStore();
  if (!run || run.dead) return never();
  if (run.limits.max_calls > 0 && run.calls >= run.limits.max_calls) { finish(run, "limit", { error: "limit exceeded: max_calls", limit: "max_calls" }); return never(); }
  run.calls++;
  const id = nextCall++; const waiting = !!(opts && opts.waiting) || waitingOps.has(name);
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject, run, waiting });
    if (waiting && run.waiting++ === 0) pauseTimer(run);
    try { out({ call: Object.assign({ id, run: run.runId, session: run.session, name, args: args === undefined ? {} : args }, waiting ? { waiting: true } : {}) }); }
    catch (e) { pending.delete(id); if (waiting && --run.waiting === 0) armTimer(run); reject(e); }
  });
}
const mk = (path) => new Proxy(function () {}, { get: (_, k) => (k === "then" ? undefined : mk(path.concat(String(k)))), apply: (_, __, a) => call(path.join("."), a[0], a[1]) });
const opsProxy = new Proxy({}, { get: (_, k) => (k === "then" || typeof k !== "string" ? undefined : mk([k])) });
const HELPERS = { ops: opsProxy, call, print };
function scopeProxy(store) {
  return new Proxy(store, {
    has: (_, k) => typeof k === "string" && k !== SCOPE,
    get(t, k) {
      if (typeof k !== "string") return k === Symbol.unscopables ? undefined : t[k];
      if (k in t) return t[k];
      if (k === "input") { const r = als.getStore(); return r ? r.input : undefined; }
      if (k in HELPERS) return HELPERS[k];
      if (k in globalThis) return globalThis[k];
      throw new ReferenceError(k + " is not defined");
    },
    set(t, k, v) { t[k] = v; return true; },
  });
}
function describe(v) {
  let type = v === null ? "null" : Array.isArray(v) ? "array" : typeof v; let preview = "";
  if (typeof v === "function") { type = /^class\b/.test(Function.prototype.toString.call(v)) ? "class" : "function"; preview = "[" + type + " " + v.name + "]"; }
  else { try { preview = JSON.stringify(v); } catch { preview = String(v); } if (preview === undefined) preview = String(v); if (preview.length > 80) preview = preview.slice(0, 77) + "..."; }
  return { type, preview };
}
function finalMsg(run) {
  const base = { id: run.reqId, status: run.status };
  if (run.status === "done") return Object.assign(base, { ok: true, result: run.value, events: run.events });
  if (run.status === "cancelled") return Object.assign(base, { ok: false, error: "cancelled", cancelled: true, events: run.events });
  if (run.status === "timeout") return Object.assign(base, { ok: false, error: "timeout", timeout: true, events: run.events });
  if (run.status === "limit") return Object.assign(base, { ok: false, error: run.error, limit: run.limit, events: run.events });
  return Object.assign(base, { ok: false, error: run.error, events: run.events });
}
function finish(run, status, f) {
  if (run.status !== "running") return;
  run.status = status; run.dead = true; if (f) { run.value = f.value; run.error = f.error; run.limit = f.limit; }
  clearTimeout(run.timer); run.timer = null;
  for (const [cid, p] of pending) if (p.run === run) pending.delete(cid);
  if (!run.replied) { run.replied = true; out(finalMsg(run)); }
  for (const w of run.waiters.splice(0)) w();
  const done = [...runs.values()].filter((r) => r.status !== "running");
  for (let i = 0; i < done.length - 256; i++) runs.delete(done[i].runId);
}
function pollView(run) {
  const v = { status: run.status, done: run.status !== "running", events: run.events.slice(run.cursor) }; run.cursor = run.events.length;
  if (run.status === "done") v.value = run.value;
  else if (run.status !== "running") v.error = run.status === "cancelled" ? "cancelled" : run.error;
  return v;
}
function startRun(id, params) {
  const sess = sessions.get(params.session); if (!sess) return out({ id, ok: false, error: "no such session" });
  if (typeof params.run !== "string" || !params.run) return out({ id, ok: false, error: "run id required" });
  const old = runs.get(params.run); if (old && old.status === "running") return out({ id, ok: false, error: "run id in use" });
  const prep = prepare(String(params.src === undefined ? "" : params.src));
  if (prep.diagnostics.length) return out({ id, ok: false, error: "check failed", diagnostics: prep.diagnostics });
  const limits = Object.assign({}, createLimits, params.limits || {});
  const run = { runId: params.run, reqId: id, session: params.session, status: "running", dead: false, replied: false, events: [], cursor: 0, input: params.input, waiting: 0, calls: 0, limits, limitMs: params.timeout_ms > 0 ? params.timeout_ms : 0, remaining: params.timeout_ms > 0 ? params.timeout_ms : 0, timer: null, waiters: [] };
  runs.set(run.runId, run); sess.runs.add(run);
  armTimer(run);
  if (typeof params.detach_ms === "number" && params.detach_ms >= 0) {
    setTimeout(() => { if (run.status === "running" && !run.replied) { run.replied = true; out({ id, ok: true, detached: true, handle: run.runId }); } }, params.detach_ms);
  }
  als.run(run, async () => {
    try {
      const value = await prep.fn(sess.proxy);
      let json; try { json = JSON.stringify(value); } catch (e) { return finish(run, "error", { error: "result not serializable: " + String(e && e.message || e) }); }
      finish(run, "done", { value: json === undefined ? null : JSON.parse(json) });
    } catch (e) { finish(run, "error", { error: e && e.name && e.name !== "Error" ? e.name + ": " + e.message : String(e && e.message || e) }); }
  });
}
function handle(m) {
  const { id, method } = m; const params = m.params || {};
  const ok = (result) => out({ id, ok: true, result });
  try {
    switch (method) {
      case "version": return ok({ protocol: PROTOCOL, driver: DRIVER_VERSION, engine, engineVersion });
      case "capabilities": return ok({ protocol: PROTOCOL, methods: ["version", "capabilities", "create", "session.open", "session.close", "session.vars", "session.reset", "run", "check", "poll", "cancel"], features: ["detach", "poll", "pause-clock", "vars", "reset", "check", "limits"], limits: ["max_calls", "max_events"], timeouts: ["timeout_ms", "detach_ms"] });
      case "create": {
        const ops = params.operations || []; opNames = new Set(ops.map((o) => o.name)); waitingOps = new Set(ops.filter((o) => o.waiting).map((o) => o.name));
        createLimits = params.limits || {}; return ok({ operations: opNames.size });
      }
      case "session.open": { if (!params.session) return out({ id, ok: false, error: "session required" }); const store = Object.create(null); sessions.set(params.session, { store, proxy: scopeProxy(store), runs: new Set() }); return ok({}); }
      case "session.close": { const s = sessions.get(params.session); if (s) for (const r of s.runs) { finish(r, "cancelled"); } sessions.delete(params.session); return ok({ closed: !!s }); }
      case "session.vars": { const s = sessions.get(params.session); if (!s) return out({ id, ok: false, error: "no such session" }); return ok({ vars: Object.keys(s.store).sort().map((name) => Object.assign({ name }, describe(s.store[name]))) }); }
      case "session.reset": { const s = sessions.get(params.session); if (!s) return out({ id, ok: false, error: "no such session" }); for (const r of s.runs) finish(r, "cancelled"); const names = Object.keys(s.store); for (const k of names) delete s.store[k]; return ok({ cleared: names.length }); }
      case "check": { const p = prepare(String(params.src === undefined ? "" : params.src)); return ok({ diagnostics: p.diagnostics }); }
      case "cancel": { const r = runs.get(params.run); const live = !!r && r.status === "running"; if (live) finish(r, "cancelled"); return ok({ cancelled: live }); }
      case "poll": {
        const r = runs.get(params.handle); if (!r) return out({ id, ok: false, error: "no such run" });
        if (r.status === "running" && params.wait_ms > 0) { let tm; const w = () => { clearTimeout(tm); ok(pollView(r)); }; tm = setTimeout(() => { const i = r.waiters.indexOf(w); if (i >= 0) r.waiters.splice(i, 1); ok(pollView(r)); }, params.wait_ms); r.waiters.push(w); return; }
        return ok(pollView(r));
      }
      case "run": return startRun(id, params);
      default: return out({ id, ok: false, error: "unknown method " + method });
    }
  } catch (e) { out({ id, ok: false, error: String(e && e.message || e) }); }
}
function onMessage(m) {
  if (m.callResult) {
    const p = pending.get(m.callResult.id); if (!p) return;
    pending.delete(m.callResult.id);
    if (p.waiting && !p.run.dead && --p.run.waiting === 0) armTimer(p.run);
    if (m.callResult.ok) p.resolve(m.callResult.result); else p.reject(new Error(m.callResult.error));
  } else handle(m);
}
let buf = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", (d) => {
  buf += d; let i;
  while ((i = buf.indexOf("\n")) >= 0) {
    const line = buf.slice(0, i); buf = buf.slice(i + 1); if (!line.trim()) continue;
    let m; try { m = JSON.parse(line); } catch { continue; }
    onMessage(m);
  }
});
process.stdin.on("end", () => process.exit(0));
process.stdin.on("close", () => process.exit(0));
process.stdout.on("error", () => process.exit(0));
process.on("unhandledRejection", () => {});
process.on("uncaughtException", (e) => { process.stderr.write("driver: uncaught " + String(e && e.stack || e) + "\n"); });

/**
 * freehand: pinned texts and the pure helpers whose bytes the shared conformance fixtures
 * (conformance/freehand/*.json) pin. Nothing here touches the disk or the network.
 */
import { compareCodePoints } from "../order.js"

// --------------------------------------------------------------------------- pinned texts (SPEC §8D)

/** The only placeholder of the pinned prompt. */
export const TRANSCRIPT_PLACEHOLDER = "{transcript_path}"

/** The pinned freehand system prompt (SPEC §8D, byte-pinned). It never varies with the toolkit. */
export const FREEHAND_SYSTEM_PROMPT = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where."

/** Added after the third paragraph with `keepHistoryTool`. */
export const HISTORY_SENTENCE = "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results."

/** The system prompt with `keepHistoryTool`. */
export const FREEHAND_SYSTEM_PROMPT_WITH_HISTORY = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nYour context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where."

/** The `keepTools` prompt when `hideOtherBuiltins` makes bash the model's only built-in tool (the 0.32 text). */
export const FREEHAND_ONE_TOOL_PROMPT = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly."

/** The `keepTools` prompt: adds bash and history to whatever else the host provides (the 0.32 text). */
export const FREEHAND_ADAPTER_PROMPT = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly."

/** The freehand bash tool's description. */
export const BASH_DESCRIPTION = "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later."

/** The 0.32 (`keepTools`) bash tool's description. */
export const BASH_LEGACY_DESCRIPTION = "Run a shell command; returns combined stdout/stderr."

/** Opens the skills lines of the first-message context block. */
export const SKILLS_HEADER = "Skills (read a skill's SKILL.md when a task matches):"

/** Opens the attachment lines of the context block. */
export const ATTACHMENTS_HEADER = "Attachments (files on disk, open them from bash):"

/** Printed to stderr once per process by a bare `freehand()` without `hooks`, whatever `acknowledgeTrusted` says. */
export const HOOKS_NOTICE = "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated"

/** The bridge command bash finds on PATH: POSIX sh, needs only mkfifo, cat, rm and base64 (byte-pinned). */
export const TN_TOOL_SCRIPT = "#!/bin/sh\n# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.\nLC_ALL=C\nexport LC_ALL\nusage() {\n\tprintf '%s\\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2\n\texit 2\n}\ndir=${TOOLNEXUS_BRIDGE:-}\nif [ -z \"$dir\" ] || [ ! -p \"$dir/req\" ]; then\n\tprintf '%s\\n' 'tn-tool: no tool bridge in this shell' >&2\n\texit 2\nfi\nparent=${TOOLNEXUS_CALL_ID:-}\ncase $parent in *[\\\"\\\\]*) parent= ;; esac\nrun=${TOOLNEXUS_RUN:-}\ncase $run in *[!0-9a-f]*) run= ;; esac\nop=${1:-}\nname=\ncase $op in\nlist) [ $# -le 2 ] || usage; name=${2:-} ;;\nhelp) [ $# -eq 2 ] || usage; name=$2 ;;\ncall) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;\n*) usage ;;\nesac\nif [ \"$op\" != list ] || [ -n \"$name\" ]; then\n\tcase $name in\n\t'' | *[!A-Za-z0-9_.:-]*)\n\t\tprintf 'tn-tool: unknown tool %s\\n' \"$name\" >&2\n\t\texit 2\n\t\t;;\n\tesac\nfi\nreq='{\"op\":\"'$op'\",\"parent\":\"'$parent'\",\"run\":\"'$run'\"'\nreq=$req',\"name\":\"'$name'\"'\nif [ \"$op\" = call ]; then\n\targs=${3:-}\n\t[ -n \"$args\" ] || args='{}'\n\treq=$req',\"args\":'$args\nfi\nreq=$req'}'\nr=$dir/r.$$.1\nq=\ntrap 'rm -f \"$r\" ${q:+\"$q\"}' EXIT\ntrap 'exit 130' INT\ntrap 'exit 143' TERM\nrm -f \"$r\"\nmkfifo -m 600 \"$r\" || exit 2\nb=$(printf '%s' \"$req\" | base64) || exit 2\nnl='\n'\noifs=$IFS\nIFS=$nl\nset -f\nset -- $b\nIFS=\nb=\"$*\"\nIFS=$oifs\nset +f\nline=\"$r\t$b\"\n# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,\n# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)\nif [ ${#line} -gt 511 ]; then\n\tq=$dir/q.$$.1\n\t(umask 077 && printf '%s' \"$req\" >\"$q\") || exit 2\n\tline=\"$r\t@$q\"\nfi\nprintf '%s\\n' \"$line\" >\"$dir/req\" || exit 2\nexec 3<\"$r\"\nst=\nIFS= read -r st <&3\ncase $st in\nok) cat <&3; code=0 ;;\nerr) cat <&3; code=1 ;;\n'exit '*) cat <&3 >&2; code=${st#exit } ;;\n*) printf '%s\\n' 'tn-tool: no reply from the host' >&2; code=2 ;;\nesac\nexec 3<&-\nexit \"$code\"\n"

/** The usage line of tn-tool (without its newline). */
export const TN_TOOL_USAGE = "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]"

export const DEFAULT_TIMEOUT_S = 120
export const DEFAULT_TOOL_OUTPUT_MAX_CHARS = 40000
export const DEFAULT_IMAGE_MAX_BYTES = 20 << 20

/** How the freehand prompt joins the host's system prompt. */
export type PromptMode = "append" | "prepend" | "replace"

// --------------------------------------------------------------------------- numbers

/** `x` formatted like C printf `%.<digits>f`: the exact binary value, an exact tie goes to even. */
export function formatFixed(x: number, digits: number): string {
  if (!Number.isFinite(x)) return String(x)
  const neg = x < 0 || Object.is(x, -0)
  const dv = new DataView(new ArrayBuffer(8))
  dv.setFloat64(0, Math.abs(x))
  const hi = dv.getUint32(0), lo = dv.getUint32(4)
  const expBits = (hi >>> 20) & 0x7ff
  let mant = (BigInt(hi & 0xfffff) << 32n) | BigInt(lo)
  let e: number
  if (expBits === 0) e = -1074
  else {
    mant |= 1n << 52n
    e = expBits - 1075
  }
  const scale = 10n ** BigInt(digits)
  let q: bigint
  if (e >= 0) q = mant * scale * (1n << BigInt(e))
  else {
    const num = mant * scale
    const den = 1n << BigInt(-e)
    q = num / den
    const r = num % den
    const twice = r * 2n
    if (twice > den || (twice === den && (q & 1n) === 1n)) q += 1n
  }
  let s = q.toString()
  if (digits > 0) {
    s = s.padStart(digits + 1, "0")
    s = s.slice(0, s.length - digits) + "." + s.slice(s.length - digits)
  }
  return (neg ? "-" : "") + s
}

/** Go's `Duration.Seconds()` of whole milliseconds (or fractional ones). */
export function durationSeconds(ms: number): number {
  const ns = Math.round(ms * 1e6)
  const sec = Math.trunc(ns / 1e9)
  const nsec = ns - sec * 1e9
  return sec + nsec / 1e9
}

/** Go's `Duration.Minutes()`. */
export function durationMinutes(ms: number): number {
  const ns = Math.round(ms * 1e6)
  const min = Math.trunc(ns / 6e10)
  const nsec = ns - min * 6e10
  return min + nsec / 6e10
}

/** 1234567 -> "1,234,567". */
export function thousands(n: number): string {
  let s = String(Math.trunc(n))
  const neg = s.startsWith("-")
  if (neg) s = s.slice(1)
  let out = ""
  for (let i = 0; i < s.length; i++) {
    if (i > 0 && (s.length - i) % 3 === 0) out += ","
    out += s[i]
  }
  return neg ? "-" + out : out
}

// --------------------------------------------------------------------------- bash result

/** Keeps the first limit/2 and the last limit-limit/2 code points of an output longer than limit, with a marker
 * naming the file that holds all of it. limit <= 0 = no cap. */
export function capOutput(out: string, limit: number, file: string): string {
  if (limit <= 0) return out
  const r = Array.from(out)
  const n = r.length
  if (n <= limit) return out
  const head = Math.trunc(limit / 2), tail = limit - head
  if (!file) file = "(not saved)"
  return r.slice(0, head).join("") + `\n…[${n - limit} chars truncated; full output: ${file}]…\n` + r.slice(n - tail).join("")
}

/** The bash tool's result text: the output cut by the cap, exactly one newline after a non-empty body (so
 * everything before the last "\n" is the output byte for byte), then the tail line. */
export function bashResult(out: string, limit: number, outFile: string, timedOut: boolean, secs: number, code: number, elapsedMs: number): string {
  const tail = timedOut ? `[killed after ${secs}s timeout]` : `[exit ${code}, ${formatFixed(durationSeconds(elapsedMs), 1)}s]`
  let body = capOutput(out, limit, outFile)
  if (body !== "") body += "\n"
  return body + tail
}

// --------------------------------------------------------------------------- JSON the way Go writes it

const HEX = "0123456789abcdef"

function goString(s: string, escapeHTML: boolean): string {
  let out = '"'
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    const ch = s[i]
    if (ch === '"') out += '\\"'
    else if (ch === "\\") out += "\\\\"
    else if (c === 0x08) out += "\\b"
    else if (c === 0x0c) out += "\\f"
    else if (c === 0x0a) out += "\\n"
    else if (c === 0x0d) out += "\\r"
    else if (c === 0x09) out += "\\t"
    else if (c < 0x20) out += "\\u00" + HEX[c >> 4] + HEX[c & 15]
    else if (escapeHTML && (ch === "<" || ch === ">" || ch === "&")) out += "\\u00" + HEX[c >> 4] + HEX[c & 15]
    else if (c === 0x2028 || c === 0x2029) out += "\\u202" + HEX[c & 15]
    else if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length && s.charCodeAt(i + 1) >= 0xdc00 && s.charCodeAt(i + 1) <= 0xdfff) {
      out += ch + s[i + 1]
      i++
    } else if (c >= 0xd800 && c <= 0xdfff) out += "\\ufffd"
    else out += ch
  }
  return out + '"'
}

/** `v` as compact JSON the way Go's encoding/json writes a map: keys in code-point order; `escapeHTML` escapes < > &. */
export function goJSON(v: unknown, escapeHTML = false): string {
  if (v === null || v === undefined) return "null"
  switch (typeof v) {
    case "string":
      return goString(v, escapeHTML)
    case "number":
      return Number.isFinite(v) ? String(v) : "null"
    case "boolean":
      return v ? "true" : "false"
  }
  if (Array.isArray(v)) return "[" + v.map((x) => goJSON(x, escapeHTML)).join(",") + "]"
  if (typeof v === "object") {
    const o = v as Record<string, unknown>
    const keys = Object.keys(o).filter((k) => o[k] !== undefined).sort(compareCodePoints)
    return "{" + keys.map((k) => goString(k, escapeHTML) + ":" + goJSON(o[k], escapeHTML)).join(",") + "}"
  }
  return "null"
}

/** A tool's input schema as compact sorted-key JSON without HTML escaping; undefined = "{}". */
export function compactJSON(v: unknown): string {
  if (v === null || v === undefined) return "{}"
  return goJSON(v, false)
}

// --------------------------------------------------------------------------- small helpers

/** The first description line, trimmed, capped at 120 code points with "…" appended only when cut. */
export function listDesc(d: string): string {
  const nl = d.indexOf("\n")
  const first = (nl >= 0 ? d.slice(0, nl) : d).trim()
  const r = Array.from(first)
  return r.length > 120 ? r.slice(0, 120).join("") + "…" : first
}

/** The context-block line naming the n bridged tools and the MCP servers they come from. */
export function toolsLine(n: number, servers: string[]): string {
  const s = servers.length > 0 ? " (" + servers.join(", ") + ")" : ""
  return `${n} more tools are reachable from bash${s}: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.`
}

/** Replaces the core text a prompt placed in `system` with `repl` (the keepTools fallback swap). */
export function swapCore(system: string, core: string, repl: string, mode: PromptMode | string | undefined): string {
  if (core === repl) return system
  if (system === core) return repl
  if (mode === "prepend" && system.startsWith(core + "\n\n")) return repl + system.slice(core.length)
  if (mode !== "prepend" && system.endsWith("\n\n" + core)) return system.slice(0, system.length - core.length) + repl
  const i = system.lastIndexOf(core)
  if (i >= 0) return system.slice(0, i) + repl + system.slice(i + core.length)
  return system
}

/** Whether a shell program runs POSIX sh syntax, so the PATH prefix may be put in front of the command. */
export function posixShell(prog: string): boolean {
  const base = prog.slice(prog.lastIndexOf("/") + 1)
  return ["bash", "sh", "dash", "zsh", "ksh", "ash", "busybox"].includes(base)
}

/** Hex-escapes a conversation id into one directory name. */
export function safeDirName(id: string, sha256Hex: (s: string) => string): string {
  let s = id.replace(/[^A-Za-z0-9._-]/gu, "_")
  if (s !== id || s === "." || s === ".." || s.length > 80) {
    if (s.length > 60) s = s.slice(0, 60)
    s = s + "-" + sha256Hex(id).slice(0, 8)
  }
  return s
}

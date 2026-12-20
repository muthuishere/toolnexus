/**
 * freehand's transcript (SPEC §8D): the model's context is the file <stateDir>/transcript.json. The harness
 * writes it after every turn; when the model edits it with bash, the edited version is what is sent next, and
 * the host's conversation store keeps the unedited messages. Everything here is synchronous on purpose: no
 * await may split a sync / edit-check / save.
 */
import { execFileSync } from "node:child_process"
import crypto from "node:crypto"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import type { AfterRoundEvent } from "../client.js"
import { partSupported, type ContentPart, type PartStyle } from "../content.js"
import { compareCodePoints } from "../order.js"
import type { SkillInfo } from "../skill.js"
import {
  ATTACHMENTS_HEADER, DEFAULT_IMAGE_MAX_BYTES, durationMinutes, formatFixed, SKILLS_HEADER, thousands, toolsLine, TRANSCRIPT_PLACEHOLDER,
} from "./freehand-text.js"

// --------------------------------------------------------------------------- items

/** A text part or an attachment part. Stored attachment form: type image|file|audio, mimeType, name, blob
 * (<sha256>.<ext> under blobs/), bytes. Input form (a model edit): type image and url (file:///abs, or a path
 * relative to bash's directory). */
export interface Part {
  type: string
  text?: string
  mimeType?: string
  name?: string
  blob?: string
  bytes?: number
  url?: string
}

export interface Call {
  id: string
  name: string
  args: Record<string, unknown> | null
}

/** One entry of transcript.json. The file never depends on the provider style; the harness converts items to
 * and from the client's messages. */
export interface Item {
  id: string
  role: string
  parts?: Part[]
  calls?: Call[]
  call?: string
  text?: string
}

/** The harness's own bookkeeping next to the transcript (freehand.json). */
interface StateMeta {
  hostSeen: number
  nextId: number
  calls: number
  in: number
  cached: number
  out: number
  cost: number
  costKnown: boolean
}

/** What happened to a model edit of transcript.json. */
export interface TranscriptEdit {
  /** The number of model calls made so far in the conversation. */
  turn: number
  /** "before-call", "after-round" or "rejected". */
  when: string
  itemsBefore: number
  itemsAfter: number
  bytesBefore: number
  bytesAfter: number
  /** "adopted", "refused" or "rolled back". */
  result: string
  /** Why a file was refused. */
  reason: string
}

/** One model call's usage as the meter sees it. `turn` and `line` are set on the value onMeter receives. */
export interface MeterUsage {
  model: string
  contextTokens: number
  promptTokens: number
  completionTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  cacheHitShare: number
  /** The model call's number in the conversation (from 1). */
  turn?: number
  /** The meter note appended after the turn ("" with noMeter). */
  line?: string
}

const NOTE_REFUSED = (reason: string) => `[harness] transcript.json was edited but could not be loaded (${reason}); the previous transcript is used.`
const NOTE_ROLLBACK = "[harness] the provider rejected your edited transcript.json; restored the last accepted version."

/** The environment of the first-message context block; tests pin it. */
export const freehandEnv = {
  /** The clock, in epoch milliseconds. */
  now: (): number => Date.now(),
  /** The OS name as Go's GOOS prints it. */
  osName: (): string => (process.platform === "win32" ? "windows" : process.platform),
  /** The repository root of dir ("" outside one). */
  gitRoot: (dir: string): string => {
    try {
      return execFileSync("git", ["-C", dir, "rev-parse", "--show-toplevel"], { timeout: 2000, stdio: ["ignore", "pipe", "ignore"] }).toString("utf8").trim()
    } catch {
      return ""
    }
  },
}

function localDate(ms: number): string {
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, "0")
  return `${String(d.getFullYear()).padStart(4, "0")}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

// --------------------------------------------------------------------------- decoding the file (Go struct semantics)

type Dict = Record<string, unknown>
const isDict = (v: unknown): v is Dict => v !== null && typeof v === "object" && !Array.isArray(v)

/** A field decoded the way Go's encoding/json fills a string field: absent or null = zero, anything else but a string is an error. */
function fStr(o: Dict, k: string, where: string): string {
  const v = o[k]
  if (v === undefined || v === null) return ""
  if (typeof v !== "string") throw new Error(`json: cannot unmarshal ${typeName(v)} into Go struct field ${where}.${k} of type string`)
  return v
}

function typeName(v: unknown): string {
  return Array.isArray(v) ? "array" : v === null ? "null" : typeof v === "object" ? "object" : typeof v
}

function decodePart(v: unknown): Part {
  if (!isDict(v)) throw new Error(`json: cannot unmarshal ${typeName(v)} into Go struct field Item.parts of type freehand.Part`)
  const p: Part = { type: fStr(v, "type", "Part") }
  const text = fStr(v, "text", "Part"), mimeType = fStr(v, "mimeType", "Part"), name = fStr(v, "name", "Part")
  const blob = fStr(v, "blob", "Part"), url = fStr(v, "url", "Part")
  let bytes = 0
  const b = v.bytes
  if (b !== undefined && b !== null) {
    if (typeof b !== "number" || !Number.isInteger(b)) throw new Error(`json: cannot unmarshal ${typeName(b)} into Go struct field Part.bytes of type int64`)
    bytes = b
  }
  if (text) p.text = text
  if (mimeType) p.mimeType = mimeType
  if (name) p.name = name
  if (blob) p.blob = blob
  if (bytes) p.bytes = bytes
  if (url) p.url = url
  return p
}

function decodeItem(v: unknown): Item {
  if (!isDict(v)) throw new Error(`json: cannot unmarshal ${typeName(v)} into Go value of type freehand.Item`)
  const it: Item = { id: fStr(v, "id", "Item"), role: fStr(v, "role", "Item") }
  const parts = v.parts, calls = v.calls
  if (parts !== undefined && parts !== null) {
    if (!Array.isArray(parts)) throw new Error(`json: cannot unmarshal ${typeName(parts)} into Go struct field Item.parts of type []freehand.Part`)
    const ps = parts.map(decodePart)
    if (ps.length) it.parts = ps
  }
  if (calls !== undefined && calls !== null) {
    if (!Array.isArray(calls)) throw new Error(`json: cannot unmarshal ${typeName(calls)} into Go struct field Item.calls of type []freehand.Call`)
    const cs = calls.map((c): Call => {
      if (!isDict(c)) throw new Error(`json: cannot unmarshal ${typeName(c)} into Go struct field Item.calls of type freehand.Call`)
      const a = c.args
      if (a !== undefined && a !== null && !isDict(a)) throw new Error(`json: cannot unmarshal ${typeName(a)} into Go struct field Call.args of type map[string]interface {}`)
      return { id: fStr(c, "id", "Call"), name: fStr(c, "name", "Call"), args: (a as Dict | null | undefined) ?? null }
    })
    if (cs.length) it.calls = cs
  }
  const call = fStr(v, "call", "Item"), text = fStr(v, "text", "Item")
  if (call) it.call = call
  if (text) it.text = text
  return it
}

/** Checks the shape SPEC §8D requires of the file; returns the reason it is not loadable, or "". */
export function validateItems(items: Item[]): string {
  if (items.length === 0) return "no items"
  if (items[0].role !== "user") return "the first item is not a user item"
  const open = new Set<string>() // calls of the latest assistant item still waiting for a result
  const seen = new Set<string>()
  const first = () => [...open].sort(compareCodePoints)[0]
  for (let i = 0; i < items.length; i++) {
    const it = items[i]
    const label = it.id || `#${i + 1}`
    switch (it.role) {
      case "user":
      case "note":
        break
      case "assistant":
        if (open.size > 0) return `call ${first()} has no tool result`
        for (const c of it.calls ?? []) {
          if (!c.id || !c.name) return `item ${label} has a call without an id or name`
          if (seen.has(c.id)) return `call id ${c.id} is used twice`
          seen.add(c.id)
          open.add(c.id)
        }
        break
      case "tool":
        if (!open.has(it.call ?? "")) {
          if (seen.has(it.call ?? "")) return `call ${it.call} has more than one tool result, or its result does not follow the assistant item that made it`
          return `tool result ${label} answers no call`
        }
        open.delete(it.call ?? "")
        break
      default:
        return `item ${label} has unknown role ${goQuote(it.role)}`
    }
  }
  if (open.size > 0) return `call ${first()} has no tool result`
  return ""
}

function goQuote(s: string): string {
  return JSON.stringify(s)
}

// --------------------------------------------------------------------------- wire helpers

const toMaps = (v: unknown): Dict[] => (Array.isArray(v) ? v.filter(isDict) : [])

function partFromMap(m: Dict): ContentPart | undefined {
  const s = (k: string) => (typeof m[k] === "string" ? (m[k] as string) : "")
  const t = s("type")
  if (t === "text") return { type: "text", text: s("text") }
  if (t === "image" || t === "file" || t === "audio") {
    const cp: Dict = { type: t, mimeType: s("mimeType"), data: s("data"), url: s("url"), name: s("name") }
    const src = m.source
    if (isDict(src)) {
      cp.data = typeof src.data === "string" ? src.data : ""
      cp.mimeType = typeof src.media_type === "string" ? src.media_type : ""
    }
    return cp as unknown as ContentPart
  }
  return undefined
}

/** Reads a §1B part list in any of its in-memory shapes. */
function contentParts(v: unknown): ContentPart[] | undefined {
  if (!Array.isArray(v)) return undefined
  const out: ContentPart[] = []
  for (const e of v) {
    if (!isDict(e)) return undefined
    const cp = partFromMap(e)
    if (!cp) return undefined
    out.push(cp)
  }
  return out.length > 0 ? out : undefined
}

function hasToolResult(m: Dict): boolean {
  return toMaps(m.content).some((b) => b.type === "tool_result")
}

function isSystem(m: unknown): boolean {
  return isDict(m) && m.role === "system"
}

const sha256 = (b: Buffer | string) => crypto.createHash("sha256").update(b).digest("hex")

function shaOf(b: Buffer): string {
  return sha256(b)
}

/** Strict standard base64 (padding required), as Go's StdEncoding; CR and LF are ignored. */
function decodeBase64(s: string): Buffer | undefined {
  const t = s.replace(/[\r\n]/g, "")
  if (t.length % 4 !== 0 || !/^[A-Za-z0-9+/]*={0,2}$/.test(t)) return undefined
  return Buffer.from(t, "base64")
}

/** The file extension a blob of mime gets. */
export function blobExt(mime: string): string {
  switch (mime.toLowerCase()) {
    case "image/png": return "png"
    case "image/jpeg": case "image/jpg": return "jpg"
    case "image/gif": return "gif"
    case "image/webp": return "webp"
    case "application/pdf": return "pdf"
    case "audio/wav": case "audio/x-wav": case "audio/wave": return "wav"
    case "audio/mpeg": case "audio/mp3": return "mp3"
    case "text/plain": return "txt"
  }
  return "bin"
}

/** Sniffs png, jpeg, gif and webp by their magic bytes. */
function imageMime(h: Buffer): string {
  if (h.length >= 8 && h.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return "image/png"
  if (h.length >= 3 && h[0] === 0xff && h[1] === 0xd8 && h[2] === 0xff) return "image/jpeg"
  const head6 = h.subarray(0, 6).toString("latin1")
  if (head6 === "GIF87a" || head6 === "GIF89a") return "image/gif"
  if (h.length >= 12 && h.subarray(0, 4).toString("latin1") === "RIFF" && h.subarray(8, 12).toString("latin1") === "WEBP") return "image/webp"
  return ""
}

const isRemoteURL = (u: string) => /^https?:\/\//i.test(u)

function writeAtomic(p: string, b: Buffer | string): void {
  const tmp = path.join(path.dirname(p), ".tmp-" + path.basename(p) + "-" + crypto.randomBytes(6).toString("hex"))
  try {
    fs.writeFileSync(tmp, b, { mode: 0o600 })
    fs.renameSync(tmp, p)
  } catch (e) {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      /* gone */
    }
    throw e
  }
}

function within(p: string, root: string): boolean {
  const rel = path.relative(root, p)
  return rel !== ".." && !rel.startsWith(".." + path.sep) && !path.isAbsolute(rel)
}

// --------------------------------------------------------------------------- the run state

/** What a RunState needs from the adapter that owns it. */
export interface StateHost {
  o: {
    noMeter?: boolean
    contextWindow?: number
    imageMaxBytes?: number
    cost?: (u: MeterUsage) => number | undefined
    meter?: { cost?: (u: MeterUsage) => number | undefined }
    onMeter?: (u: MeterUsage) => void
    onTranscriptEdit?: (e: TranscriptEdit) => void
    transcriptPathInShell?: string
  }
  shell: string[]
  workDir(): string
  coreText(): string
}

/** What the context block needs from the run's toolkit. */
export interface CtxInfo {
  skills: string[] // "- NAME: DESCRIPTION (PATH)" lines
  bridged: number
  servers: string[]
}

/** The context block's skill lines for skills, in name order (code points); a skill without a description is left out. */
export function skillLines(skills: Pick<SkillInfo, "name" | "description" | "location" | "origin">[]): string[] {
  const sorted = [...skills].sort((a, b) => compareCodePoints(a.name, b.name))
  const out: string[] = []
  for (const s of sorted) {
    if (!s.description) continue
    let where = s.location
    if (s.origin === "logical" || !where) where = `tn-tool call skill '{"name":"${s.name}"}'`
    out.push(`- ${s.name}: ${s.description} (${where})`)
  }
  return out
}

/** One run's (or one conversation's) transcript. */
export class RunState {
  items: Item[] = []
  meta: StateMeta = { hostSeen: 0, nextId: 0, calls: 0, in: 0, cached: 0, out: 0, cost: 0, costKnown: true }
  /** Attached by this run: the next sync applies the resume rule. */
  fresh = true
  /** SHA-256 of the transcript.json the harness last wrote or adopted. */
  sha = ""
  size = 0
  /** SHA-256 of a refused file, not reported twice. */
  refused = ""
  /** The leading system message of the last request (openai). */
  sys: any
  pending?: MeterUsage
  bashTurn = 0
  bashK = 0
  info: CtxInfo = { skills: [], bridged: 0, servers: [] }
  lastSent: Item[] = []
  lastAccepted: Item[] = []
  /** Appended after lastAccepted was taken. */
  since: Item[] = []
  accepted = false
  editInFlight = false
  dirty = false

  constructor(readonly a: StateHost, readonly dir: string, readonly style: PartStyle, public start: number) {
    this.load()
  }

  get transcriptPath(): string {
    return path.join(this.dir, "transcript.json")
  }
  get metaPath(): string {
    return path.join(this.dir, "freehand.json")
  }

  /** Reads a stored transcript and its bookkeeping, when present. */
  private load(): void {
    try {
      const m = JSON.parse(fs.readFileSync(this.metaPath, "utf8"))
      if (isDict(m)) {
        const n = (k: string) => (typeof m[k] === "number" ? (m[k] as number) : 0)
        this.meta = { hostSeen: n("hostSeen"), nextId: n("nextId"), calls: n("calls"), in: n("in"), cached: n("cached"), out: n("out"), cost: n("cost"), costKnown: typeof m.costKnown === "boolean" ? m.costKnown : false }
      }
    } catch {
      /* none */
    }
    let b: Buffer
    try {
      b = fs.readFileSync(this.transcriptPath)
    } catch {
      return
    }
    try {
      const v = JSON.parse(b.toString("utf8"))
      if (!isDict(v) || !Array.isArray(v.items)) return
      const items = v.items.map(decodeItem)
      if (validateItems(items)) return
      this.items = items
      this.sha = shaOf(b)
      this.size = b.length
    } catch {
      /* unreadable: start over */
    }
  }

  /** Writes transcript.json and freehand.json. */
  save(): void {
    const b = Buffer.from(JSON.stringify({ items: this.items }, null, 2) + "\n", "utf8")
    try {
      writeAtomic(this.transcriptPath, b)
      this.sha = shaOf(b)
      this.size = b.length
    } catch {
      /* the file is the model's convenience; the run goes on */
    }
    try {
      writeAtomic(this.metaPath, JSON.stringify(this.meta))
    } catch {
      /* same */
    }
    this.dirty = false
  }

  /** Flushes a run that ends with unsaved changes. */
  flush(): void {
    if (this.dirty) this.save()
  }

  /** Adds it with a fresh id (unless it has one) and records it for a rollback. */
  appendItem(it: Item): void {
    if (!it.id) {
      this.meta.nextId++
      it = { ...it, id: `i${this.meta.nextId}` }
    }
    this.items.push(it)
    if (this.accepted) this.since.push(it)
    this.dirty = true
  }

  note(text: string): void {
    this.appendItem({ id: "", role: "note", text })
  }

  /** Brings the transcript up to date at a turn boundary: it adopts (or refuses) a model edit of the file, appends
   * the messages the loop added since the last sync, then the notes, and writes the file. */
  sync(msgs: any[], when: string): void {
    const adopt = this.checkEdit(when)
    const before = this.items.length
    const fresh = this.newMessages(msgs)
    const { items: newItems, attached } = this.fromWire(fresh)
    if (this.items.length === 0 && !adopt) {
      const block = this.contextBlock(attached)
      if (block !== "") {
        this.items.push({ id: "c0", role: "user", parts: [{ type: "text", text: block }] })
        this.dirty = true
      }
    }
    for (const it of newItems) this.appendItem(it)
    if (adopt) {
      const t = this.items.length - before
      let msg = `[harness] loaded your edited transcript.json (${adopt.itemsBefore} -> ${adopt.itemsAfter} items`
      if (t > 0) msg += `; the ${t} items of the current turn were appended after them`
      this.note(msg + ").")
    }
    if (this.pending) {
      if (!this.a.o.noMeter && this.pending.line) this.note(this.pending.line)
      this.pending = undefined
    }
    if (this.dirty) this.save()
    if (adopt && this.a.o.onTranscriptEdit) this.a.o.onTranscriptEdit({ ...adopt, turn: this.meta.calls })
  }

  /** The loop messages not yet in the transcript. */
  private newMessages(msgs: any[]): any[] {
    let out: any[]
    if (this.fresh && this.items.length > 0 && msgs.length <= this.meta.hostSeen) {
      // a resumed conversation whose host history is no longer than when the file was last synced: the host
      // rewound or dropped turns, so the file no longer describes it. Rebuild from the host's history (keeping c0).
      this.items = keepContextBlock(this.items)
      out = msgs
    } else if (this.fresh && this.items.length > 0) {
      // a resumed conversation: the host's history is already in the file
      if (this.meta.hostSeen > 0 && msgs.length > this.meta.hostSeen && !isSystem(msgs[this.meta.hostSeen])) out = msgs.slice(this.meta.hostSeen)
      else out = trailingTurn(msgs)
    } else if (msgs.length >= this.meta.hostSeen) {
      out = msgs.slice(this.meta.hostSeen)
    } else {
      // the host shortened its working transcript (a reactive compaction): rebuild
      this.items = keepContextBlock(this.items)
      out = msgs
    }
    this.fresh = false
    this.meta.hostSeen = msgs.length
    return out
  }

  /** The system message to send: a stored system message (a resumed conversation) carries the transcript path an
   * earlier run filled in, often a private directory removed since, so the core text inside it is pointed at this
   * run's transcript.json. */
  currentSystem(sys: any): any {
    const text = sys?.content
    if (typeof text !== "string") return sys
    const p = this.a.o.transcriptPathInShell || this.transcriptPath
    const fixed = rerenderPath(text, this.a.coreText(), p)
    return fixed === text ? sys : { ...sys, content: fixed }
  }

  /** Compares transcript.json with what the harness last wrote and adopts a valid edit (undefined when there is none
   * or it was refused). */
  private checkEdit(when: string): TranscriptEdit | undefined {
    let b: Buffer
    try {
      b = fs.readFileSync(this.transcriptPath)
    } catch {
      return undefined // never written yet, or removed: the harness writes it again
    }
    if (this.sha === "") return undefined
    const sum = shaOf(b)
    if (sum === this.sha || sum === this.refused) return undefined
    const ev: TranscriptEdit = { turn: 0, when, itemsBefore: this.items.length, itemsAfter: 0, bytesBefore: this.size, bytesAfter: b.length, result: "", reason: "" }
    let reason = ""
    let items: Item[] = []
    let raw: unknown
    let parsed = true
    try {
      raw = JSON.parse(b.toString("utf8"))
    } catch (e) {
      parsed = false
      reason = "not valid JSON: " + detail(e)
    }
    if (parsed && raw !== null && !isDict(raw)) {
      parsed = false
      reason = "not valid JSON: json: cannot unmarshal " + typeName(raw) + " into Go value of type map[string]json.RawMessage"
    }
    if (parsed) {
      const r = (raw ?? {}) as Dict
      if (!Array.isArray(r.items)) reason = "no items array"
      else {
        ev.itemsAfter = r.items.length
        try {
          items = r.items.map(decodeItem)
        } catch (e) {
          reason = "an item is not a valid object: " + detail(e)
        }
        if (!reason) reason = validateItems(items)
      }
    }
    if (reason) {
      this.refused = sum
      ev.result = "refused"
      ev.reason = reason
      this.note(NOTE_REFUSED(reason))
      if (this.a.o.onTranscriptEdit) this.a.o.onTranscriptEdit({ ...ev, turn: this.meta.calls })
      return undefined
    }
    this.loadInputParts(items)
    for (const it of items) {
      if (!it.id) {
        this.meta.nextId++
        it.id = `i${this.meta.nextId}`
      }
    }
    this.items = items
    this.sha = sum
    this.size = b.length
    this.editInFlight = true
    this.dirty = true
    ev.result = "adopted"
    ev.itemsAfter = items.length
    return ev
  }

  // ------------------------------------------------------------------------- hooks

  /** BeforeLLM: sync and render; returns the messages for this call only. */
  beforeCall(messages: any[]): any[] {
    this.sys = messages.length > 0 && isSystem(messages[0]) ? this.currentSystem(messages[0]) : undefined
    this.sync(messages, "before-call")
    const send = this.render()
    this.lastSent = cloneItems(this.items)
    return send
  }

  /** Restores the last transcript the provider accepted when it refused a request that carried an adopted edit; the
   * messages to retry the call with, or undefined when this refusal is not the edit's fault. */
  rejected(status: number, body: string): any[] | undefined {
    if (!this.editInFlight || !this.accepted) return undefined
    const b = body.toLowerCase()
    if (status !== 400 && !(status === 422 && (b.includes("message") || b.includes("input")))) return undefined
    const before = this.items.length, bytesBefore = this.size
    this.items = [...cloneItems(this.lastAccepted), ...this.since]
    this.since = [...this.since]
    this.editInFlight = false
    this.note(NOTE_ROLLBACK)
    this.save()
    this.a.o.onTranscriptEdit?.({ turn: this.meta.calls, when: "rejected", itemsBefore: before, itemsAfter: this.items.length, bytesBefore, bytesAfter: this.size, result: "rolled back", reason: "" })
    const send = this.render()
    this.lastSent = cloneItems(this.items)
    return send
  }

  /** Records one model call: the meter's numbers, and that the request was accepted (the transcript it carried
   * becomes the rollback point). */
  observe(model: string, u: { promptTokens?: number; completionTokens?: number; cacheReadTokens?: number; cacheWriteTokens?: number } | undefined): void {
    this.meta.calls++
    this.lastAccepted = this.lastSent
    this.since = []
    this.accepted = true
    this.editInFlight = false
    this.dirty = true
    const prompt = u?.promptTokens ?? 0, completion = u?.completionTokens ?? 0, cr = u?.cacheReadTokens ?? 0, cw = u?.cacheWriteTokens ?? 0
    if (prompt + completion + cr + cw === 0) return // no usage reported: no meter line
    let ctxTokens = prompt + cw
    if (this.style === "anthropic") ctxTokens += cr // anthropic's input_tokens excludes the cache
    const mu: MeterUsage = { model, contextTokens: ctxTokens, promptTokens: prompt, completionTokens: completion, cacheReadTokens: cr, cacheWriteTokens: cw, cacheHitShare: 0, turn: this.meta.calls }
    if (ctxTokens > 0) mu.cacheHitShare = cr / ctxTokens
    this.meta.in += ctxTokens
    this.meta.cached += cr
    this.meta.out += completion
    const cost = this.a.o.cost ?? this.a.o.meter?.cost
    if (!cost) this.meta.costKnown = false
    else {
      const usd = cost(mu)
      if (usd !== undefined && Number.isFinite(usd) && this.meta.costKnown) this.meta.cost += usd
      else this.meta.costKnown = false
    }
    if (!this.a.o.noMeter) mu.line = this.meterLine(ctxTokens)
    this.pending = mu
    this.a.o.onMeter?.(mu)
  }

  /** SPEC §8D's meter note. */
  private meterLine(ctxTokens: number): string {
    let s = `[harness] turn ${this.meta.calls} | context ${thousands(ctxTokens)}`
    const w = this.a.o.contextWindow
    if (w && w > 0) s += ` / ${thousands(w)}`
    s += ` tokens | total in ${thousands(this.meta.in)} (cached ${thousands(this.meta.cached)}) out ${thousands(this.meta.out)}`
    if (this.meta.costKnown) s += ` | $${formatFixed(this.meta.cost, 2)}`
    s += ` | ${formatFixed(durationMinutes(freehandEnv.now() - this.start), 1)} min elapsed`
    return s
  }

  /** AfterRound: sync only (the round's tool results are in). */
  afterRound(ev: Pick<AfterRoundEvent, "messages">): void {
    this.sync(ev.messages, "after-round")
  }

  /** Keeps one bash call's full output under outputs/ and returns its path ("" when it could not be written). */
  saveOutput(out: string): string {
    const turn = this.meta.calls
    if (this.bashTurn !== turn) {
      this.bashTurn = turn
      this.bashK = 0
    }
    this.bashK++
    const k = this.bashK
    const dir = path.join(this.dir, "outputs")
    try {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
      const p = path.join(dir, `t${String(turn).padStart(3, "0")}_c${k}.txt`)
      fs.writeFileSync(p, out, { mode: 0o600 })
      return p
    } catch {
      return ""
    }
  }

  // ------------------------------------------------------------------------- the first-message context block

  environmentLine(): string {
    const cwd = this.a.workDir()
    let line = `Environment: cwd ${cwd} | OS ${freehandEnv.osName()} | shell ${path.basename(this.a.shell[0])} | date ${localDate(freehandEnv.now())}`
    const root = freehandEnv.gitRoot(cwd)
    if (root) line += " | git root " + root
    return line
  }

  /** The text of the leading user item of a new transcript. */
  contextBlock(attached: Part[]): string {
    const lines: string[] = []
    const env = this.environmentLine()
    if (env) lines.push(env)
    if (this.info.skills.length > 0) lines.push(SKILLS_HEADER, ...this.info.skills)
    if (this.info.bridged > 0) lines.push(toolsLine(this.info.bridged, this.info.servers))
    if (attached.length > 0) {
      lines.push(ATTACHMENTS_HEADER)
      for (const p of attached) lines.push(`- ${path.join(this.dir, "blobs", p.blob ?? "")}  ${p.mimeType ?? ""}  ${p.name ?? ""}  ${p.bytes ?? 0} bytes`)
    }
    return lines.join("\n")
  }

  // ------------------------------------------------------------------------- attachments

  /** Stores data under blobs/<sha256>.<ext> and returns the stored part. */
  saveBlob(kind: string, mime: string, name: string, data: Buffer): Part {
    const blob = sha256(data) + "." + blobExt(mime)
    const dir = path.join(this.dir, "blobs")
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    const p = path.join(dir, blob)
    if (!fs.existsSync(p)) writeAtomic(p, data)
    return mkPart({ type: kind, mimeType: mime, name, blob, bytes: data.length })
  }

  readBlob(blob: string): Buffer {
    if (blob !== path.basename(blob) || blob.startsWith(".")) throw new Error("bad blob name")
    return fs.readFileSync(path.join(this.dir, "blobs", blob))
  }

  /** Converts a §1B part to a transcript part: text stays text, inline data becomes a blob, a remote URL is kept. */
  storePart(cp: ContentPart): Part {
    const c = cp as any
    if (c.type === "text" || !c.type) return mkPart({ type: "text", text: c.text ?? "" })
    let data: Buffer | undefined
    let mime: string = c.mimeType ?? ""
    if (c.data) {
      data = decodeBase64(c.data)
      if (!data) return { type: "text", text: `[${c.type} not stored: bad base64]` }
    } else if (typeof c.url === "string" && c.url.startsWith("data:")) {
      const rest = c.url.slice(5)
      const comma = rest.indexOf(",")
      const meta = comma >= 0 ? rest.slice(0, comma) : rest
      const payload = comma >= 0 ? rest.slice(comma + 1) : ""
      const semi = meta.indexOf(";")
      const m = semi >= 0 ? meta.slice(0, semi) : meta
      if (m !== "" && mime === "") mime = m
      data = decodeBase64(payload)
      if (!data) return { type: "text", text: `[${c.type} not stored: bad data URL]` }
    } else {
      return mkPart({ type: c.type, mimeType: mime, name: c.name ?? "", url: c.url ?? "" })
    }
    try {
      return this.saveBlob(c.type, mime, c.name ?? "", data)
    } catch (e) {
      return { type: "text", text: `[${c.type} not stored: ${e instanceof Error ? e.message : String(e)}]` }
    }
  }

  /** Stores a bridged tool's non-text parts and returns one announcement line per part, for tn-tool's output. */
  saveToolParts(parts: ContentPart[]): string[] {
    const lines: string[] = []
    for (const cp of parts) {
      if (cp.type === "text" || !cp.type) continue
      const p = this.storePart(cp)
      if (!p.blob) {
        if (p.url) lines.push(`[${cp.type} at ${p.url} ${(cp as any).mimeType ?? ""}]`)
        else lines.push(p.text ?? "")
        continue
      }
      lines.push(`[${p.type} saved: ${path.join(this.dir, "blobs", p.blob)} ${p.mimeType ?? ""} ${p.bytes ?? 0} bytes; add it to transcript.json to view it]`)
    }
    return lines
  }

  private allowedRoots(): string[] {
    const out: string[] = []
    for (const r of [this.a.workDir(), this.dir, os.tmpdir(), "/tmp"]) {
      if (!r) continue
      try {
        out.push(fs.realpathSync(r))
      } catch {
        /* missing */
      }
    }
    return out
  }

  /** Loads an input-form image part, or says why it cannot. */
  private loadImage(url: string): { part?: Part; why?: string } {
    let p = url.startsWith("file://") ? url.slice("file://".length) : url
    if (!path.isAbsolute(p)) p = path.join(this.a.workDir(), p)
    let real: string
    let st: fs.Stats
    try {
      real = fs.realpathSync(p)
      st = fs.statSync(real)
    } catch {
      return { why: "not found" }
    }
    if (!st.isFile()) return { why: "not a regular file" }
    if (!this.allowedRoots().some((r) => within(real, r))) return { why: "outside allowed folders" }
    const max = this.a.o.imageMaxBytes && this.a.o.imageMaxBytes > 0 ? this.a.o.imageMaxBytes : DEFAULT_IMAGE_MAX_BYTES
    if (st.size > max) return { why: "too large" }
    let data: Buffer
    try {
      data = fs.readFileSync(real).subarray(0, max + 1)
    } catch {
      return { why: "not found" }
    }
    const mime = imageMime(data)
    if (!mime) return { why: "not an image" }
    try {
      return { part: this.saveBlob("image", mime, path.basename(real), data) }
    } catch {
      return { why: "not found" }
    }
  }

  /** Rewrites every input-form image part of an edited transcript to the stored form, or to the text [image not attached: REASON]. */
  private loadInputParts(items: Item[]): void {
    for (const it of items) {
      const parts = it.parts
      if (!parts) continue
      for (let j = 0; j < parts.length; j++) {
        const p = parts[j]
        if (p.blob || !p.url || isRemoteURL(p.url) || p.url.startsWith("data:")) continue
        if (p.type !== "image") {
          parts[j] = { type: "text", text: `[${p.type} not attached: only images can be added by path]` }
          continue
        }
        const r = this.loadImage(p.url)
        parts[j] = r.why ? { type: "text", text: "[image not attached: " + r.why + "]" } : r.part!
      }
    }
  }

  // ------------------------------------------------------------------------- loop messages -> items

  /** Converts loop messages (openai or anthropic canonical shapes) to items, storing attachments as blobs. It also
   * returns the user attachments it stored (for the context block). */
  fromWire(msgs: any[]): { items: Item[]; attached: Part[] } {
    const items: Item[] = []
    const attached: Part[] = []
    for (const m of msgs) {
      if (!isDict(m)) continue
      const role = typeof m.role === "string" ? m.role : ""
      switch (role) {
        case "system":
          break
        case "user": {
          if (hasToolResult(m)) {
            const text: Part[] = []
            for (const b of toMaps(m.content)) {
              if (b.type === "tool_result") items.push(mkItem({ role: "tool", call: typeof b.tool_use_id === "string" ? b.tool_use_id : "", parts: this.resultParts(b.content, b.parts) }))
              else if (b.type === "text") text.push(mkPart({ type: "text", text: typeof b.text === "string" ? b.text : "" }))
            }
            if (text.length > 0) items.push(mkItem({ role: "user", parts: text }))
            continue
          }
          const parts = this.userParts(m.content)
          for (const p of parts) if (p.blob) attached.push(p)
          items.push(mkItem({ role: "user", parts }))
          break
        }
        case "assistant":
        case "model":
          items.push(this.assistantItem(m))
          break
        case "tool":
          items.push(mkItem({ role: "tool", call: typeof m.tool_call_id === "string" ? m.tool_call_id : "", parts: this.resultParts(m.content, m.parts) }))
          break
      }
    }
    return { items, attached }
  }

  private userParts(content: unknown): Part[] {
    if (typeof content === "string") return [mkPart({ type: "text", text: content })]
    const cps = contentParts(content)
    if (cps) return cps.map((cp) => this.storePart(cp))
    const out: Part[] = []
    for (const b of toMaps(content)) if (typeof b.text === "string") out.push(mkPart({ type: "text", text: b.text }))
    if (out.length === 0) out.push(mkPart({ type: "text", text: content === undefined || content === null ? "<nil>" : String(content) }))
    return out
  }

  /** A tool result: its text, then its attachments. */
  private resultParts(content: unknown, parts: unknown): Part[] {
    const out: Part[] = []
    if (typeof content === "string") out.push(mkPart({ type: "text", text: content }))
    else {
      const cps = contentParts(content)
      if (cps) for (const cp of cps) out.push(this.storePart(cp))
      else for (const b of toMaps(content)) if (typeof b.text === "string") out.push(mkPart({ type: "text", text: b.text }))
    }
    const extra = contentParts(parts)
    if (extra) for (const cp of extra) out.push(this.storePart(cp))
    if (out.length === 0) out.push(mkPart({ type: "text", text: "" }))
    return out
  }

  /** An assistant message (openai content + tool_calls, or anthropic text/tool_use blocks). */
  private assistantItem(m: Dict): Item {
    const parts: Part[] = []
    const calls: Call[] = []
    const c = m.content
    if (typeof c === "string") {
      if (c !== "") parts.push(mkPart({ type: "text", text: c }))
    } else {
      for (const b of toMaps(c)) {
        if (b.type === "text") {
          if (typeof b.text === "string" && b.text !== "") parts.push(mkPart({ type: "text", text: b.text }))
        } else if (b.type === "tool_use") {
          calls.push({ id: typeof b.id === "string" ? b.id : "", name: typeof b.name === "string" ? b.name : "", args: isDict(b.input) ? b.input : {} })
        }
      }
    }
    for (const tc of toMaps(m.tool_calls)) {
      const fn = isDict(tc.function) ? tc.function : {}
      let args: Dict | null = {}
      const a = fn.arguments
      if (typeof a === "string") {
        if (a.trim() !== "") {
          try {
            const v = JSON.parse(a)
            args = v === null ? null : isDict(v) ? v : { _raw: a }
          } catch {
            args = { _raw: a }
          }
        }
      } else if (isDict(a)) args = a
      calls.push({ id: typeof tc.id === "string" ? tc.id : "", name: typeof fn.name === "string" ? fn.name : "", args })
    }
    return mkItem({ role: "assistant", parts, calls })
  }

  // ------------------------------------------------------------------------- items -> request messages

  /** Builds the request messages for the style from the transcript. */
  render(): any[] {
    const out: any[] = []
    if (this.sys !== undefined && this.sys !== null && this.style !== "anthropic") out.push(this.sys)
    const names = new Map<string, string>()
    const anthropic = this.style === "anthropic"
    const items = this.items
    for (let i = 0; i < items.length; i++) {
      const it = items[i]
      switch (it.role) {
        case "user":
          out.push({ role: "user", content: this.userContent(it.parts ?? []) })
          break
        case "note": {
          const lines = [it.text ?? ""]
          while (i + 1 < items.length && items[i + 1].role === "note") {
            i++
            lines.push(items[i].text ?? "")
          }
          out.push({ role: "user", content: lines.join("\n") })
          break
        }
        case "assistant": {
          for (const c of it.calls ?? []) names.set(c.id, c.name)
          if (anthropic) {
            const blocks: any[] = []
            const t = joinText(it.parts ?? [])
            if (t !== "") blocks.push({ type: "text", text: t })
            for (const c of it.calls ?? []) blocks.push({ type: "tool_use", id: c.id, name: c.name, input: c.args ?? {} })
            if (blocks.length === 0) continue
            out.push({ role: "assistant", content: blocks })
            continue
          }
          const msg: any = { role: "assistant", content: joinText(it.parts ?? []) }
          if (it.calls && it.calls.length > 0) {
            msg.tool_calls = it.calls.map((c) => ({ id: c.id, type: "function", function: { name: c.name, arguments: goJSONHTML(c.args ?? {}) } }))
          }
          out.push(msg)
          break
        }
        case "tool": {
          if (anthropic) {
            const blocks: any[] = []
            for (;;) {
              const t = items[i]
              const { text, atts } = this.resultContent(t.parts ?? [])
              const b: any = { type: "tool_result", tool_use_id: t.call ?? "", content: text }
              if (atts.length > 0) b.parts = atts
              blocks.push(b)
              if (i + 1 < items.length && items[i + 1].role === "tool") {
                i++
                continue
              }
              break
            }
            out.push({ role: "user", content: blocks })
            continue
          }
          const { text, atts } = this.resultContent(it.parts ?? [])
          const msg: any = { role: "tool", tool_call_id: it.call ?? "", content: text }
          if (atts.length > 0) {
            msg.parts = atts
            msg.name = names.get(it.call ?? "") ?? ""
          }
          out.push(msg)
          break
        }
      }
    }
    return out
  }

  /** A plain string for one text part, else a §1B part list. */
  private userContent(parts: Part[]): string | ContentPart[] {
    if (parts.length === 1 && parts[0].type === "text") return parts[0].text ?? ""
    const out = parts.map((p) => this.renderPart(p))
    return out.length === 0 ? "" : out
  }

  /** A tool result's text and the attachments the style carries; the others become text. */
  private resultContent(parts: Part[]): { text: string; atts: ContentPart[] } {
    const texts: string[] = []
    const atts: ContentPart[] = []
    for (const p of parts) {
      const cp = this.renderPart(p)
      if (cp.type === "text") texts.push((cp as any).text ?? "")
      else atts.push(cp)
    }
    return { text: texts.join("\n"), atts }
  }

  /** Turns a transcript part into a §1B part the style can carry, or a text note naming its file. */
  renderPart(p: Part): ContentPart {
    if (p.type === "text") return textPart(p.text ?? "")
    if (p.blob) {
      let data: Buffer
      try {
        data = this.readBlob(p.blob)
      } catch {
        return textPart(`[${p.type} missing: blobs/${p.blob}]`)
      }
      const cp = clean({ type: p.type, mimeType: p.mimeType, data: data.toString("base64"), name: p.name }) as unknown as ContentPart
      if (!partSupported(this.style, cp)) return textPart(`[${p.type} attached: blobs/${p.blob} ${p.mimeType ?? ""} ${p.bytes ?? 0} bytes; open it from bash]`)
      return cp
    }
    if (p.url && isRemoteURL(p.url)) {
      const cp = clean({ type: p.type, mimeType: p.mimeType, url: p.url, name: p.name }) as unknown as ContentPart
      if (!partSupported(this.style, cp)) return textPart(`[${p.type} attached: ${p.url}]`)
      return cp
    }
    if (p.url) return textPart("[image not attached: not loaded]")
    return textPart("")
  }
}

// --------------------------------------------------------------------------- small helpers

/** The OpenAI `arguments` string as Go's json.Marshal writes a map: sorted keys, < > & escaped. */
import { goJSON } from "./freehand-text.js"
function goJSONHTML(v: unknown): string {
  return goJSON(v, true)
}

function textPart(text: string): ContentPart {
  return { type: "text", text } as ContentPart
}

function clean(o: Dict): Dict {
  const out: Dict = {}
  for (const [k, v] of Object.entries(o)) if (v !== undefined && v !== "") out[k] = v
  return out
}

function joinText(parts: Part[]): string {
  return parts.filter((p) => p.type === "text").map((p) => p.text ?? "").join("\n")
}

function cloneItems(items: Item[]): Item[] {
  return [...items]
}

function keepContextBlock(items: Item[]): Item[] {
  return items.filter((it) => it.id === "c0")
}

/** The messages after the last assistant or tool message. */
function trailingTurn(msgs: any[]): any[] {
  for (let i = msgs.length - 1; i >= 0; i--) {
    const m = msgs[i]
    if (!isDict(m)) continue
    if (m.role === "assistant" || m.role === "tool" || m.role === "model") return msgs.slice(i + 1)
    if (hasToolResult(m)) return msgs.slice(i + 1)
  }
  return msgs
}

/** Replaces, in system, the core text as rendered with any transcript path by the core text rendered with path. */
export function rerenderPath(system: string, core: string, p: string): string {
  if (!p || !core.includes(TRANSCRIPT_PLACEHOLDER)) return system
  const parts = core.split(TRANSCRIPT_PLACEHOLDER)
  let re = ""
  parts.forEach((part, i) => {
    if (i > 0) re += part === "" && i === parts.length - 1 ? "[^\\n]*" : "[^\\n]*?"
    re += part.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")
  })
  const rendered = core.split(TRANSCRIPT_PLACEHOLDER).join(p)
  return system.replace(new RegExp(re, "g"), () => rendered)
}

function mkPart(p: Part): Part {
  const out: Part = { type: p.type }
  if (p.text) out.text = p.text
  if (p.mimeType) out.mimeType = p.mimeType
  if (p.name) out.name = p.name
  if (p.blob) out.blob = p.blob
  if (p.bytes) out.bytes = p.bytes
  if (p.url) out.url = p.url
  return out
}

function mkItem(it: { role: string; parts?: Part[]; calls?: Call[]; call?: string; text?: string }): Item {
  const out: Item = { id: "", role: it.role }
  if (it.parts && it.parts.length) out.parts = it.parts
  if (it.calls && it.calls.length) out.calls = it.calls
  if (it.call) out.call = it.call
  if (it.text) out.text = it.text
  return out
}

function detail(e: unknown): string {
  return (e instanceof Error ? e.message : String(e)).replace(/\s*\([^)]*\)/g, "").replace(/\n/g, " ")
}

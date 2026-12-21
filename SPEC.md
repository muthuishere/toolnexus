# toolnexus — Shared Contract

A small, provider-agnostic library that gives **any LLM** the same two dynamic
capabilities opencode has:

1. **Dynamic MCP servers** — read an MCP config file, connect to every server
   (local stdio + remote streamable-HTTP), and expose each server tool as a
   uniform tool.
2. **Dynamic agent skills** — read a skills folder (`**/SKILL.md`), and expose a
   single `skill` tool that loads a skill's instructions + resources on demand
   (progressive disclosure), exactly like opencode/Claude skills.

The output is a single **Toolkit** of uniform `Tool`s plus adapters that emit the
tool schema in OpenAI / Anthropic / Gemini formats. You wire the schema into your
LLM call; when the model asks for a tool, you call `toolkit.execute(name, args)`.

This contract is identical across the eight implementations — `js/`, `python/`, `golang/`,
`java/`, `csharp/`, `elixir/`, `clojure/` and `rust/`. Each builds on the most popular MCP SDK
for that language — except Elixir, which (lacking a mature SDK) owns its MCP
client in-house. Rust is held to tier `full`, the same bar as the other seven (see
`conformance/options_manifest.json`); a section below that says "all seven ports" predates the
Rust port and now covers it too:

| Lang   | MCP SDK                                  |
|--------|------------------------------------------|
| JS/TS  | `@modelcontextprotocol/sdk` (same as opencode) |
| Python | `mcp` (modelcontextprotocol/python-sdk)  |
| Go     | `github.com/mark3labs/mcp-go`            |
| Java   | `io.modelcontextprotocol.sdk:mcp` (official)   |
| C#     | `ModelContextProtocol` (official)        |
| Elixir | in-house client (`Toolnexus.Mcp.*` — JSON-RPC 2.0, stdio + streamable-HTTP) |
| Rust   | `rmcp` (official Rust SDK) |

> **Who reads this:** nobody, normally. End users read the per-language READMEs.
> This file exists only so a future porter keeps JS/Python/Go byte-identical.
> The one-page contract below is the whole obligation; everything after §1 is
> reference detail.

---

## 0. Conformance contract (the whole thing, one page)

A new language port is "correct" iff these hold. Run it against the shared
`examples/` (same `mcp.json` + skill) and the outputs must match the others.

1. **Tool** = `{ name, description, inputSchema (JSON-Schema object), source, execute(args,ctx)->ToolResult }`.
   `ToolResult = { output: string, isError: bool, parts?: ContentPart[], metadata?, structured?, meta? }`;
   `Tool.outputSchema?` describes `structured`. Absent ⇒ byte-identical output everywhere.
1b. **ContentPart** = `text | image | file | audio` (§1B). Non-text parts carry `mimeType` plus
   exactly one of `data` (standard base64, padded, unwrapped) or `url`. **Never a path.**
2. **sanitize(x)** = replace `[^a-zA-Z0-9_-]` with `_`. **MCP tool name** = `sanitize(server)_sanitize(tool)`.
3. **MCP config**: accept top-level `mcpServers` | `servers` | `mcp`. `url`⇒remote, `command`⇒local.
   `disabled`/`enabled:false` ⇒ skip. Default timeout 30000ms. A failed server is isolated (status `failed`), never fatal.
   Remote `headers` values expand `${ENV_VAR}` from the environment (never logged).
   **Protocol (§2, target of `upgrade-mcp-2026-07-28`):** `server/discover` first; on `2026-07-28` every
   request carries `_meta` `io.modelcontextprotocol/{protocolVersion,clientCapabilities,clientInfo}` and, over
   HTTP, `MCP-Protocol-Version`/`Mcp-Method`/`Mcp-Name`; missing `resultType` ⇒ `complete`; MRTR
   `input_required` ⇒ §10 (form⇒`input`, url⇒`authorization`), retried with `inputResponses`+`requestState`;
   a `tools/call` is **never** re-sent except after 401 / 403 `insufficient_scope`. Discover failing ⇒ the
   frozen pre-2026 path (§2.F). OAuth (§2A): PRM → AS metadata → pre-registered `clientId` → CIMD (**no DCR**),
   PKCE S256 + `resource`, `state`+`iss` checked, tokens never logged; `auto` or §10 `authorization` pause.
   Opt-in `toolSearch` ⇒ only `search_tools` + `call_tool`. **MCP server** (§7C): 2026-07-28 only, HTTP only,
   header mismatch `-32020` checked before unsupported version `-32022`, serverInfo in result `_meta`, skills
   extension, optional `auth` (§2A.2). Fixtures: `examples/mcp-2026/`.
4. **MCP execute**: `isError`⇒error w/ joined text; `structuredContent`⇒`JSON.stringify`; else joined text parts.
   **`content[]` non-text entries become `ToolResult.parts` on EVERY branch** — image⇒`image`,
   audio⇒`audio`, `resource_link`⇒`file{url}`, `resource` blob⇒`file{data}`, `resource` text⇒
   appended to `output`. Nothing is dropped silently.
5. **Skills**: glob `**/SKILL.md`, YAML frontmatter (`name` required), body=content, first name wins.
   **Order is normative** — roots in the order the caller passed them, then by DEPTH (path segment
   count) ASCENDING, with Unicode CODE POINT over the relative path as the tie-break within a depth
   (sort explicitly; never inherit filesystem order, never a UTF-16 code-UNIT default). Depth first
   is what makes a top-level skill beat a nested copy for EVERY name, not just the ones sorting
   before the nested directory, so "first" is the same file in every port. Strict YAML first, guarded line-wise fallback only on
   frontmatter YAML refused; skips come back as data (`location`, `reason`, `detail`). §3.
6. **`skill` tool** output is byte-exact:
   ```
   <skill_content name="NAME">
   # Skill: NAME

   <trimmed body>

   Base directory for this skill: file:///abs/dir
   Relative paths in this skill (e.g., scripts/, reference/) are relative to this base directory.
   Note: file list is sampled.

   <skill_files>
   <file>/abs/path</file>
   </skill_files>
   </skill_content>
   ```
   `skillsPrompt()` (when ≥1 described skill) = the instruction preamble (§3) + `\n\n` +
   `## Available Skills\n- **name**: description` (sorted by Unicode CODE POINT over the name —
   never a locale-sensitive comparator — described only); empty/"no skills" otherwise.
7. **Adapters** (schema only): OpenAI `{type:"function",function:{name,description,parameters}}` ·
   Anthropic `{name,description,input_schema}` · Gemini `[{functionDeclarations:[{name,description,parameters}]}]`.
8. **native** tool (`source:"native"`): fn→Tool; string return⇒output, throw/err⇒isError.
9. **http** tool (`source:"http"`): `{ph}` URL substitution, `${ENV}` header expansion (never logged),
   non-2xx⇒`HTTP <status>: <body>` isError, else body text.
10. **Unified client**: `{baseUrl,style:"openai"|"anthropic",model,apiKey?}`; system = systemPrompt+`\n\n`+skillsPrompt();
    loop call→execute tool calls→feed back (provider's tool-result shape)→repeat to maxTurns(10).
    Opt-in `stopRecovery` (default off, §8): malformed tool args ⇒ corrective ×1, truncated ⇒ continue ×3,
    empty answer ⇒ nudge ×1, each with a byte-exact pinned user message.
11. **Built-in tools** (`source:"builtin"`): the default toolset — `bash, read, write, edit, grep, glob,
    webfetch, question, apply_patch, todowrite` — names + input schemas per §4A. **On by default**;
    global toggle (`builtins:false` | `builtins.disabled:true` | `builtins.enabled:false` ⇒ whole source off, MCP
    precedence). **Per-tool** override via `builtins.tools` (a name→bool map on the all-on baseline: `{bash:false}` drops
    `bash`, `{...:true}` keeps it on). Global-off short-circuits the map. Surfaced via the tool-schema array only
    (like MCP) — **not** the system prompt. **Host boundary** (§4A): `builtins.shell` (argv prefix, used verbatim;
    detected at construction when absent — `sh -c` on POSIX, `%COMSPEC%`→`pwsh`→`powershell`→`bash` on Windows),
    `builtins.baseDir` (what a RELATIVE path means, incl. inside `apply_patch`'s text and as `bash`'s default
    `workdir`; empty ⇒ process cwd), `builtins.confineToBaseDir` (opt-in, canonical-form refusal). A `bash`
    timeout or cancellation kills **the whole job** — process group / Job Object — TERM, 2000 ms, KILL.
12. **Suspension** (§10): a `ToolResult` whose `metadata.pending` is a `Request` is a suspension.
    With a `waitFor` host slot: call `answer = waitFor(request)`; on `ok` re-execute the tool once
    with `Context.answer = answer` and feed that back; on `!ok` (or a second suspension) feed back an
    error result. Without `waitFor`:
    `run` does not hang — it returns `{status:"pending", pending:request}`. `Request` =
    `{id,kind,prompt,url?,data?,expiresAt?}`, `Answer` = `{id,ok,data?}`, keys byte-identical across ports.
    Streaming emits `{type:"pending",request}`. Never name the slot `await` (reserved in JS/Python/C#).
13. **Single-turn translation** (§11): `translate(request) -> result` — ONE provider call, NO loop,
    NO tool execution, NO conversation state. Request takes OpenAI `messages`/`tools`/`tool_choice`
    VERBATIM, plus an optional `toolkit` that is DECLARED (via the §5 adapters) and never executed.
    Result = `{text, toolCalls:[{id,name,arguments}], finishReason, usage, model, raw?}` with
    `arguments` a JSON **string**. Inbound: assistant `tool_calls`⇒tool-use blocks (arguments
    re-parsed to objects), `tool` results⇒tool-result blocks keyed by `tool_call_id` and MERGED
    into ONE user turn when consecutive, `system` hoisted. `finishReason`: any tool call ⇒
    `"tool_calls"`, else length/content_filter/stop. `beforeLLM`/`afterLLM` fire once; tool hooks
    never fire. This is the INBOUND half of the adapters, which are outbound-only.
14. **Media generation** (§7G): `createMedia(client | [client])` — one interface, two faces.
    Seven typed verbs (`image|video|speech|music|transcribe|cloneVoice|talk`) return
    `{files,text?,jobId?,status}`; `media.tools()` exposes `generate_image|generate_video|generate_speech|generate_music|transcribe_audio|clone_voice|talking_video`
    (source `"media"`). Clients: built-in API clients (a2e, ElevenLabs, OpenAI, OpenRouter, fal),
    CLI clients (Grok, Codex), style clients (`loadMediaStyle` + `styleMediaClient`, the JSON
    engine), or a custom `MediaClient`. Routing falls through **only** on status `unavailable`.
    One config shape (`model, models, key, url, command, loop, gather, httpClient`); `gather`
    decides url / download / inline. Error strings, schemas, requests and tool results are
    byte-fixed by `conformance/media/`. `RunResult.files` collects every non-text part a run's
    tools produced (`from`, `callId`), and `toolCalls[].parts` carries them per call.

That's it. The sections below just expand each point with wire-format detail.

---

## 1. Core types

### Tool

The single uniform abstraction. Mirrors opencode's `dynamicTool`.

```
Tool {
  name:        string          // unique, sanitized to [a-zA-Z0-9_-]
  description: string
  inputSchema: JSONSchema      // a JSON-Schema object ({type:"object", properties, ...})
  source:      "mcp" | "skill" | "native" | "http" | "builtin" | "a2a" | "media" | "custom"
  outputSchema?: JSONSchema    // schema of ToolResult.structured; absent ⇒ omitted everywhere
  annotations?:  { title?, readOnlyHint?, destructiveHint?, idempotentHint?, openWorldHint? } // §7C.1
  execute(args: object, ctx?: Context) -> ToolResult
}
```

### ToolResult

```
ToolResult {
  output:    string            // text handed back to the model — ALWAYS required
  isError:   boolean
  parts?:    ContentPart[]     // non-text output (§1B); absent ⇒ byte-identical to pre-0.17
  metadata?: object            // free-form (title, server, skill name, ...) — never on a wire
  structured?: any             // machine-readable result (MCP structuredContent); absent ⇒ byte-identical
  meta?: object                // protocol metadata for the wire result (MCP `_meta`); absent ⇒ omitted
}
```

`structured` does not replace `output`: when a tool sets `structured` and leaves `output` empty, MCP
serve emits the JSON text of `structured` as the text block (the MCP spec asks for equivalent
unstructured content). The client loop (§8) keeps using `output`; `structured` and `meta` are for the
MCP serve surfaces (§7C, §7C.1) until a change says otherwise.

`output` stays required even when `parts` is present: it is what the transcript, compaction,
token estimation and any text-only provider see. A tool returning an image sets `output` to a
description ("screenshot, 1280x720 png") and `parts` to the image.

### ContentPart (§1B)

```
ContentPart =
  | { type: "text",  text: string }
  | { type: "image", mimeType: string, data?: base64, url?: string }
  | { type: "file",  mimeType: string, data?: base64, url?: string, name?: string }
  | { type: "audio", mimeType: string, data?: base64, url?: string }
```

- Exactly one of `data` / `url`. Both, or neither, is a **typed construction error**.
- `data` is **standard base64, padded, no line breaks** (RFC 4648 §4 — not the URL-safe alphabet).
- The mime field is spelled **`mimeType`** in every port and on the wire.
- **A part never holds a filesystem path.** A path does not survive a persisted and replayed
  transcript, nor the MCP / A2A process boundary.

**Edge constructors** normalise at construction, so the path/bytes never enter the part:

| given | becomes |
|---|---|
| a filesystem path | bytes read now, base64d now; `mimeType` from the fixed extension table (§6 `read`) |
| native bytes (`[]byte`/`bytes`/`Uint8Array`/…) | base64d now; `mimeType` required |
| **the host language's own file / stream object** | read to bytes now, base64d now (see below) |
| a `data:<mime>;base64,<b64>` URL | parsed into `{mimeType, data}` — never stored as `url` |
| an `https:` URL | kept as `url` |

**A port accepts the file and byte objects its users already hold.** A caller who has an
`InputStream`, a `FileInfo`, a `Blob`, or an `io.Reader` should not have to convert it by hand;
making them do so is the same ergonomic tax as making them base64 by hand, and it is paid in
every calling program rather than once in the library. Each port therefore accepts at least:

| port | additionally accepts |
|---|---|
| js | `File`, `Blob`, `ArrayBuffer`, `Buffer` (a `Uint8Array` subclass, so already covered) |
| python | `os.PathLike`, and any binary file-like object with `.read()` (`BinaryIO`) |
| golang | `io.Reader`, `fs.File`, `*os.File`, and an `fs.FS` + name |
| java | `java.io.File`, `InputStream` |
| csharp | `FileInfo`, `Stream` |
| elixir | an `iodata` / `File.Stream` |
| clojure | a path, a host byte array (JVM `byte[]` **and** Go `[]byte`), or **any seq of byte values** (vector / list / lazy seq, signed or unsigned). No stream or handle type: `java.io.File` is **JVM-only** and naming it would make the namespace unloadable on cljgo, and koine has no byte-stream abstraction to hide the difference behind. That port says so in a **named error** rather than pretending |

The rule is *accept broadly, store narrowly*: whatever comes in, what lands in the part is bytes
and a `mimeType`. A stream is consumed **eagerly at construction** — a part holding a
half-read stream would not survive the transcript boundary any better than a path does. Where a
port cannot read a source without an error (a stream that throws, a missing file), it reports it
in that port's established way for the surrounding call, never by storing a broken part.

An unknown extension with no explicit `mimeType` is a typed error naming the extension. Mime type
is **never** sniffed from content and **never** resolved through a platform mime database
(`/etc/mime.types` varies per machine and would break cross-port parity).

`maxPartBytes`, when set, is measured in **decoded** bytes and enforced **at request assembly**,
over every part regardless of provenance. Assembly — not construction — is normative, because a
part that arrived from an MCP server never passed through an edge constructor, and a limit a
tool-supplied 50 MB image can walk around is not a limit. Going over follows the same provenance
rule as an unsupported part: an **attached** part errors, a **tool-derived** one degrades to the
placeholder with a warn-once, so a remote server still cannot fail your run.

A port MAY *additionally* check the limit in its edge constructors to fail fast with a better
message. That is a convenience; the assembly check is the guarantee.

**Token estimation for a part is `max(85, floor(decodedBytes / 750))`** — identical in every port.
Two things this is not: it is not the `mimeType` string's length (which scores a 5 MB image at ~3
tokens and makes it uncompactable), and it is not the default `ceil(chars/4)` applied to the
base64 (which scores that same image at ~1.7M tokens and makes it the only thing the compactor
ever evicts). Both extremes were reached independently by different ports before this was pinned,
which is why the formula is normative rather than advisory.

It is an **estimator, not a tokenizer**, and deliberately so: real vision cost is not proportional
to bytes at all — the 82-byte `examples/media/fixture.png` measured **8 500** prompt tokens on
`gpt-4o-mini` and **258** on `gemini-2.5-flash-lite`. No byte-derived formula can be accurate
across providers, so the contract optimises for the one property the compactor actually needs:
every port agrees, and a part is never free.
Logs and §9 events render a part as `{type, mimeType, bytes}`; `data` is **never** logged.

**Three user-visible strings are byte-identical across all eight ports.** They reach a model's
context or a user's terminal, so a port inventing its own wording is exactly the drift §0 exists
to prevent. `<bytes>` is the **decoded** byte count, rendered as a plain integer.

| where | exact form | example |
|---|---|---|
| a part described in text | `<type> (<mimeType>, <bytes> bytes)` | `image (image/png, 82 bytes)` |
| `read` on a media file (`output`) | `<path> (<mimeType>, <bytes> bytes)` | `shot.png (image/png, 82 bytes)` |
| an unsupported part's placeholder | `[unsupported <type> part (<mimeType>, <bytes> bytes)]` | `[unsupported audio part (audio/wav, 41984 bytes)]` |

An MCP result whose `content[]` has **no** text entries takes the first form for `output`, one
line per part, joined with `"\n"` — so an image-only tool result reads `image (image/png, 82
bytes)` rather than the empty string that made this bug invisible. A part carrying a `url`
instead of `data` renders `<bytes>` as `0`.

### Context (optional, passed to execute)

```
Context {
  signal?:  AbortSignal/cancellation token
  timeout?: number (ms)
  answer?:  Answer             // present ONLY on a post-waitFor retry (§10); carries the resolution
}
```

### Pending (suspension — full contract in §10)

A tool that needs an out-of-band, async resolution (login, approval, input) returns a
normal `ToolResult` carrying `metadata.pending = Request`. The client calls the host's
`waitFor(request) -> Answer` and retries the tool. `execute`'s signature is unchanged —
suspension is **data on the existing result**, not a new return type.

```
Request { id, kind, prompt, url?, data?, expiresAt? }   // byte-identical wire data
Answer  { id, ok, data? }
```

---

## 2. MCP source

> **Status: client shipped in all eight ports; server side pending** (OpenSpec change
> `upgrade-mcp-2026-07-28`; the 2026 server builds on PR #140's MCP handler). The reference implementation is the Go spike `spikes/mcp-2026/golang`; all
> eight language spikes under `spikes/mcp-2026/` pass the 8×8 interop matrix (`spikes/mcp-2026/interop.sh`).
> Servers that fail `server/discover` (§2.2a) get the frozen pre-2026 path (§2.F below).
> Shared conformance fixtures: `examples/mcp-2026/`.

toolnexus **owns its MCP layer** (no MCP SDK) and speaks protocol **`2026-07-28`** first, over **stdio**
(local) and **Streamable HTTP** (remote), through one client API. The config file format, type inference,
tool naming (`sanitize(server)_sanitize(tool)`), the per-server load bound, the `tools/call` result mapping
(text / `structuredContent` / `isError` / non-text `parts`), failure isolation, status and the host-facing
extensions are **unchanged** — they are specified in §2.F and apply to both paths. New optional per-server
config keys (absent ⇒ byte-identical behaviour): `auth` (§2A), `description` (tool search, below),
`toolSearch` (below).

### 2.1 Wire constants (byte-exact)

| constant | value |
|---|---|
| protocol version | `2026-07-28` |
| `_meta` key: version | `io.modelcontextprotocol/protocolVersion` |
| `_meta` key: client capabilities | `io.modelcontextprotocol/clientCapabilities` |
| `_meta` key: client info | `io.modelcontextprotocol/clientInfo` |
| `_meta` key: server info | `io.modelcontextprotocol/serverInfo` |
| skills extension id | `io.modelcontextprotocol/skills` |
| method not found / invalid params | `-32601` / `-32602` |
| header mismatch | `-32020` |
| unsupported protocol version | `-32022` (`data: {supported: [..], requested}`) |

### 2.2 Discover first

- The client sends **`server/discover`** before any other request. If the result's `supportedVersions`
  contains `2026-07-28`, the server is used on the 2026 path. **No `initialize`** is ever sent on it, and
  there is no session (`Mcp-Session-Id`), no resumable SSE and no server→client request.
- `serverInfo` is read from the result, else from result `_meta["io.modelcontextprotocol/serverInfo"]`
  (as GitHub's hosted server sends it).
- `server/discover` failing with `-32601` (method not found) or an unsupported-version error (`-32022`,
  or an HTTP 400/404 equivalent from an old server) ⇒ **frozen fallback** (§2.F). Any other failure is a
  load failure (status `failed`, isolated, never fatal).

### 2.2a Fallback trigger and stdio (pinned for the library, change `upgrade-mcp-2026-07-28` task 1.2)

- **Fallback ⇒ frozen path (§2.F)** when `server/discover` gets: any JSON-RPC **error response** (old
  servers answer `-32601`, `-32600` or a "not initialized" code before `initialize`), an HTTP **400, 404, 405 or 5xx** (the Java SDK's stateless server answers an unknown method with 500; a
  server that is really down then fails on the frozen path too, so the outcome is still `failed`), or a 2xx reply that is not a JSON-RPC response for the request, or a result without
  `"2026-07-28"` in `supportedVersions`. Over **stdio**, a discover that gets no reply within
  `min(timeout, 5 s)` also falls back (older servers may ignore a pre-`initialize` request).
- **stdio probe child (amended, change `reuse-stdio-discover-probe`):** when discover gets a JSON-RPC
  **reply** within `min(timeout, 5 s)` — an error (`-32601` etc.) or a result without `2026-07-28` — the
  **same child** continues into `initialize` on the frozen path over the probe's pipes: exactly **one**
  process start. Only when discover gets **no reply** (silence) is the probe child terminated and the
  frozen path starts its own process, with `env`/`cwd`/`command` unchanged. A port whose frozen path is
  an MCP SDK hands the SDK the probe child's open stdin/stdout (or a minimal adapter transport over
  them). Shared fixture: `examples/mcp-2026/legacy-stdio/` (counts process starts).
- **Load failure** (status `failed`, isolated): connection refused / DNS, an HTTP 401/403 that
  OAuth (§2A) could not satisfy, a stdio child that exits before replying.
- **Caching (resolved):** `tools/list` is fetched once at load on the direct path (as §2.F); tool search
  caches it for `ttlMs` (no hint ⇒ fetched once per load). **stdio concurrency (resolved):** allowed,
  demultiplexed by `id`.
- **Resource on refresh (resolved):** sent by default (spec MUST); `auth.omitRefreshResource: true` drops it.

### 2.3 Every request

- `params._meta` carries `io.modelcontextprotocol/protocolVersion: "2026-07-28"`,
  `io.modelcontextprotocol/clientCapabilities` (`{"elicitation":{"form":{}}}`) and
  `io.modelcontextprotocol/clientInfo` (`{name, version}`).
- Over HTTP the headers `MCP-Protocol-Version: 2026-07-28`, `Mcp-Method: <method>` and, for `tools/call`
  and `prompts/get` (the `name` param) and `resources/read` (the `uri` param), `Mcp-Name: <value>`. A value
  that has leading/trailing whitespace, contains a character outside printable ASCII (0x20–0x7E), or itself
  looks like the sentinel is sent as
  `=?base64?<std-base64>?=`. Remote `headers` (with `${ENV}` expansion, never logged) are added as before.
- Responses are accepted as `application/json` or `text/event-stream` (the final SSE `data:` carrying a
  result or error is used). stdio is one JSON-RPC message per line; responses are demultiplexed by `id`
  (concurrent calls allowed); stderr is passed through and **never parsed**; a dead child fails every
  pending call instead of hanging. stdio carries no headers, so only `-32022` can apply there.

### 2.4 Results: `resultType`, cache hints

- `resultType` missing ⇒ `"complete"`. `"input_required"` ⇒ MRTR (§2.5). Any other value is an error.
- `tools/list` (and other list/read results) may carry `ttlMs` and `cacheScope`; the client MAY cache
  for `ttlMs` (tool search does, below). Absent hints ⇒ no caching.
- The `tools/call` result is mapped onto `ToolResult` exactly as §2.F *Behaviour* specifies.

### 2.5 MRTR (`input_required`) → §10

A `tools/call` result `{resultType:"input_required", inputRequests:{<key>: {method, params}}, requestState?}`
is surfaced through §10 `waitFor`, one `Request` per input request:

- `elicitation/create` with `mode:"form"` ⇒ `Request{kind:"input", prompt: params.message,
  data:{schema: params.requestedSchema}}`; `mode:"url"` ⇒ `Request{kind:"authorization", url}`.
- `Answer` → input response: `ok` ⇒ `{action:"accept", content: answer.data}`; `!ok` ⇒ `decline` when
  `answer.reason=="declined"`, else `cancel` (same mapping as the §2.F elicitation bridge).
- The client re-sends the **same** `tools/call` with `params.inputResponses = {<key>: <response>}` and
  `params.requestState` echoed verbatim from the server (each MRTR `Request.id` is `mrtr-<random>`; an
  OAuth pause's is `auth-<random>`). Further `input_required` rounds repeat; a paused
  round resumes that round, earlier rounds are never re-asked.
- Without a `waitFor`, the loop returns `{status:"pending"}` per §10 (no hang).

### 2.6 No hidden re-execution

The client **never** re-sends a `tools/call` after a lost connection, timeout, 5xx or unreadable response —
the caller gets an error (the server may have executed it; spec issue #3394). It re-sends only after a
pre-dispatch rejection: HTTP **401**, or **403 with `error="insufficient_scope"`**, carrying
`WWW-Authenticate` (§2A), at most 3 auth retries per request. The MRTR re-send (§2.5) is a new round, not a
retry.

### 2.7 Skills extension (SEP-2640) — client

When `server/discover` lists `capabilities.extensions["io.modelcontextprotocol/skills"]`:

- `skills/list` ⇒ `{skills:[{uri, frontmatter}], ttlMs, cacheScope}`; URIs are `skill://<name>/SKILL.md`.
- `skills/get {uri}` ⇒ `{skill:{uri, frontmatter, resources:[{uri, digest:"sha256:<hex>", size}]}}`;
  unknown ⇒ `-32602`.
- `resources/read {uri}` ⇒ `{contents:[{uri, mimeType, text}]}` (`text/markdown` for `.md`, else
  `text/plain`).
- Remote skills join the **same** `skill` tool inventory as local skills (§3); a remote skill's loaded body
  is byte-identical to the local copy of the same files.
- **URI containment** (client and server): percent-decode once, then reject any leftover `%`, `\`, NUL,
  `:`, and any empty / `.` / `..` segment; a download also rejects a resource outside the skill and a
  sha256 mismatch, before writing anything. Server answer for a bad URI: `-32602`.

### 2.8 Tool search (lazy exposure) — client

Opt-in per server: `"toolSearch": true` (+ optional `"description": "<what this server is for>"`). Absent
⇒ unchanged. With it the toolkit exposes **two** tools for that server instead of every server tool:

- `search_tools` — description `"Search the tools of <about> by keywords. Returns name, description and
  inputSchema of the best matches; run one with call_tool."`, schema
  `{type:"object", properties:{query:{type:"string"}, limit:{type:"integer"}}, required:["query"]}`.
  Ranking is BM25 over the tool name (weight ×2, split on `_` and camelCase) and description; each hit is
  `{name, description, inputSchema, server}` where `server` is the configured `description`, or `""` when
  none is configured.
- `call_tool` — description `"Run a tool found with search_tools."`, args `{name, arguments}`; the result
  is identical to a direct call (MRTR still routes through §10).
- **Toolkit names:** the two tools follow normal naming, `sanitize(server)_search_tools` and
  `sanitize(server)_call_tool` (source `mcp`, server = the configured server); `about` = the configured
  `description`, else the server name. In `call_tool`, `name` is the **server's** tool name (as returned by
  `search_tools`), not the prefixed toolkit name; an unknown name is a tool error
  `unknown tool "<name>" on <server>`.
- **`search_tools` result text** is the JSON array of hits (`[{name, description, inputSchema, server}, …]`,
  best first, at most `limit`, default 5), serialised compactly with keys in exactly that order (`name`, `description`, `inputSchema`, `server`; the inputSchema object as the server sent it); no match ⇒ `[]`.
- The per-server `tools` filter and the disable lists apply **before** search: `search_tools` ranks, and
  `call_tool` accepts, only tools the filter allows (a filtered-out name is `unknown tool "<name>" on <server>`).
- Direct server-tool names are hidden in this mode. Search is client-side (the spec has no search method):
  `tools/list` is fetched once and cached for its `ttlMs`.

### 2.9 Not supported

roots, sampling, logging (deprecated by the spec); Dynamic Client Registration (§2A); Tasks extension
(follow-up change); `x-mcp-header` mirroring; SSE progress notifications on the 2026 path; `nextCursor`
pagination on the 2026 path; prompts/resource-template/subscription helpers.

### 2.F Frozen fallback — pre-2026 behaviour (verbatim, frozen)

Used **only** when `server/discover` fails as in §2.2 (servers on 2025-11-25 and older). **Frozen:** no
feature introduced by `upgrade-mcp-2026-07-28` lands here, except OAuth (§2A). The text below is the
pre-change §2, kept verbatim (headings demoted one level); its config format, naming, result mapping and
host-facing extensions also govern the 2026 path. It is deleted when the spec's removal window passes.

#### Config file format

Superset of the Claude-desktop / opencode format. The top-level key may be
`mcpServers` (Claude style), `servers`, or `mcp` — all accepted.

```jsonc
{
  "mcpServers": {
    "filesystem": {
      "type": "local",                       // optional; inferred from command/url
      "command": ["npx", "-y", "@modelcontextprotocol/server-filesystem", "/tmp"],
      "environment": { "FOO": "bar" },        // alias: "env"
      "cwd": "/optional/working/dir",
      "enabled": true,                         // alias: "disabled": false
      "timeout": 30000
    },
    "remote-api": {
      "type": "remote",
      "url": "https://example.com/mcp",
      "headers": { "Authorization": "Bearer ..." },
      "timeout": 30000
    }
  }
}
```

Type inference when `type` is omitted: presence of `url` ⇒ `remote`, presence of
`command` ⇒ `local`.

**`command` + `args` (Claude shape).** A local server's `command` MAY be a non-empty **string** or a
non-empty **array of strings**; an optional `args` array of strings is appended:
`{"command":"node","args":["server.mjs"]}` ⇒ argv `["node","server.mjs"]`, exactly as
`{"command":["node","server.mjs"]}`. The argv is spawned with **no shell interpretation**. An empty
command, a non-string element, or an `args` that is not an array of strings fails the parse with an
error naming the server. A remote server ignores `args`.

**Reserved sibling keys:** when no `mcpServers`/`servers`/`mcp` wrapper is present and the object is
used as the raw server map, the parser MUST ignore the reserved top-level keys **`builtins`** (§4A),
**`agents`** (§7A, outbound), **`a2a`** (§7B, inbound card config), and **`mcpServer`** (§7C, inbound
MCP serve profile — singular, distinct from the client-side plural `mcpServers` wrapper) — they are
sibling config sections, not MCP servers. (Without this, a config file that carries only a `builtins`
toggle, an `agents` block, an `a2a` card block, or an `mcpServer` profile would produce a bogus MCP
server.)

#### Behaviour (mirrors opencode `mcp/index.ts` + `mcp/catalog.ts`)

- **local** → connect over **stdio** (spawn `command[0]` with `command[1:]`, merged
  env = process env + `environment`, in `cwd`).
- **remote** → connect over **streamable-HTTP** (fall back to SSE if needed), with
  optional `headers`. Header values support `${ENV_VAR}` expansion (same as HTTP
  tools, §7) so tokens live in the environment, not the committed config — e.g.
  `"Authorization": "Bearer ${ACME_TOKEN}"`. Values are never logged. (OAuth is out
  of scope for v1 — pass a bearer token via `headers`.)
- A `disabled`/`enabled:false` server is skipped.
- Connect with `timeout` (default **30000 ms**). On failure, record status
  `failed` and continue — one bad server never breaks the toolkit.
- **Per-server load bound.** Each *phase* — connect, `initialize`, `tools/list` —
  is bounded by the server `timeout` (a fresh budget per phase, so a slow-but-working
  server whose init *and* list are each slow still succeeds). A server that connects
  but then stops responding is therefore given up within roughly **(waited phases) ×
  `timeout`** in the worst case, not a single `timeout` — this is intentional (it
  protects slow servers), always **bounded and isolated** (`failed`, never fatal, never
  a hang), and a port MAY bound tighter (≤ per-phase) as long as it never exceeds it.
  Set a smaller per-server `timeout` if a faster give-up on an unresponsive server matters.
- **`tools/call` is bounded by an idle timeout.** Every call carries a fresh
  `_meta.progressToken`; the server `timeout` is time since the call started or since the last
  `notifications/progress` whose token matches that call. A non-matching token never resets it; a
  server that reports nothing times out after `timeout`, as before. There is no absolute cap — an
  endlessly-reporting call is bounded by caller cancellation (§1 `Context`) and the run-level
  `timeoutMs` (§8). The timeout error text is per-port. **Known gaps:** elixir and clojure have no
  per-call cancellation path (clojure: disconnect only); clojure's plain-JSON HTTP responses keep a
  hard deadline. C# previously had no per-call deadline at all, so a silent C# call longer than
  `timeout` now fails.
- After connect, **list tools** (paginate via `nextCursor`) and convert each.
- Tool name = `sanitize(server) + "_" + sanitize(toolName)` where
  `sanitize(x) = x.replace(/[^a-zA-Z0-9_-]/g, "_")`.
- `execute(args)` → `client.callTool({name, arguments: args})`:
  - if result `isError` ⇒ `ToolResult{ isError:true, output: <joined text content> }`
  - if `structuredContent` present ⇒ output = `JSON.stringify(structuredContent)`
  - else ⇒ output = joined text of `content[]` text parts.
  - **and on every one of those three branches**, `content[]`'s non-text entries are mapped onto
    `ToolResult.parts`:

    | MCP content | part |
    |---|---|
    | `image` | `{type:"image", mimeType, data}` — take the SDK's base64 string verbatim |
    | `audio` | `{type:"audio", mimeType, data}` |
    | `resource_link` | `{type:"file", url: <uri>, mimeType?, name?}` |
    | `resource` w/ `blob` | `{type:"file", mimeType, data: <blob>, name?: <uri>}` |
    | `resource` w/ `text` | appended to `output` (not a part) |

    Collecting parts **before** the `structuredContent` and `isError` short-circuits is normative:
    a server returning structured content *and* an image must keep the image. A text-only result
    yields **no** `parts` key at all, so it stays byte-identical.
- `close()` disconnects every client (and kills stdio child trees).

#### Status (queryable)

`connected | disabled | failed`  (v1 drops opencode's `needs_auth` /
`needs_client_registration` since OAuth is deferred.)

#### Elicitation bridge (server→client input, mapped onto §10)

An MCP server may **elicit** input from the user *during* a `tools/call` it is servicing —
`elicitation/create`, a reverse-request on the same session (the mirror of sampling/roots). toolnexus
bridges it onto the one §10 `waitFor` rather than inventing a second input path:

- When the MCP source is constructed **with** a `waitFor` (from `createToolkit({ waitFor })`, typically
  the same function given to the client), the MCP client advertises the `elicitation` capability and
  registers a handler. **Without** a `waitFor`, the capability is not advertised — a compliant server
  will not elicit, so the host degrades cleanly.
- The handler maps the request onto a `Request` and back: **form mode** → `kind:"input"` with the
  `requestedSchema` carried in `data.schema`; **URL mode** → `kind:"authorization"` with `url`. It calls
  `waitFor(request)` and maps the `Answer` to the MCP result: `ok` → `accept` (with `answer.data` as the
  content); `ok==false` → `decline` if `answer.reason=="declined"`, else `cancel`. It satisfies the
  reverse-request **inline** — it does not re-execute the tool; the in-flight `tools/call` resumes when
  the handler returns.
- Credentials are never collected via form/`input` (the §10 trust boundary): a server needing a secret
  uses URL mode → `kind:"authorization"`, entered out-of-band. v1 ships form mode across all ports; URL
  mode where the port's MCP SDK supports it.

#### Host-facing extensions (ctx-aware load, per-server allowlist, list-only inventory)

Additive; grounded in `docs/adr/0001-rag-go-consumer-needs.md`. A caller passing none of these gets
byte-identical behavior.

- **Gap 3 — ctx-aware load + bounded SSE.** A context-aware entry point (`LoadMcpWithContext` /
  `signal` passthrough) propagates the caller's cancellation/deadline through connect, initialize, and
  list, and the SSE-fallback start is bounded by the server `timeout` (it previously ran unbounded).
  A per-server timeout **within** budget marks only that server `failed` and the build continues;
  parent-ctx cancellation/deadline aborts the **whole** load and returns the context error.
- **Gap 7 — per-server tool allowlist.** `ServerConfig.tools` (`name → bool`, keyed on the server's
  ORIGINAL tool name) selects which of a server's tools are exposed, with semantics identical to the
  builtins §4A and skills §3 filters (nil/empty ⇒ all; ≥1 `true` ⇒ allowlist; only-`false` ⇒ drop-list;
  unknown ⇒ ignore+warn). Applied to the listed defs before sanitize/prefix.
- **Gap 6 — list-only inventory.** `ListMcpTools` connects to every enabled server, lists its tool
  defs, and disconnects — no toolkit, nothing left running. Returns per server the full **unfiltered**
  tool defs under their original names (`ToolInfo{name, description, inputSchema}`) plus a per-server
  status (`connected|disabled|failed`); failure isolation as in the normal load.
- **Toolkit sugar.** `DisableTools []string` drops tools by their final exposed name across every
  source; `DisableSkills []string` drops skills by name from the `skill` catalog. Both compose with the
  map filters above.

---

## 2A. MCP authorization (OAuth 2.1, MCP 2026-07-28 `basic/authorization`)

> **Status: client (§2A.1) shipped in all eight ports; server (§2A.2) pending** (change `upgrade-mcp-2026-07-28`; reference
> `spikes/mcp-2026/golang` `auth.go`, `serverauth.go`, `devauth.go`; verified live against Keycloak 26.8.1 and
> GitHub's hosted MCP server). Applies to the 2026 path and to the frozen fallback (§2.F). stdio has no auth.

### 2A.1 Client

Per-server config `auth` (all optional; absent ⇒ a 401 still triggers the flow with CIMD if the AS supports
it): `{ clientId?, clientSecret?, tokenAuthMethod?: "client_secret_basic"|"client_secret_post",
clientIds?: {<issuer>: <id>}, clientMetadataUrl?, redirectUri?, mode?: "auto"|"pause",
omitRefreshResource?: bool, allowHttp?: bool }`, plus a host-supplied **token store** (default in-memory).

1. **Trigger.** HTTP 401 (or 403 `insufficient_scope`) with `WWW-Authenticate: Bearer ...`. After a restart
   the first request goes token-less to learn the issuer before a stored token is sent.
2. **Protected Resource Metadata** (RFC 9728): the challenge's `resource_metadata` URL, else
   `/.well-known/oauth-protected-resource<path>`, else `/.well-known/oauth-protected-resource`. PRM `resource`
   MUST equal the server URI. `authorization_servers[0]` is used; none ⇒ error `PRM lists no
   authorization_servers`. AS must be https (`allowHttp` escape hatch, dev/test only).
3. **AS metadata**: `/.well-known/oauth-authorization-server<path>` (RFC 8414) → `/.well-known/openid-configuration<path>`
   → `<path>/.well-known/openid-configuration` (no path: the first two at root). Metadata `issuer` MUST equal the
   issuer. `code_challenge_methods_supported` lacking `S256` ⇒ refuse (`authorization server does not advertise
   PKCE S256; refusing`).
4. **Client identity, in order:** a pre-registered `clientId` bound to that issuer (`clientIds[issuer]`, or
   `clientId`), optional `clientSecret` via `tokenAuthMethod`; then a **Client ID Metadata Document** URL as
   `client_id` when the AS advertises `client_id_metadata_document_supported`. **No Dynamic Client
   Registration, ever.** Neither ⇒ error naming the issuer: `no client identity for <issuer>: <why> and no
   client id is configured — register an app with <issuer> and set auth.clientId (dynamic client registration
   is not supported)` (byte-exact in every port; `auth.clientId` is the mcp.json key). `<why>` is
   `it does not support Client ID Metadata Documents`, or `auth.clientMetadataUrl is not set` when the AS supports
   CIMD but no URL is configured.
5. **Authorization code + PKCE S256**, `resource=<server URI>` on the authorize and token requests, `scope` =
   the challenge `scope`, else PRM `scopes_supported`. Random `state`.
6. **Callback validation** (before acting on `error`): when the AS advertises
   `authorization_response_iss_parameter_supported`, `iss` MUST be present and equal the issuer (`authorization
   response iss mismatch (possible mix-up attack)` / `authorization response missing iss`); `state` MUST match
   (`authorization response state mismatch`); `error=<e>` ⇒ `authorization denied: <e>`. On failure nothing is
   stored.
7. **Token request** sends `Accept: application/json` and accepts a JSON **or** `application/x-www-form-urlencoded`
   reply (GitHub). Errors are `token endpoint: HTTP <status> <error>` — **never the body**.
8. **Refresh** on expiry (10 s skew) and on 401 `invalid_token` with a refresh token; `resource` is sent unless
   `omitRefreshResource` (Entra). **Single-flight:** concurrent callers share one refresh request.
9. **Step-up** on 403 `insufficient_scope`: re-authorize with the union of the challenge `scope` and the
   previously granted scopes.
10. **Two modes.** `auto` (default for CLI/desktop): open the system browser, receive the callback on
    `http://127.0.0.1:<random>/callback` (5 min timeout). `pause`: no browser — return a §10
    `Request{id:"auth-<random>", kind:"authorization", prompt:"Authorize access to <resource>", url, expiresAt}`
    (10 min expiry) through `waitFor`, or as `{status:"pending"}` without one. The `Answer` carries the callback
    URL the AS redirected to (the reference API is `Resume(id, callbackURL)`); resuming completes the flow and sends the
    **paused request** — same MRTR round, same `inputResponses`/`requestState` — for the first time. The tool
    runs exactly once. Unknown id ⇒ `unknown pending authorization "<id>"`; expired ⇒ `pending authorization
    expired`. Hosts that already answer `authorization` requests (URL elicitation) get OAuth for free.
11. **Token handling.** Credentials are keyed by issuer and sent only once the server's AS issuer is confirmed.
    Tokens, codes, verifiers and secrets are **never logged** and never appear in error text.

### 2A.1a Library surface (pinned; names are per-port idiom of the same words)

- **mcp.json** `auth` object exactly as 2A.1 (keys camelCase in every port's JSON).
- **Load options** (the same place `waitFor` is passed to `loadMcp` / the toolkit today):
  `tokenStore` — `{load(resource) -> Token|null, save(resource, Token), delete(resource)}`, default in-memory per
  load; `openUrl(url)` — how `auto` mode opens the browser (default: the OS opener; tests inject an HTTP GET).
- **Token** `{accessToken, refreshToken?, expiresAt?, scopes[], issuer, clientId}`; its string/debug form never
  shows a token value.
- **Pause answer:** the host answers the §10 `authorization` request with
  `Answer{id, ok:true, data:{callbackUrl:"<the full URL the AS redirected to>"}}`; `ok:false` ⇒ the load or tool
  call fails with `authorization denied: <reason or "cancelled">`. With no `waitFor`, a pause during **load**
  marks that server `failed` with `authorization pending` (isolated); during a **tool call** it returns the §10
  `{status:"pending"}` result like any other MRTR request, and the resumed answer completes the flow and
  sends the paused request once.
- **mode default:** `auto` unless the config says `pause`. A `redirectUri` is required for `pause`, optional for
  `auto` (default loopback).
- **Frozen fallback + OAuth:** a port whose fallback still uses an MCP SDK attaches the bearer token as an
  `Authorization` header to that SDK's HTTP transport; a 401 from the SDK path triggers the same flow once.
  Where a port's SDK cannot take a dynamic header, that port says so in its README and `CHANGELOG.md`.
- **Server side (§2A.2, §7C) is a follow-up** that builds on `serve`'s MCP handler from change
  `add-mcp-serve-handler` (PR #140); the in-process dev authorization server ships with it. Until then ports
  carry a dev AS in **test support code** only.

### 2A.2 Server (`serve` MCP profile)

`mcp.auth = { issuer, audience?, scopes?: {"*": [...], <tool>: [...]}, verify? }`. Absent ⇒ unprotected
(unchanged).

- **PRM** at `/.well-known/oauth-protected-resource` and `/.well-known/oauth-protected-resource/mcp`:
  `{resource: <audience>, authorization_servers: [issuer], scopes_supported: scopes["*"],
  bearer_methods_supported: ["header"]}`.
- **401** for a missing token, `WWW-Authenticate: Bearer resource_metadata="<scheme>://<host>/.well-known/oauth-protected-resource/mcp", scope="<scopes[*]>"`;
  an invalid/expired/wrong-audience token adds `, error="invalid_token"`. Body `{"error":"unauthorized"}`. The
  token and the failure reason are never echoed.
- **403** when the token lacks a needed scope (needed = `scopes["*"]`, plus `scopes[<tool>]` for `tools/call`):
  same header with the **full** needed set and `, error="insufficient_scope"`. Scopes match exactly (no
  hierarchy).
- **Default verifier**: RS256 JWT, keys from the issuer's discovered `jwks_uri` (by `kid`), checks signature,
  `iss`, `aud` = `audience` (default: the server's `/mcp` URL), `exp`. `verify(ctx, token) -> Principal` replaces
  it (opaque tokens / introspection).
- **Principal** `{subject, scopes, claims}` is visible to the tool through its `Context` during execution.
- Header validation (`-32020`/`-32022`, §7C) runs **before** auth.
- **Dev authorization server** (every port, one call, in-process, **not for production**): auto-approves as
  `dev-user`, issues RS256 JWTs, serves AS metadata + JWKS, supports PKCE, CIMD, refresh, and an Entra-style
  "reject `resource` on refresh" switch for tests.

---

## 3. Skill source

### Discovery (mirrors opencode `skill/index.ts`)

- Recursively glob `**/SKILL.md` under the given skills dir(s). Discovery **follows symlinked
  directories and symlinked `SKILL.md` files** (matching opencode's `symlink: true` glob), so a
  skills root that symlinks to out-of-tree skills still discovers them. Symlink cycles are guarded by
  tracking resolved real paths already visited. The sibling-file sampler (§ the `skill` tool) follows
  symlinks the same way.
- Parse the `---`-fenced YAML frontmatter with a **standard YAML parser** (each port uses its
  ecosystem lib: js `yaml`, python `PyYAML`, go `gopkg.in/yaml.v3`, java SnakeYAML, csharp YamlDotNet)
  — NOT a hand-rolled `key: value` split — so folded (`>`), literal (`|`), chomping, quoting, and
  multi-line values all resolve. Scalar values are coerced to string and **trimmed** (so block-scalar
  trailing newlines, which chomp slightly differently per lib, don't leak and the ports stay
  byte-identical). Malformed YAML fails gracefully (empty frontmatter, skill skipped for missing
  `name`), never crashing discovery. Require `name` (string), optional `description` (string). Body
  after frontmatter = `content`.
- **Lenient fallback, in this order and only this order.** A real-world skills corpus contains
  frontmatter the YAML spec refuses but every skill-writing tool emits (an unquoted `description`
  containing a `:`, a stray tab). So: **strict YAML first**; only on frontmatter the standard
  parser has already *refused* does a line-wise `key: rest-of-line` read run, and it is guarded —
  keys at **column 0 only**, **first wins**, and any value opening with `|`, `>`, `&`, `*`, `[`,
  `{` or `!` is **refused** rather than read literally. Line-wise-first is forbidden: it misparses
  block scalars, which strict YAML resolves correctly. A file the fallback cannot rescue is still
  skipped, and the fallback never invents a `description`.
- **What counts as "YAML refused it"** — the rescue runs when the parse THROWS, **or** yields a
  non-mapping, **or** yields a mapping whose `name`/`description` is present but **not a SCALAR**.
  Ports' YAML libraries disagree about inputs like `description: [unterminated` (some throw, some
  recover it into a sequence), so the trigger is defined by the OUTCOME, not by whether an
  exception was raised. **A scalar COERCES** to its trimmed string form — `name: 123` loads as
  `"123"`, `description: true` as `"true"` — and only a **mapping or a sequence** is structurally
  wrong. "Not a string" would be a stricter reading and would break parity against behaviour the
  cross-port tests already pin. The invariant that decides every case: a file never gains an
  **invented** description, and never silently keeps a structurally wrong one.
- **Skips are returned data, not a log line.** The skill-loading result carries the skipped files:
  `{ location, reason, detail }`, where `reason` is the byte-identical stable string and `detail`
  carries the native parser's own error message for a human. A host must not have to call the
  inventory surface to learn that six of eighty-seven skills vanished. A port that also has a warn
  slot MAY call it; the returned data is what conformance compares.
- **Oversized descriptions are warned, never modified** (issue #84). A skill whose `description`
  is longer than **1,024 Unicode code points** (the published Agent Skills limit) is reported in a
  `warnings` list — a sibling of `skipped` on the loader result (over the exposed skills) and on
  the S3 inventory (unfiltered) — as `{ location, reason: "oversized-description", chars }`, where
  `chars` is the description's length in **code points** (not bytes, not UTF-16 units). Exactly
  1,024 does not warn. Order is normative discovery order. The catalog still carries the
  description **in full**; the catalog and the `skill` tool output stay byte-identical, and the
  warning is the entire observable effect. A port also emits it through the warn channel it uses
  for duplicate names (never stdout). Fixture: `conformance/skill_description/`.
- Skill `Info { name, description, location (abs path to SKILL.md), content }`.
- Duplicate names: first wins, log a warning.
- **Discovery order is normative, not each ecosystem's directory walk.** "First wins" only decides
  a duplicate if every port agrees which file comes first, and it did not: on a corpus where
  `docx`/`pdf`/`pptx` each exist twice, `js`/`golang`/`elixir` kept a nested copy while
  `python`/`java`/`csharp` kept the top-level one — same catalog *names*, different winning file,
  therefore different `content` and `location` handed to the model. The order is:
  1. **Roots in the order the host supplied them.** Root 1 is searched wholly before root 2.
  2. **Within a root, by DEPTH — the number of path segments — ASCENDING.** A path relative to the
     root's logical base with fewer segments sorts first, so `xlsx/SKILL.md` (2) precedes
     `synced/6636…/xlsx/SKILL.md` (4). **This is the whole reason a top-level skill beats a nested
     copy of the same name, uniformly, for every name.**
  3. **Then, WITHIN a depth, by Unicode CODE POINT** over that same relative path, compared as one
     string (`/` as the separator, as the comparison character). **Code-point order wins — not
     code-unit order, not locale collation, not case folding, not a segment-aware compare.** The
     two agree for every ASCII and BMP path, so no real corpus moves; the clause exists so a
     divergence is not planted that fires only on an astral-plane (> U+FFFF) filename. **A UTF-16
     host must compare explicitly**, because the platform default is code-UNIT order, which sorts
     surrogate pairs before `U+E000..U+FFFF`: `String.compareTo` (java, and clojure's JVM host),
     `string.CompareOrdinal` (csharp) and `<` on JS strings are all insufficient, and
     `localeCompare` is doubly so. Ports that iterate runes/code points natively (golang, python,
     elixir) are correct by construction but still sort explicitly.

  **Depth is a separate key, not a consequence of the code-point compare — do not fold the two
  into one comparison.** A single code-point sort of the whole path does NOT deliver shallower-wins,
  and the counterexample is in the real corpus: `docx`, `pdf` and `pptx` begin with letters before
  `s`, so they beat `synced/<uuid>/…` and look correct; `xlsx` begins with `x`, so under a pure
  code-point sort it **LOSES** to `synced/<uuid>/xlsx/SKILL.md`. The winner would depend on the
  skill's first letter relative to a sibling directory's name. A fixture that only exercises `docx`
  passes under both rules, which is why this survived six ports and a spec review; a conformance
  fixture MUST carry a name sorting after the nested directory's first segment (`xlsx` vs
  `synced/`) or it proves nothing.
  3. Symlinked entries sort under the path they were discovered at, not their resolved real path.
  **Every port sorts explicitly and never inherits filesystem order** — a walk that happens to be
  sorted (Node's `readdirSync`) satisfies this by accident, not by contract. **An ABSENT sort over
  a directory read is invisible to a search for comparators, and is the same defect class as a
  wrong one**: auditing for `sort`/`OrderBy`/`compare` cannot see a site that never ordered
  anything. Audit the directory READS — `readdir`, `os.listdir`, `os.walk`, `filepath.WalkDir`,
  `Files.list`, `File.ls`, `EnumerateFileSystemEntries` — and confirm every one that feeds
  user- or model-visible output is explicitly ordered. The order is
  observable in `ListSkills` inventory output as well as in duplicate resolution.

### The `skill` tool (mirrors opencode `tool/skill.ts`)

A **single** tool named `skill`, shipped **by default**:

```
name: "skill"
description: <the loader description — see skill.txt below>
inputSchema: { type:"object", properties:{ name:{type:"string",
              description:"The name of the skill to load"} }, required:["name"] }
```

`execute({name})`:
1. Look up the skill; if missing ⇒ `ToolResult{isError:true, output:"Skill \"x\" not found. Available: ..."}`.
2. Sample up to 10 sibling files (everything except `SKILL.md`) in the skill dir, by the
   **collect → sort → truncate** rule below.
3. Return progressive-disclosure block:

```
<skill_content name="NAME">
# Skill: NAME

<trimmed SKILL.md body>

Base directory for this skill: file:///abs/dir
Relative paths in this skill (e.g., scripts/, reference/) are relative to this base directory.
Note: file list is sampled.

<skill_files>
<file>/abs/dir/scripts/foo.sh</file>
...
</skill_files>
</skill_content>
```

**The sample is COLLECT → SORT → TRUNCATE, in that order.** Collect every candidate under the
skill dir, **sort by the path RELATIVE to the skill directory in plain Unicode CODE POINT order**,
*then* cut to the cap. Three things this rule is deliberately NOT:

- **Not the discovery depth rule (§3).** Depth ordering exists to decide which FILE a duplicate
  NAME resolves to; it has no business ordering a flat listing, where it interleaves
  `a-root.txt, z-root.txt, alpha/f.txt` instead of `a-root.txt, alpha/f.txt, z-root.txt`.
- **Not a per-directory sort during traversal.** That makes the result a function of the
  TRAVERSAL, so every port would have to reproduce the same stack discipline to agree — per-level
  ordering is only expressible with a recursive walk, and a port with a plain LIFO stack that
  merely sorts each directory read emits subdirectories in reverse while looking sorted. A global
  sort over relative paths is a function of the FILE SET and the cap alone; there is nothing left
  for six other languages to get subtly wrong. (The case that separates the two: a directory
  `alpha/` beside a file `alpha-b.txt` — flat gives `alpha-b.txt` first, since `-` (0x2D) precedes
  `/` (0x2F); per-level gives `alpha/f.txt` first. Flat wins.)
- **Not a cap applied mid-walk.** Truncating during traversal lets the FILESYSTEM choose which
  files the model sees — a different sample on a different machine, and on some filesystems
  between two runs. Sorting only the survivors of an early `break` is the same bug with a
  comparator in front of it.

> **Emitted paths in this block remain ABSOLUTE**, and that is a deliberate carve-out from the
> `/`-separated relative rule below: §3 pins the block's shape, and because every entry shares the
> skill-directory prefix, ordering by relative path and by the emitted absolute path are the SAME
> order — there is no sort-key/emitted-string mismatch here. Whether it *should* emit relative
> paths is an open eight-port question, not a port-local fix: changing one port alone would break
> §3 byte-identity.

### System-prompt helper

`skillsPrompt()` returns the markdown catalog to inject into the system prompt so
the model knows which skills exist (mirrors opencode `Skill.fmt` + `SystemPrompt.skills`).
When ≥1 described skill exists, it begins with a fixed **instruction preamble** (byte-identical
across all ports) telling the model to load a skill via the `skill` tool, then the list:

```
Skills provide specialized instructions and workflows for specific tasks.
Use the skill tool to load a skill when a task matches its description.

## Available Skills
- **name**: description
- ...
```

When no described skill exists, the output is the existing empty/"No skills are currently
available." result with **no** preamble.

**The list is sorted by Unicode CODE POINT over the skill NAME** — the same comparison rule as §3's
discovery tie-break, applied to the second place it was needed, with the same UTF-16 caveat (a
code-UNIT comparator diverges above U+FFFF). **`localeCompare` and any other locale-sensitive
comparator is forbidden here**: this prompt is pinned byte-identical across ports by §0.10, and a
locale-dependent order is not even stable across two MACHINES running the same port. The `skill`
tool's not-found `"Available: …"` list takes the same rule — it is the same loader's model-visible
text.

### skill.txt (loader description, verbatim from opencode)

```
Load a specialized skill when the task at hand matches one of the skills listed in the system prompt.

Use this tool to inject the skill's instructions and resources into current conversation. The output may contain detailed workflow guidance as well as references to scripts, files, etc in the same directory as the skill.

The skill name must match one of the skills listed in your system prompt.
```

### Host-facing extensions (injectable sources, filter, inventory, sample cap)

All additive: a caller supplying only skill **directories** and nothing else gets byte-identical
behavior to the sections above. Grounded in `docs/adr/0002-skills-consumer-needs.md`.

**S1 — Skills supplied as data / provider.** Besides directories, the source accepts skills as
data — `SkillDef { name, description?, content, resources? (logical names), base? (logical, default
`skill://<name>/`) }` — and/or a lazy provider resolved once at toolkit build. The three sources
compose and dedupe by `name` with the existing **first-wins** rule (directory candidates precede
data candidates). A failing provider is isolated (other sources still load), mirroring MCP
per-server isolation.

**S2 — Per-agent skill allowlist.** An optional `name → bool` filter selects which discovered
skills are exposed, with semantics **identical to the MCP per-server `tools` filter and builtins
§4A**: nil/empty ⇒ all; ≥1 `true` ⇒ allowlist (only true-mapped names); only-`false` ⇒ drop-list
over the all-on baseline; unknown names ignored + warned once. Applied after discovery, before the
`skill` tool is built, so the prompt catalog and the tool's lookup agree.

**S3 — List/validate inventory.** A list-only operation (`listSkills` / `list_skills` / `ListSkills`)
discovers + validates from the same sources and returns `{ skills, skipped }`, where each skip
carries a typed reason: `missing-name` | `malformed-frontmatter` | `duplicate-name` | `unreadable`.
It wires **no** toolkit and leaves nothing open. The inventory is **unfiltered** (it exists to author
the S2 allowlist).

**S4 — Logical output base for non-filesystem skills.** In the `skill` tool output:
- A **directory-sourced** skill is **byte-identical** to the section above — a `file://` base plus
  on-disk sibling sampling (the shared `examples/skills/hello-world` output must not move).
- A **data/provider-sourced** skill uses the logical `base` (default `skill://<name>/`) and lists
  the supplied `resources` in `<skill_files>`, emitting **no** absolute host path. A data skill with
  **no** resources is instruction-only: the `<skill_files>` block (and its "Note: file list is
  sampled." line) is omitted entirely.

**S5 — Configurable sibling-file sample cap.** An optional `sampleLimit`: `0` ⇒ default 10 (today's
behavior), `n > 0` ⇒ cap the sample at `n`, `-1` ⇒ omit the `<skill_files>` block entirely.

---

## 4. Toolkit (aggregator)

```
createToolkit({
  mcpConfig?:  string | object,   // path to config file OR parsed object
  skillsDir?:  string | string[], // one or more skill roots
  extraTools?: Tool[],            // your own custom tools
  builtins?:   boolean | object,  // built-in tools (§4A); default ON. false|{disabled:true}|{enabled:false} ⇒ off;
                                  //   {tools:{bash:false,...}} ⇒ per-tool disable on the all-on baseline
}) -> Toolkit

Toolkit {
  tools()              -> Tool[]                 // mcp tools + skill tool + builtin tools + extras
  get(name)            -> Tool | undefined
  execute(name, args, ctx?) -> ToolResult        // routes to the right tool
  skillsPrompt()       -> string                 // system-prompt catalog
  mcpStatus()          -> { [server]: "connected"|"failed"|"disabled" }
  close()              -> void

  // provider adapters — schema only, names match tools()
  toOpenAI()    -> [{ type:"function", function:{ name, description, parameters } }]
  toAnthropic() -> [{ name, description, input_schema }]
  toGemini()    -> [{ functionDeclarations:[{ name, description, parameters }] }]
}
```

"Custom tools by default" = the `skill` tool (and any `extraTools`) are always in
the toolkit alongside the dynamic MCP tools, so the same toolkit drives any LLM.

### Adapter mapping

- **OpenAI**: `{type:"function", function:{name, description, parameters: inputSchema}}`
- **Anthropic**: `{name, description, input_schema: inputSchema}`
- **Gemini**: `{functionDeclarations:[{name, description, parameters: inputSchema}]}`
  (one element wrapping all tools).

The execution loop is identical for every provider: read the tool name + args the
model returned → `toolkit.execute(name, args)` → feed `output` back as the tool
result message.

### Assembly order & builtin toggle

`tools()` assembles deterministically: (1) drop any builtin whose name a host `extraTools` entry
provides — so a host can shadow a builtin (e.g. a sandboxed `bash`); (2) concatenate the remaining
sources in the order **MCP → skill → builtin → extraTools**; (3) dedupe by name, **first wins** (this
governs the other pairs — MCP beats skill beats builtin). Net effect: MCP > skill > builtin for their
own collisions, and `extraTools` > builtin for a shared name. The builtin
source is **on by default**. The `builtins` option (or a top-level `builtins` key in a parsed config
object) controls it at two levels:
- **Whole source** — `builtins:false`, `{disabled:true}`, or `{enabled:false}` turns the entire source
  off (MCP precedence: `disabled:true` wins, else `enabled:false` disables, else on).
- **Per tool** — `builtins.tools` is a name→bool map applied on the all-on baseline: a tool mapped to
  `false` is dropped, `true` (or absent) stays on. Unknown names are ignored. A whole-source-off
  short-circuits and the map is not consulted.

Builtin tools reach the model **only** through `toOpenAI()/toAnthropic()/toGemini()` (like MCP tools);
nothing about them is added to the system prompt.

---

## 4A. Built-in tools (source: "builtin")

The default toolset toolnexus ships so an agent can act with zero custom wiring — opencode's
built-ins, ported with **identical tool names and input schemas** across all ports. Every tool
here has `source:"builtin"` and obeys the uniform `Tool`/`ToolResult` contract (§1): a failure is a
`ToolResult{isError:true, output:<message>}`, never a thrown exception across the boundary. Paths are
resolved relative to **`baseDir`** — the process working directory when the host sets none — unless
absolute. Implementations are **native per runtime** (child-process / fs / HTTP of each language) —
same behavior, idiomatic shape.

The ten tools (`skill` is its own source, §3, and is not part of this set; the file-backed
`memory` tool is **opt-in** — a persona surface wired only when an agent home dir is present,
§7E — never one of these default, process-stateless builtins):

| name | inputSchema (required unless `?`) | behavior |
|------|-----------------------------------|----------|
| `bash` | `command:string`, `workdir?:string`, `timeout?:number(ms,default 60000)`, `description?:string` | Run one shell command through the **resolved interpreter** (see the host boundary below) in `workdir` (default `baseDir`). Output = combined stdout+stderr. Non-zero exit ⇒ `isError:true`, output includes the exit code. Timeout or cancellation kills **the whole job, not just the interpreter** ⇒ `isError:true`. |
| `read` | `path:string`, `offset?:number(1-based line)`, `limit?:number(lines)` | Read a file. If the extension is in the **media table** below, `output` = a one-line description naming the file and its mime type and `parts` = one part carrying its base64 bytes. Otherwise read as UTF-8 text; with `offset`/`limit`, return that line window. Missing file ⇒ `isError:true`. Undecodable bytes ⇒ `isError:true` naming the file — **never a raised exception escaping into the loop**. |
| `write` | `path:string`, `content:string` | Write `content` to `path` (create/overwrite), creating parent dirs. Output = confirmation w/ byte count. |
| `edit` | `path:string`, `oldString:string`, `newString:string`, `replaceAll?:boolean` | Exact-string replace in `path`. Default replaces the single occurrence; `oldString` absent OR (without `replaceAll`) non-unique ⇒ `isError:true`. `replaceAll:true` replaces all. |
| `grep` | `pattern:string(regex)`, `path?:string(dir,default cwd)`, `include?:string(glob)`, `limit?:number` | Search file contents by regex under `path`, optionally filtered by `include` glob. Output = `rel:line:text` matches — the path **RELATIVE to the walk root**, `/`-separated, and **the same string the matches were sorted by** — collected, sorted, then capped at `limit` (default 100). See the listing rule below. |
| `glob` | `pattern:string`, `path?:string(dir,default cwd)`, `limit?:number` | List files matching the glob under `path`. Output = newline-joined `/`-separated relative paths, collected, sorted, then capped at `limit` (default 100). See the listing rule below. |
| `webfetch` | `url:string`, `format?:"text"\|"markdown"\|"html"(default markdown)`, `timeout?:number(s,default 30)` | HTTP GET `url`; return body as text/markdown/html. Non-2xx ⇒ `isError:true` w/ `HTTP <status>`. |

**The media extension table** — fixed, shared with §1B's edge constructors, identical in every
port. No sniffing, no platform mime database:

| ext | mimeType | part type |
|---|---|---|
| `png` | `image/png` | `image` |
| `jpg`, `jpeg` | `image/jpeg` | `image` |
| `gif` | `image/gif` | `image` |
| `webp` | `image/webp` | `image` |
| `pdf` | `application/pdf` | `file` |
| `mp3` | `audio/mpeg` | `audio` |
| `wav` | `audio/wav` | `audio` |
| `question` | `questions:array` (each `{ question:string, header?:string, options?:string[], multiple?:boolean }`) | **Suspends** (§10) — asking the human is a `Request`, not a special case. First call returns `pending({ kind:"question", prompt:<rendered>, data:{questions} })`; the host's `waitFor` resolves it, the loop re-executes the tool with `ctx.answer`, and the tool returns `ok(<JSON of answer.data>)` (the resolution *is* the answer, as with `kind:"input"`). With no `waitFor`, the run halts durably (`RunResult.status:"pending"`). `<rendered>` = each question's text in order, `" (options: a, b, c)"` appended when it has non-empty `options`, joined by `"\n"` (no trailing newline; `header` is not rendered, it stays in `data.questions`) — **byte-identical across ports**. |
| `apply_patch` | `patchText:string` | Apply one patch using opencode's grammar: `*** Begin Patch` / `*** Add File: p` / `*** Update File: p` / `*** Delete File: p` / `*** End Patch`, with `+`/`-`/context lines. Applies add/update/delete atomically; a hunk that doesn't match ⇒ `isError:true` and no partial write. |
| `todowrite` | `todos:array` (each `{ id:string, text:string, completed:boolean }`) | Replace the session todo list with `todos`. Output = the rendered list. Stateless across processes in v1 (echoes back the list). |

Enable/disable (§4 assembly): the whole source is gated by the `builtins` toggle (`false` /
`{disabled:true}` / `{enabled:false}` ⇒ none of the ten appear anywhere). Individual tools are
gated by `builtins.tools` — a name→bool map on the all-on baseline (`{tools:{bash:false,write:false}}`
drops those two, the rest stay). Whole-source-off wins over the map.

**The capped-listing rule — every listing of filesystem entries that reaches the model.** The
`<skill_files>` sample (§3), `glob` and `grep` all obey one rule, and so does anything else that
walks a tree and truncates:

1. **COLLECT** every candidate. Never `break` at the cap mid-walk — truncating during traversal
   hands the FILESYSTEM the decision about which entries the model sees, which differs by machine
   and, on some filesystems, between two runs of the same code. Sorting only what survived an early
   break is the same defect with a comparator in front of it.
2. **SORT** by the path relative to the walk root, in plain Unicode code point order.
3. **TRUNCATE** to the cap.

**Emit `/` as the separator on every platform, and SORT ON THE SAME STRING you emit.** A port whose
sort key differs from its emitted string is ordering by one thing and displaying another — which is
how an absolute path came to be printed beside a relative-path ordering. POSIX-only ports get the
separator for free; java, csharp and clojure's JVM host convert explicitly. (The `<skill_files>`
block's absolute paths are the one carve-out, and only because its sort key and emitted string
order identically — see §3.)

**The host boundary — the interpreter, the root, and what a kill reaches (ADR 0034).** Three
properties of the host process that the builtins used to close over are host-settable, each
defaulting to the pre-0.20 behaviour so a host that sets nothing observes no change. They sit on the
same `builtins` config object as the toggles (`builtins.shell`, `builtins.baseDir`,
`builtins.confineToBaseDir`), spelled in each port's idiom.

- **`shell`** — the argv prefix `bash` runs a command with, the command appended as the last
  argument: `["sh","-c"]`, `["bash","-lc"]`, `["cmd","/d","/s","/c"]`,
  `["powershell","-NoProfile","-Command"]`. Set, it is used **verbatim**. Absent, an interpreter is
  **detected at toolkit construction** — `sh -c` on POSIX; on Windows `%COMSPEC%` first, then
  `pwsh`, `powershell`, and a POSIX `bash` if one resolves. `%COMSPEC%` leads because PowerShell is
  routinely blocked by execution or application-control policy, while `%COMSPEC%` is always present.
  The resolved interpreter is reported on every `bash` result as `metadata.shell` and is readable
  from the toolkit; it is **never** written into the tool's name, description or schema, all of
  which stay byte-identical across ports and platforms. When nothing resolves **and `bash` is
  enabled**, construction fails naming every candidate tried — a missing shell is a configuration
  fact, and turn fourteen of a paid run is the expensive place to learn it. Disabling `bash` via
  `builtins.tools` is the supported way to run on a box with no interpreter.
- **`baseDir`** — what a **relative** path means, for `read`, `write`, `edit`, `glob`, `grep`
  (including their default `path`), **the file paths inside `apply_patch`'s patch text**, and as
  `bash`'s default `workdir`. Absolute paths are unaffected. Empty ⇒ the host process working
  directory, i.e. the behaviour before this section existed. The patch-text case is why this lives
  in the library: those paths are content, not arguments, so no host hook can reach them.
- **`confineToBaseDir`** (default **off**) — refuse any path whose **canonical** form is neither
  `baseDir` nor under it, as `ToolResult{isError:true}`. Canonical, not lexical: symlinks, Windows
  **directory junctions** (which need no privilege to create) and 8.3 short names are resolved on
  both sides, and a path that does not exist yet is canonicalised through its **deepest existing
  ancestor** with the tail re-attached — otherwise it is not a check for `write`. On Windows the
  reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`, with or without
  an extension) are refused outright: they satisfy a containment check and do not write into the
  directory. **This is a guarantee about path resolution in the file builtins, not a sandbox** — a
  command run by `bash` still reaches the whole filesystem (`cd ..`, `env -C`, an absolute path),
  which is a different problem and a different decision.

**Killing a command kills the job.** `bash` starts its command such that the command and everything
it starts can be stopped together — a new **process group** on POSIX, a **Job Object** (or
`taskkill /T /F`) on Windows — and a timeout or a cancellation stops that whole set: ask first
(SIGTERM), wait a fixed grace window of **2000 ms**, then insist (SIGKILL). **The window bounds how long the KILL
may take, not how long the CALLER waits**: a port waits for the job to be gone, up to the window,
and returns as soon as it is — sleeping through the window whether or not the job already died
turns a 1 s timeout into a 3 s call, which two ports did until it was measured. **The grace window
is also a POSIX effect.** Windows has no graceful termination for a console process, and asking anyway is
worse than not asking: `taskkill /T` without `/F` refuses every console process in the tree while
still being able to take the PARENT down, which reparents the grandchild and leaves it running. A
port therefore stops the job outright on Windows — one Job Object close, or one `taskkill /T /F`. Killing only the direct child leaves the real command running, reparented, still writing
to the workspace after the call has been reported as finished; that was the behaviour of every port
and is now the behaviour of none. Where a port must enumerate descendants instead of signalling a
group, it captures that enumeration **before** terminating the parent — after it, the children have
been reparented and are unreachable from its pid. The outcome is reported in `metadata`
(`timedOut`, `killedTree`); **`output` does not change**, so no conformance golden moves.

**`killGraceMs`** (builtin option, default **2000**) is the POSIX wait between SIGTERM and SIGKILL of
the group; a host with a tight cancel bar sets it lower (e.g. 100). It has no effect on Windows.

**Edit diffs.** `edit`, `write` and `apply_patch` results carry `metadata.files`, a list of
`{path, status: "added"|"modified"|"deleted", additions, deletions}` (identical across ports), and
`metadata.diff`, a unified diff with paths relative to `baseDir` when set (valid, not byte-identical
across ports). `output` does not change. The streaming `tool_result` event carries the result's
`metadata`.

Safety: `bash`, `write`, `edit`, `apply_patch` execute commands / mutate the filesystem. Command
output and `${ENV}`-expanded values are **never logged**; no secret value is written into any spec,
test, or example fixture. The global toggle is the supported off-switch for locked-down hosts.

---

## 4C. Host runtime additions (all eight ports)

Change `add-go-host-asks`. Shipped first in Go for go-agent-cli, now in all eight ports
(the ACP host hooks of 1.5h are Go only; task 2.6d). Absent options are byte-identical to today.

- **Concurrent `register`.** `Toolkit.register` is safe while a turn reads the
  toolkit (`tools`/`get`/`execute`) and while other `register` calls run. A tool
  registered mid-turn is offered from the next LLM call; a call already
  dispatched is unaffected.
- **Per-server MCP readiness.** `loadMcp(config, { waitFor?, onServer? })`:
  `onServer({ name, status, tools, error })` fires once per server the moment it
  is connected, failed or found disabled — never waiting for a slower server.
  Calls are serialized. The load still returns only after every server finishes;
  parent cancellation still aborts the load and closes every client, including
  ones whose tools were already handed out.
- **`waitFor` with the turn context.** `ClientOptions.waitForCtx(ctx, request)`
  receives the turn's cancellation context so a pending ask ends with the turn;
  it wins over `waitFor` when both are set.
- **Compaction notice.** `CompactorOptions.onCompact(ctx, { tokensBefore,
  tokensAfter, messagesBefore, messagesAfter, summarized, summary })` fires after
  each compaction (token counts from `countTokens`), never on a no-op; `folded` is the
  summarized messages verbatim. The compactor never summarizes the sole user prompt of a
  turn (one prompt then only tool traffic ⇒ `[system?, prompt, summary]`) and is a no-op
  when the result would not be smaller than the input.
- **Tool hints.** `Tool.hints = { readOnly, destructive, openWorld }` (nil =
  unknown; treat as mutating) is passed on `beforeTool` events as `hints`.
  Builtins: `read`, `grep`, `glob`, `question`, `todowrite` are read-only;
  `webfetch` is read-only and open-world; `write`, `edit`, `apply_patch` are
  destructive; `bash` is destructive and open-world. MCP tools map
  `readOnlyHint`/`destructiveHint`/`openWorldHint` with MCP's defaults (absent
  destructive and open-world ⇒ true); no annotations ⇒ nil. Hints are advisory and
  are not serialized into any adapter or wire output.
- **Opt-in coding builtins** (absent unless configured; the default ten are
  unchanged). `background` (a host-owned registry with `list`/`kill`/`closeAll`):
  `bash` gains `run_in_background` and returns a background id;
  `bash_output(id)` returns output produced since the last read plus
  `[status: running|killed|exited with code N]` (N is -1 when the shell was killed by a
  signal not sent by `kill_shell`; ports whose runtime reports 128+signal map 129..159 to -1);
  `kill_shell(id)` stops the
  process group (SIGTERM, `killGraceMs`, SIGKILL). `webSearch(ctx, query, limit)`
  adds `websearch` (numbered title/URL/snippet). `notebookEdit` adds
  `notebook_edit` (replace/insert/delete a cell by id or index; replacing a code
  cell clears its outputs). `McpSource.resourceTools()` returns
  `list_mcp_resources` / `read_mcp_resource` (read-only).
- **grep context.** `grep` takes `context`, `before`, `after`: match lines
  `path:N:text`, context lines `path-N-text`, `--` between groups that do not
  touch. Absent ⇒ output unchanged.
- **Truncation is reported in metadata.** A `read` window that stops before the
  end sets `truncated`, `totalLines`, `nextOffset`; a `grep` cut by `limit` sets
  `truncated`, `total`. The text output stays the pinned cross-port bytes.
- **Agents as tools under the parent's gates.** `agent.asTool(opts)` cancels the
  child when the calling turn is cancelled. `agent.asToolWith(toolContext ⇒ opts)`
  builds options per call; runtime `Options.waitFor` answers a child's
  suspension when no agent on its chain has its own `waitFor`; `Options.hooks`
  gate and observe the child's tool calls (a `Def.hooks` replaces them).
- **Call id on the tool context.** A tool run by the client loop gets `toolContext.callId`
  = the model's id for that call (empty outside the loop). A message's calls run
  concurrently, so this is how a tool tells its sibling calls apart.
- **API key by host (security).** `apiKey` set ⇒ only it. Else `apiKeyEnv` (an env var
  NAME) if set. Else ONLY the env var belonging to the `baseURL` host, over https:
  `api.openai.com` → `OPENAI_API_KEY`, `api.anthropic.com` → `ANTHROPIC_API_KEY`,
  `openrouter.ai` (and subdomains) → `OPENROUTER_API_KEY`. Any other host, or plain http,
  without `apiKey`/`apiKeyEnv` is an error. No cross-provider fallback. (Supersedes the env
  list in §8 in every port.)
- **`listModels(ctx, clientOptions)`** → `[{id, name?, contextLength?}]` sorted by id:
  openai style `GET {base}/models` (OpenRouter's `context_length` read when present),
  anthropic `GET {base}/v1/models` following `has_more`/`last_id`. Same key rules.
- **Permission gates use `beforeTool`, not a new option.** Allow = return
  nothing; deny = return an error `result` (the model sees it, the run
  continues); ask = return `pending(request)` (path B, §10), which `waitFor` /
  `waitForCtx` resolves. Rules and modes stay in the host.

### Prompt caching (change `add-prompt-cache`, all eight ports)

- `Usage` gains `cacheReadTokens` and `cacheWriteTokens` (anthropic
  `cache_read_input_tokens` / `cache_creation_input_tokens`; openai
  `prompt_tokens_details.cached_tokens`, read only). Existing counts are unchanged;
  under anthropic `promptTokens` excludes cached tokens, as the provider reports it.
  **Context size:** anthropic total input = `promptTokens + cacheReadTokens +
  cacheWriteTokens`; openai `promptTokens` already includes `cacheReadTokens`. A host that
  shows context usage from `promptTokens` alone under-reports a cached anthropic session.
- `ClientOptions.promptCache = { key?, longTTL? }`. Anthropic: `cache_control`
  `{type:"ephemeral"}` (plus `ttl:"1h"` with longTTL) on the last tool, on the system
  prompt (a string becomes one text block) and on the last content block of the latest
  message. OpenAI: `prompt_cache_key = key`. Gemini: nothing yet. Applied before
  `requestParams` and `bodyTransform`. The transcript is never mutated. Absent ⇒
  byte-identical.
- The engine adds no volatile data to the system prompt (host prompt + skills catalog
  only). A tool registered mid-session changes the tools array and so breaks the cached
  prefix; tool tiers with `tool_search` are the fix.
- **Tool tiers.** `ClientOptions.toolTiers = { core, deferred, budgetTokens?,
  contextWindow?, usageCount?, countTokens? }`. The tools array is the core tools sorted
  by name, then `tool_search` and `call_tool`. Every other tool is *listed* (`- name — first
  line`, cut to the longest valid UTF-8 prefix of at most 120 bytes plus `…`, inside `tool_search`'s description) or *deferred* (name only there). The plan is
  built on a toolkit's first request and then frozen; `resetToolTiers(tk)` rebuilds it (call
  at session start). A tool registered later is deferred, absent from the description, and
  found by search. Budget (`budgetTokens`, else 5% of `contextWindow`): while the core
  schemas plus the two meta tools exceed it, the least-used core tool moves to listed (ties:
  larger schema, then name), then the least-used listed tool to deferred.
  `tool_search {query, limit?}`: `select:a,b` for exact names, else keyword scoring (name
  match 3, description match 1; default 5 results); returns the definitions as JSON in the
  tool result (byte-identical to Go's `json.MarshalIndent(defs, "", "  ")`: keys sorted at every
  level, and `<` `>` `&` U+2028 U+2029 escaped as `\u003c` `\u003e` `\u0026` `\u2028` `\u2029`) — a message, never a change to the tools array. It is engine-internal and
  read-only (no `beforeTool`). Loaded tools are called by name, or as `call_tool {name,
  arguments}`, which the loop unwraps BEFORE hooks, so gates and hints see the real tool. Stream
  `tool_call`/`tool_result` events carry the real name and inner args, with `via: "call_tool"`,
  and the run result's `toolCalls` entry records the real name and inner args (after any
  `beforeTool` rewrite). Only the transcript keeps the `call_tool` wrapper.
- **Gemini** explicit `cachedContent`: not built (the Go client reaches Gemini only
  through its OpenAI-compatible endpoint; creating a cache needs the native API). Gemini's
  implicit prefix caching benefits from the stable prefix above.

## 5. Reference usage (pseudocode, identical shape in all 3 langs)

```
tk = createToolkit({ mcpConfig: "./mcp.json", skillsDir: "./skills" })

tools   = tk.toOpenAI()                  // or toAnthropic()/toGemini()
sysmsg  = tk.skillsPrompt()

# ... call your LLM with `tools` + `sysmsg` ...
# model returns tool_call { name, arguments }

res = tk.execute(name, arguments)
# feed res.output back to the model, loop.

tk.close()
```

---

## 6. Native / annotation tools (source: "native")

Turn a plain function into a `Tool`. Two ergonomic forms per language; both produce
the same uniform `Tool` (`source: "native"`).

- **JS/TS** — `defineTool({ name, description, inputSchema, run })` where `run(args, ctx)`
  returns a string or `ToolResult`.
- **Python** — `define_tool(fn, name=..., description=..., input_schema=...)`, usable
  directly or as a decorator; the input schema is **inferred** from type hints + the
  docstring (first line = description). Explicit `name`/`description`/`input_schema`
  override inference.
- **Go** — `NativeTool(name, description, inputSchema, func(ctx, args) (string, error))`,
  plus `NativeToolReflect[T](name, desc, func(ctx, T) (string,error))` that derives the
  schema from the struct `T` via `json`/`jsonschema` tags.

Rules:
- A `run` that returns a plain string ⇒ `ToolResult{output: <string>, isError:false}`.
- A thrown error / returned error ⇒ `ToolResult{isError:true, output: <message>}`.
- Schema inference (Python type hints / Go struct tags): `str→string`, `int/float→number`,
  `bool→boolean`, `list→array`, `dict→object`; required = params without defaults.
  When inference is impossible, require an explicit `input_schema`.

Pass native tools to the toolkit via `extraTools` (they are just `Tool`s), or register
them with `tk.register(tool)`.

---

## 7. HTTP / REST tools (source: "http")

Declare a remote endpoint as a tool. The library performs the request and returns the
response body text.

```
httpTool({
  name, description,
  method,                       // "GET" | "POST" | ...
  url,                          // may contain {placeholders} filled from args
  headers?,                     // static headers; ${ENV_VAR} expands from process env
  query?,                       // arg names sent as querystring
  body?,                        // "json" (default) | "form" | "raw"; remaining args become the body
  inputSchema,                  // JSON-Schema for the args the model supplies
  timeout?,                     // ms, default 30000
  resultMode?,                  // "text" (default) | "json" | "status+text"
})
```

Behaviour:
- URL `{name}` placeholders are substituted from matching args (and removed from the body).
- `headers` values support `${ENV}` expansion so secrets are read from the environment,
  never hardcoded. Never log header values.
- Non-2xx ⇒ `ToolResult{isError:true, output:"HTTP <status>: <body>"}`.
- 2xx ⇒ `ToolResult{output:<body text>, isError:false, metadata:{status}}`.

**OpenAPI import (best-effort):** `httpToolsFromOpenAPI(specUrlOrPath, { baseUrl?, headers? })`
returns one `httpTool` per operation (operationId = tool name, parameters/requestBody →
inputSchema). The single-endpoint `httpTool` is the required core; OpenAPI import may
land as a follow-up.

---

## 7A. A2A agents — outbound (source: "a2a")

Call remote **A2A agents** and expose their skills as tools. A genuine, minimal **subset of real A2A**
(JSON-RPC 2.0; verified against the `a2a-python` SDK): the Agent Card lives at
`/.well-known/agent-card.json`, the wire is JSON-RPC over one HTTP POST, and we use the
**submit→poll** methods `SendMessage` + `GetTask`. No streaming / push / gRPC / auth in core.

```
agent({ card, headers?, timeout?, pollEvery? }) -> Agent   // card = Agent Card URL
createToolkit({ agents: [a1, a2] })                        // array of Agent objects (like extraTools)
toolkit.addAgent(agentOrCardUrl, opts?)                    // async, runtime add (register()s the tools)
// config-file `agents` block (mirrors mcpServers): { "<id>": { card, headers?, timeout?, pollEvery?, enabled?/disabled? } }
```
Defaults: `timeout` 300000ms, `pollEvery` 1000ms. `headers` support `${ENV}` expansion, never logged.
`enabled`/`disabled` use MCP `isEnabled` precedence. The config key is only an identifier — the tool
prefix comes from the fetched card's `name`.

**Resolve** = `GET <card>` → `AgentCard { name, description, version, protocolVersion,
capabilities:{streaming,pushNotifications}, defaultInputModes, defaultOutputModes,
skills:[{id,name,description,tags?,examples?}], url }`. For each skill emit a Tool: name =
`sanitize(card.name) + "_" + sanitize(skill.id ?? skill.name)`, `source:"a2a"`, inputSchema
`{type:"object", properties:{task:{type:"string"}}, required:["task"]}` (JSON-RPC endpoint = `card.url`,
fallback = card URL origin). A failing agent is isolated (logged, no tools), never fatal — like MCP.

**execute(args, ctx)** — one **`SendMessage`** then poll **`GetTask`**:
```
POST card.url  {"jsonrpc":"2.0","id":<uuid>,"method":"SendMessage",
  "params":{"message":{"role":"user","messageId":<uuid>,"parts":[{"kind":"text","text":<task>}]},
            "configuration":{"blocking":false}}}                     → result Task {id, status:{state}}
POST card.url  {"jsonrpc":"2.0","id":<uuid>,"method":"GetTask","params":{"id":<taskId>}}  (every pollEvery)
```
Poll loop: check abort → check timeout → sleep(pollEvery) → check abort → `GetTask`, until a terminal
state. **TaskState**: `submitted|working|completed|failed|canceled` (terminal = completed/failed/canceled).
Map: `completed` ⇒ `ToolResult{isError:false, output:` all `kind:"text"` parts across `artifacts[].parts[]`
joined by `"\n"` (fallback: last `role:"agent"` history message text) `}`; `failed`/`canceled` ⇒
`isError:true, "A2A task <id> <state>[: <status.message text>]"`; timeout ⇒
`isError:true, "A2A task <id> timed out after <ms>ms (state=<state>)"`; `ctx` abort ⇒ `"A2A task <id> canceled"` with
`metadata.state == "canceled"`, **wherever the abort is observed** — between polls, mid-`SendMessage`,
or mid-`GetTask`. Every error and exit path re-checks the abort signal **before** reporting a
transport error, so a cancellation that lands while a request is in flight is still a cancel and
never leaks the transport's own wording (an `InterruptedException`, a `context canceled`). `metadata` on every result = `{agent, taskId, state, polls, ms}`.
Reuses httpTool's `${ENV}` header expansion + timeout + non-2xx mapping. Method names are the literal
strings `SendMessage`/`GetTask`.

---

## 7B. A2A agents — inbound (`serve`)

Expose a toolkit as an A2A agent so real A2A peers can call it. `serve` is generic (protocol-neutral);
**A2A is an opt-in profile** via the `a2a` option (or a top-level `a2a` config block — a reserved key,
§2). No streaming / push / auth in core.

```
toolkit.serve(addr, { client, a2a?, onTask? }) -> ServeHandle { url, stop() }   // close() aliases stop()
A2AConfig = { name?, description?, version?, provider?:{organization,url}, skills?: string[], store? }
```
When `a2a` is absent, no A2A routes mount (every request 404s). When present, mount:

- **`GET /.well-known/agent-card.json`** → an Agent Card:
  ```json
  { "name":"...", "description":"", "version":"0.1.0", "protocolVersion":"0.3.0",
    "capabilities":{"streaming":false,"pushNotifications":false},
    "defaultInputModes":["text"], "defaultOutputModes":["text"],
    "skills":[{"id":"<skill>","name":"<skill>","description":"<SKILL.md desc>"}], "url":"<base>/" }
  ```
  `skills[]` come from the toolkit's SkillSource (`id=name=`SKILL.md name), filtered to `a2a.skills`
  if given — **never raw tools**. `provider` included only when configured. Defaults when omitted:
  `name:"toolnexus-agent"`, `description:""`, `version:"0.1.0"`, `protocolVersion:"0.3.0"`,
  `capabilities.streaming:false`. `url` = base + `/` (the JSON-RPC POST endpoint).
- **`POST /`** JSON-RPC 2.0 (`{jsonrpc:"2.0", id, method, params}`):
  - **`SendMessage`** (`params.message.parts[].text` = the task) → create Task `{id:<uuid>,
    status:{state:"submitted"}}`, `save` to the store, **return it immediately**, and run fulfilment
    **async**: save `working` → `client.run(<task text>, {toolkit})` → on success save `completed` with
    `artifacts:[{artifactId:<uuid>, parts:[{kind:"text", text: runResult.text}]}]`; on throw save
    `failed` with `status.message={role:"agent", parts:[{kind:"text", text:<error>}]}`. A fulfilment
    error never crashes the server.
  - **`GetTask`** (`params.id`) → the current Task; unknown id → JSON-RPC `error {code:-32001}`.
  - Unknown method → `-32601`; parse error → `-32700`.
- **`onTask({ id, skill?, task, result?, state })`** fires on a terminal state with the `RunResult`
  telemetry (tokens, tool count, turns).

**TaskStore** (pluggable persistence): `get(id) -> Task|undefined`, `save(task)`. `resolveStore(store?)`:
`undefined`|`"memory"` ⇒ in-memory (default); `"file:<dir>"` ⇒ file store (one `<id>.json` per task);
an object ⇒ used as-is. All Task reads/writes go through the store.

---

## 7C. MCP server — inbound (`serve` MCP profile)

> **Target contract (change `upgrade-mcp-2026-07-28`, ports pending):** the server speaks **`2026-07-28`
> only** over Streamable HTTP. Until a port ships it, that port serves the pre-change profile in §7C.F.
> **BREAKING when shipped:** old-era MCP clients (`initialize`) can no longer call `serve /mcp`.

Expose a toolkit as an MCP server (the gateway role is unchanged — every source's unified tools, dispatched
straight to `Tool.execute`, no client loop). **HTTP only** (`POST /mcp`, stateless, no per-client session
state); **no stdio transport**. `MCPServeConfig = { name?, version?, tools?, auth? }` (`auth` per §2A.2).

- **Header validation, in this order** (any failure ⇒ HTTP 400 + JSON-RPC error; checked before auth):
  1. `MCP-Protocol-Version` header missing ⇒ `-32020` `Header mismatch: MCP-Protocol-Version header missing`.
  2. `Mcp-Method` ≠ body `method` ⇒ `-32020`.
  3. For `tools/call` / `prompts/get` (`name`) and `resources/read` (`uri`): `Mcp-Name` (base64 sentinel
     `=?base64?...?=` decoded) ≠ body value ⇒ `-32020`.
  4. Header version ≠ `_meta["io.modelcontextprotocol/protocolVersion"]` ⇒ `-32020` (mismatch wins over
     support, design decision 8).
  5. Version ≠ `2026-07-28` ⇒ `-32022` `Unsupported protocol version`, `data: {supported:["2026-07-28"], requested}`.
  Unknown method ⇒ HTTP 404 + `-32601`; parse error ⇒ `-32700`; notifications ⇒ 202.
- **Only `POST /mcp` is served.** The profile is stateless and offers no server-initiated SSE stream, so any
  other method on `/mcp` (notably `GET`) ⇒ HTTP **405** with `Allow: POST`, answered at once — never a held-open
  stream. This holds for the pre-change profile (§7C.F) too. Pinned by `conformance/serve_mcp/cases.json`, replayed
  by all eight ports.
- **Every result** carries `resultType` (`"complete"` unless MRTR) and `_meta["io.modelcontextprotocol/serverInfo"]
  = {name, version}` (defaults `toolnexus` / `0.1.0`).
- **`server/discover`** ⇒ `{resultType, supportedVersions:["2026-07-28"], capabilities:{tools:{}, resources:{},
  extensions:{"io.modelcontextprotocol/skills":{}}}, _meta, ttlMs:3600000, cacheScope:"public"}`.
- **`tools/list`** ⇒ tools in deterministic order (by name, code point), `name` verbatim, `ttlMs:60000`,
  `cacheScope:"public"`; `mcp.tools` filtering as in §7C.F.
- **`tools/call`** ⇒ `Tool.execute`; `ToolResult` → `CallToolResult` mapping and throw ⇒ `isError:true` as in §7C.F.
  Unknown tool ⇒ `-32602` `Unknown tool: <name>`. A tool suspension (§10 `Pending` of kind `input`) is returned as
  `resultType:"input_required"` with `inputRequests` (form `elicitation/create`) and an opaque `requestState`;
  the retried call carries `inputResponses`.
- **Skills extension** (§2.7): `skills/list`, `skills/get`, `resources/read` for `skill://` URIs publish the
  toolkit's skills; URI containment rejects with `-32602`.
- **Auth**: §2A.2.

### 7C.F Pre-change profile (frozen, until each port ships the above)

Expose a toolkit **as an MCP server** so any MCP client (Claude Desktop, an IDE, another agent) can
call its tools — the inbound mirror of §7B. Where A2A advertises **skills** and fulfils a Task through
the whole client loop, MCP advertises the toolkit's **unified tools** (every source — mcp · skill ·
native · http · builtin · a2a) and dispatches each `tools/call` straight to `Tool.execute`. The calling
MCP client *is* the LLM host, so there is **no `client`, no Task, and no TaskStore**. This turns
toolnexus into a **universal MCP gateway**: aggregate N servers + skills + your own tools behind one
toolkit, then re-expose the union as one MCP server. **Opt-in** via the `mcp` profile (or a top-level
`mcpServer` config block — a reserved key, §2, singular, distinct from the client-side `mcpServers`).
Built on each port's existing MCP SDK **in server mode** (no new dependency). Transport is
**streamable-HTTP** (a networked MCP server); stdio is intentionally out of scope.

```
MCPServeConfig = { name?, version?, tools?: string[] }        // name default "toolnexus", version "0.1.0"
OnCall = ({ name, source, ms, isError }) => void              // fires per inbound tools/call

// streamable-HTTP — co-mounted at POST /mcp on the serve() server, beside the A2A routes:
toolkit.serve(addr, { mcp?, onCall?, ...a2a })  -> ServeHandle { url, stop() }
```

- **`initialize`** advertises `serverInfo:{name, version}` from the profile (defaults `name:"toolnexus"`,
  `version:"0.1.0"`) and `capabilities.tools`.
- **`tools/list`** → one entry per exposed tool: `{ name, description, inputSchema }`, where `name` is
  the toolkit `Tool.name` used **verbatim** (plus `outputSchema` when the tool sets one) (already sanitized at registration, §0.2 — *not*
  re-sanitized, unlike §7A/§7B skill ids) and `inputSchema` is the tool's `parameters` (JSON Schema).
  When `mcp.tools` is set, the list is filtered to exactly those names; **unknown names are ignored**
  (never an error). Omit `mcp.tools` ⇒ all toolkit tools.
- **`tools/call`** (`{ name, arguments }`) → `Tool.execute(arguments, ctx)`; map the `ToolResult` to a
  `CallToolResult`: `output` → a `{type:"text", text}` content part (or the JSON of `structured` when
  `output` is empty), `structured` → `structuredContent`, `meta` → `_meta` (both omitted when absent), followed by one MCP content
  block per non-text `ToolResult.parts` entry in order (`image`→image, `audio`→audio, `file` with
  `data`→embedded resource, `file` with `url`→`resource_link`); `isError` propagates. An
  `execute` throw becomes `isError:true` with the error text — **never crashes the server**. An unknown
  tool name → the SDK's standard error (`InvalidParams`/`-32602`). `metadata` is not on the MCP wire
  (surfaced via `onCall` only). `ctx` carries the request's cancellation signal.
- **`mcp` absent** ⇒ no MCP surface (`serve` mounts no `/mcp`; an MCP-only `serve` 404s all other paths).
- **Transport**: streamable-HTTP via the `/mcp` endpoint on `serve(addr, …)` (stateless — a fresh
  server+transport per request). Hermetic tests connect the port's own MCP **client** to the served
  toolkit (in-memory/linked transport where the SDK offers one, else an ephemeral HTTP port) and assert
  `tools/list`/`tools/call` round-trips.

Deferred (forward-compatible): a **stdio** transport (for local clients like Claude Desktop), MCP
resources / prompts / sampling / completion (skills already reach clients via the `skill` tool), auth
in core, and the Go CLI `serve --mcp` subcommand.

### 7C.1 Embeddable MCP handler (`mcpHandler`) — ADR 0039

A plain, embeddable streamable-HTTP MCP server with **generic** per-request hooks, for a host to mount
on its own router behind its own TLS/CORS/OAuth. It has **no** tenant, user, role or storage concept:
the host decides those inside the hooks. `serve(addr, {mcp})` above is unchanged. All types are
toolnexus's own (never an SDK type), so every port can implement it on its own SDK or by hand.

```
toolkit.mcpHandler(cfg) -> Handler            // the port's native HTTP handler + notifyToolsChanged()
cfg = {
  name?, title?, version?, instructions?,     // static serverInfo (defaults "toolnexus" / "0.1.0"; title omitted when empty)
  serverInfo?(ctx) -> {name, title?, version, instructions}   // resolved at initialize; wins over the static fields
  protocolVersions?: string[]                 // accepted versions, newest first; default ["2025-06-18"];
                                              // entries the port does not implement are dropped
  authenticate?(request) -> identity | error  // every HTTP request, before JSON-RPC parsing
  wwwAuthenticate?(request, error) -> string  // header on the 401
  listTools?(ctx) -> Tool[]                   // per request; nil ⇒ the toolkit's tools
  beforeCall?(ctx, tool, rawArgs) -> {kind: allow|deny|confirm, message?, result?: ToolResult}
  confirmTimeout?,                            // elicitation round-trip bound, default 5 min
  onCall?({name, source, ms, isError, err, resultBytes, decision, identity, sessionId})
  listResources?(ctx) -> Resource[], readResource?(ctx, uri) -> ResourceContent[]
  listPrompts?(ctx) -> Prompt[], getPrompt?(ctx, name, args) -> {description?, messages:[{role, text}]}
  sessionIds?: { generate(ctx), validate(ctx, id) -> bool, terminate(ctx, id) }   // default in-memory
  stateless?: bool                            // no Mcp-Session-Id checked
  statelessSessionId?: string                 // stateless only: echoed as Mcp-Session-Id on initialize, never validated
}
identityFrom(ctx), requestFrom(ctx), mcpSessionIdFrom(ctx), mcpRequestMetaFrom(ctx)  // params._meta
Tool.annotations? = { title?, readOnlyHint?, destructiveHint?, idempotentHint?, openWorldHint? }
```

- **Versions**: a port implements `2025-06-18` and `2025-11-25`, and accepts only what
  `protocolVersions` lists of those. `2025-11-25` differs on the server side only by optional fields
  plus one rule a port MUST apply for a request carrying `MCP-Protocol-Version: 2025-11-25`: invalid
  tool arguments are an `isError` tool result, not `-32602`. `2025-03-26` is **not** accepted (it
  permits JSON-RPC batches, which this surface rejects). `2026-07-28` is implemented as an **opt-in**
  stateless wire (§7C.2) and is never a default; `initialize` never negotiates it (a legacy client
  asking for it gets the newest legacy version listed).
- **`_meta`**: a request's `params._meta` is exposed to every hook and tool via `mcpRequestMetaFrom(ctx)`;
  `ToolResult.meta` leaves as the result's `_meta`.
- **Transport**: `POST` JSON-RPC ⇒ `application/json`, or
  `text/event-stream` when a server→client request is sent first; notifications and client responses
  ⇒ `202`; `GET` with `Accept: text/event-stream` ⇒ a stream for server notifications, else `405`;
  `DELETE` ⇒ terminate the session. `initialize` echoes the client's protocol version when supported,
  else the newest supported, and returns `Mcp-Session-Id` (stateful). A non-initialize request without
  a session ⇒ `400`; an id `validate` rejects ⇒ `404`; an unsupported `MCP-Protocol-Version` header ⇒
  `400`; a JSON array body (batch) ⇒ JSON-RPC `-32600`; a non-JSON content type ⇒ `415`.
- **Auth**: `authenticate` error ⇒ HTTP `401` with `WWW-Authenticate` from `wwwAuthenticate` when it
  returns non-empty. The identity is opaque and reaches every hook and tool through the call context.
- **Tools**: `tools/list` and the `tools/call` lookup both use `listTools(ctx)`; a name outside it ⇒
  JSON-RPC `-32602` "tool not found: <name>", and the tool is **never executed**. Tools need not be
  registered in the toolkit. `capabilities.tools.listChanged` is `true`; `notifyToolsChanged()` sends
  `notifications/tools/list_changed` on every open GET stream. Wire entry: `{name, description,
  inputSchema, annotations?}` — `annotations` verbatim from `Tool.annotations`, else derived from
  `Tool.hints` (`readOnlyHint`/`destructiveHint`/`openWorldHint`), else omitted. Results map exactly as §7C.
- **Gate**: `allow` (also the zero value) runs the tool. `deny` returns `result` when set, else an
  `isError` result with `message` (default "denied"); a `beforeCall` error is a `deny` with its text.
  `confirm`: when the session's client declared `capabilities.elicitation` at initialize, send
  `elicitation/create` `{message, requestedSchema:{type:object, properties:{confirm:{type:boolean}}}}` on
  the same POST's event stream and wait (≤ `confirmTimeout`); `accept` (with `confirm` not `false`) ⇒ run,
  anything else ⇒ `isError` "declined"; a failure/timeout ⇒ `isError` "confirmation failed: …". When the
  client cannot elicit (or `stateless`), return `result` when set, else `isError` "confirmation required:
  <message>". Any nonce/re-call flow is the host's, built from `result` + its own `beforeCall`.
- **onCall** fires once per `tools/call` (also for deny/confirm outcomes); its throws are isolated.
- **Resources/prompts**: a nil `listResources`/`listPrompts` ⇒ the capability is not advertised and the
  methods answer `-32601`.
- **Sessions**: client capabilities are cached per process on the instance that saw `initialize`, and
  an elicitation answer is delivered only to the instance holding the waiting call — a multi-instance
  host needs sticky routing for confirms. The session *store* is always the host's.

Left to the host: identity/tenant/role mapping, OAuth and RFC 9728 metadata, CORS, TLS, rate limits,
what backs `sessionIds`, branding values.

### 7C.2 MCP 2026-07-28 on `mcpHandler` (opt-in) — ADR 0040

The server half of change `upgrade-mcp-2026-07-28` (client: §2, §2A.1). Enabled by listing
`"2026-07-28"` in `protocolVersions`; absent ⇒ the handler is byte-identical to §7C.1 (and a 2026
client's `server/discover` gets the legacy `400`, which is the client's §2.2a fallback trigger).
The wire is **stateless**: no `initialize`, no `Mcp-Session-Id`, no server→client request, no GET
stream. Every §7C.1 hook keeps its meaning; nothing about tenants, users or storage is added.

```
cfg.protocolVersions: ["2026-07-28"]                 // 2026 only
cfg.protocolVersions: ["2026-07-28", "2025-06-18"]   // both wires on one mount
cfg.listSkills?(ctx) -> Skill[]                      // SEP-2640 skills extension; nil ⇒ not advertised
Skill = { name, frontmatter?: {..}, files: [{path, text}] }   // files include "SKILL.md"; paths relative, "/"-separated
loadMcpSkills(dir) -> Skill[]                        // helper: **/SKILL.md under dir
MCPServerAuth { issuer, audience?, resourcePath? ("/mcp"), scopes?: {"*": [..], <tool>: [..]}, verify?(ctx, token, audience) -> Principal, httpClient? }
  .authenticate(request)  -> Principal | MCPAuthError   // plug into cfg.authenticate
  .metadata()             -> HTTP handler for the RFC 9728 document
Principal = { subject, scopes, claims }              // what identityFrom(ctx) returns under MCPServerAuth
MCPAuthError = { status (401|403), challenge, reason } // any authenticate hook may return it
// NOT library surface: the dev authorization server below is test/interop tooling in every port
```

**Routing (pinned).** With 2026-07-28 the only accepted version, every POST is a 2026 request
(including `initialize`, which then fails header validation) and GET/DELETE ⇒ `405` (`Allow: POST`).
With legacy versions also listed, a POST is a 2026 request iff its method is not `initialize`, its
`MCP-Protocol-Version` header is absent or not a listed legacy version, and (the method is
`server/discover`, or an `Mcp-Method` header is present, or `params._meta` carries
`io.modelcontextprotocol/protocolVersion`); everything else is served by §7C.1 unchanged. The header
alone never selects the 2026 wire (issue #150): a real 2026 client always sends `Mcp-Method`, so a request
with `MCP-Protocol-Version: 2026-07-28` and neither marker is a legacy request, and the §7C.1 wire accepts
`2026-07-28` in that header whenever it is listed. `initialize` never answers `2026-07-28`, which has no
`initialize`: it negotiates among the listed legacy versions only (newest listed when the requested one is
not among them), and a client that wants 2026 uses `server/discover`. Content type
(`415`) and body size (`413`) are checked as in §7C.1; on a 2026-only handler a JSON array body ⇒
`400` `-32600` "batch requests are not supported", an unparsable body ⇒ `400` `-32700` "Parse error".

**Order:** notification (no `id`) ⇒ `202` · header validation · `authenticate` · dispatch.

**Header validation** (HTTP `400`, JSON-RPC error, before auth), in this order:
1. `MCP-Protocol-Version` missing ⇒ `-32020` `Header mismatch: MCP-Protocol-Version header missing`.
2. `Mcp-Method` ≠ body method ⇒ `-32020` `Header mismatch: Mcp-Method header value '<h>' does not match body value '<b>'`.
3. `tools/call`, `prompts/get` (`params.name`), `resources/read` (`params.uri`): `Mcp-Name` (the
   `=?base64?<std-base64>?=` sentinel decoded) ≠ body value, or the header is absent or its sentinel does not
   decode (both reported as `''`, and a mismatch even when the body value is `''`) ⇒ `-32020`
   `Header mismatch: Mcp-Name header value '<h>' does not match body value '<b>'`.
4. header version ≠ `params._meta["io.modelcontextprotocol/protocolVersion"]` (absent ⇒ `''`) ⇒ `-32020`
   `Header mismatch: MCP-Protocol-Version header value '<h>' does not match _meta value '<m>'`.
5. version ≠ `2026-07-28` ⇒ `-32022` `Unsupported protocol version`, `data: {supported: ["2026-07-28"], requested: <m>}`.

**Results.** Every result carries `resultType` (`"complete"`, or `"input_required"` for MRTR) and
`_meta["io.modelcontextprotocol/serverInfo"] = {name, title?, version}` (from `serverInfo(ctx)` / the
static fields, defaults `toolnexus` / `0.1.0`), merged into any `_meta` the result already has
(`ToolResult.meta` keys first, the serverInfo key set last). JSON-RPC errors carry no `_meta`.
Unknown method ⇒ HTTP `404` `-32601` `Method not found: <method>`; other errors are HTTP `200`.
`cacheScope` is `"private"` when `authenticate` is configured, else `"public"` (except discover).

| method | result (besides `resultType` + `_meta`) |
|---|---|
| `server/discover` | `supportedVersions: ["2026-07-28"]`, `capabilities: {tools:{}, resources:{}` iff `listResources` or `listSkills`, `prompts:{}` iff `listPrompts`, `extensions: {"io.modelcontextprotocol/skills": {}}` iff `listSkills}`, `instructions` when non-empty, `ttlMs: 3600000`, `cacheScope: "public"` |
| `ping` | — |
| `tools/list` | `tools` = `listTools(ctx)` (else the toolkit's) **sorted by name (code point)**, each entry exactly §7C.1's wire entry; `ttlMs: 60000`, `cacheScope` |
| `tools/call` | below |
| `skills/list` | `skills: [{uri: "skill://<name>/SKILL.md", frontmatter}]` sorted by name; `ttlMs: 60000`, `cacheScope` |
| `skills/get {uri}` | `skill: {uri, frontmatter, resources: [{uri: "skill://<name>/<path>", digest: "sha256:<hex of the UTF-8 text>", size: <UTF-8 byte length>}]}` (files sorted by path); bad URI ⇒ `-32602` `Invalid skill URI: <why>`; unknown ⇒ `-32602` `Unknown skill: <uri>` |
| `resources/read {uri}` | `skill://` URI with `listSkills` set: `contents: [{uri, mimeType: "text/markdown" for .md else "text/plain", text}]`, `ttlMs: 60000`, `cacheScope`; bad URI ⇒ `-32602` `Invalid resource URI: <why>`; unknown ⇒ `-32602` `Resource not found: <uri>`. Any other URI ⇒ `readResource` as §7C.1 (error `-32002`) |
| `resources/list`, `prompts/list`, `prompts/get` | §7C.1's payload |

Frontmatter defaults to `{name}`; `loadMcpSkills` sets `{name, description}` (§3 parsing, trimmed
strings), walks `**/SKILL.md` without following symlinks, skips a skill whose frontmatter has no
`name`, and includes every regular file under the skill directory that is valid UTF-8 (binary files are
skipped: the wire is text). **URI containment** (§2.7): strip `skill://`, percent-decode once, then
reject a leftover `%`, `\` or NUL (`skill URI has encoded, backslash or NUL characters`), fewer than two
`/`-segments (`skill URI needs skill://<name>/<path>`), or any empty / `.` / `..` / `:`-containing
segment (`skill URI path escapes the skill (empty, '.', '..' or ':' segment)`); not `skill://` ⇒ `not a
skill:// URI`; a decode failure ⇒ `bad percent-encoding`.

**`tools/call`.** Lookup as §7C.1 (`listTools`); unknown ⇒ `-32602` `Unknown tool: <name>`. Arguments
that are present and not an object ⇒ `isError` result `invalid arguments: must be an object` (the
2025-11-25 rule). Results map exactly as §7C (text / structured / parts / `isError` / `meta`).
`beforeCall` runs on every round: `deny` as §7C.1. **MRTR replaces elicitation:**

- `requestState` is `base64url-nopad(compact JSON {"tool":"<name>"[, "confirmed":true]})` — exactly those
  keys in that order. It is **not** integrity-protected (a client may equally answer "accept"); a
  `requestState` that does not decode or names another tool is ignored. `beforeCall` still runs on a
  retry, so a forged state never bypasses `deny`.
- `confirm`: when the state says `confirmed`, the tool runs. Else, when the request has a valid state
  and `inputResponses.confirm`: `action` ≠ `accept`, or `content.confirm === false` ⇒ `isError`
  `declined`; otherwise the tool runs (the confirm round is consumed: it is not passed on as an
  answer). Else, when `params._meta["io.modelcontextprotocol/clientCapabilities"]` has `elicitation`:
  answer `input_required` with `inputRequests: {"confirm": {method: "elicitation/create", params:
  {mode: "form", message: <message or "Confirm this action?">, requestedSchema: {type: "object",
  properties: {confirm: {type: "boolean", title: "Confirm", description: <message>}}}}}}` and
  `requestState` for `{tool}`. Else the §7C.1 no-elicitation result (`result`, or `confirmation
  required: <message>`).
- **Tool suspension (§10).** When the request has a valid state and `inputResponses` holds exactly one
  entry `<key>: {action, content?}`, the tool's context carries `Answer{id: <key>, ok: action ==
  "accept", data: content, reason: (ok ? none : action == "decline" ? "declined" : "cancelled")}`.
  When `execute` returns a pending `Request` (no error), the result is `input_required` with
  `inputRequests: {<request.id>: …}` and `requestState` for `{tool, confirmed?}` (confirmed carried
  over from a valid state for the same tool only): `kind:"authorization"` with a `url` ⇒ `{method:"elicitation/create", params:{mode:"url",
  message: prompt, url, elicitationId: id}}`; any other kind ⇒ `{method:"elicitation/create",
  params:{mode:"form", message: prompt, requestedSchema: request.data.schema or {type:"object",
  properties:{}}}}`. The tool MUST be idempotent (§10): the retry re-executes it.
- `onCall` fires once per round (an `input_required` round reports `isError:false` and its decision).

**Auth (`MCPServerAuth`, §2A.2).** `authenticate(request)`: no `Authorization: Bearer <t>` ⇒ `401`;
`verify` (default: RS256 JWT, key by `kid` from the issuer's `jwks_uri` discovered in §2A.1 step 3
order with metadata `issuer` equal to the issuer, unknown `kid` refetches at most every 30 s; checks
signature, `iss`, `aud` (string or array) = audience, `exp` > now) fails ⇒ `401` with `,
error="invalid_token"`; a missing scope ⇒ `403` with the **full** needed set and `,
error="insufficient_scope"`. Needed = `scopes["*"]` plus, when the `Mcp-Method` header is `tools/call`,
`scopes[<decoded Mcp-Name>]` (de-duplicated, order kept) — so per-tool scopes apply on the 2026 wire;
older wires check `scopes["*"]` only. Challenge: `Bearer resource_metadata="<metadata URL>"` then `,
scope="<needed joined by space>"` when non-empty, then the error. Audience = `audience`, else
`<scheme>://<Host><resourcePath>` of the request; metadata URL = origin of `audience` +
`/.well-known/oauth-protected-resource` + its path, else `<scheme>://<Host>/.well-known/oauth-protected-resource<resourcePath>`.
The returned `Principal` is the identity (`identityFrom(ctx)`). The handler answers any
`MCPAuthError` (both wires) with its status, `WWW-Authenticate` = a non-empty `wwwAuthenticate` hook
result else the error's challenge, `Content-Type: application/json` and body `{"error":"unauthorized"}`;
other `authenticate` errors keep §7C.1's plain `401`. The token and the failure reason never appear on
the wire. `metadata()` answers `GET /.well-known/oauth-protected-resource` and
`…/oauth-protected-resource<resourcePath>` with `{resource: <audience>, authorization_servers:
[issuer], scopes_supported: scopes["*"] or [], bearer_methods_supported: ["header"]}`; anything else `404`.

**Dev authorization server — test and interop tooling, NOT library surface.** No port exports it: each
keeps it in its test tree (Go: `internal/devauth`, used by the tests and `internal/interop/mcp2026server`),
and a host brings its own authorization server, which `MCPServerAuth` verifies. Every port's tests use one
that behaves as follows (never production): plain
HTTP on `127.0.0.1:<random>`, issuer `http://127.0.0.1:<port>` (clients need `auth.allowHttp`);
`/.well-known/oauth-authorization-server` (code flow, PKCE `S256` only, `authorization_response_iss_parameter_supported:
true`, `client_id_metadata_document_supported: !noCimd`), `/jwks` (one RSA key, `kid:"dev"`),
`/authorize` (auto-approves as `dev-user`; pre-registered `clients` with exact redirect match, loopback
redirects match on any port; an `http(s)://` client_id is fetched as a Client ID Metadata Document whose
`client_id` must equal the URL and `client_name` be non-empty; an unknown client or redirect ⇒ `400`,
never a redirect; missing `resource` ⇒ `error=invalid_target`), `/token` (code single-use + PKCE +
client/redirect/resource match; refresh rotation; `rejectRefreshResource` ⇒ `invalid_target` when a
refresh carries `resource`; `secrets` for confidential clients via basic or post). Access tokens are
RS256 JWTs `{iss, sub:"dev-user", aud:<resource>, scope, client_id, jti, iat, exp}`. **No dynamic
client registration.**

Conformance: `conformance/mcp_handler/cases.json` scenarios `mcp2026_*`; interop: `interop/mcp2026/matrix.sh` (8 clients × 8 servers)
(the Go 2026 client of change `upgrade-mcp-2026-07-28` against this server).

---

## 7D. Sub-agents & agent runtime (source: "agent")

One axiom completes §7A/§7B's symmetry **locally**: **an Agent is a Tool** — (system
prompt × a filtered toolkit view × the §8 loop), invocable as `{ name, description:
does, inputSchema:{prompt}, execute: run its loop, return ONLY its final text +
metadata {agent, turns, totalTokens} }`. The classic API is untouched; everything here
is additive. Reference evidence: six-port spike, 276/276 transition-trace checks
(`docs/references/agent-fundamentals-audit-2026-07-17.md`).

### Handle state machine (SPEC pins transitions, never scheduling)

```
states:  idle → running → (idle | suspended | closed)
         suspended → running  ONLY via the Answer to its pending Request
Handle = { id, def, state, inbox, budget, children }   // inbox = AGENT STATE, never a runtime/language mailbox
```
Ids are deterministic and parent-scoped (`root/coordinator.1/explore.2`) — never random.
Scheduling, thread placement, and concurrency level are unobservable; conformance =
identical per-handle transition traces against the shared `examples/subagent-*` fixtures
on a **virtual clock**.

### Six host verbs (+ read-only `list`/`inspect` views)

| verb | contract |
|---|---|
| `spawn(parent, def, budget?)` | new child handle; deterministic id; budget carve `min(own, parent remaining)`; caps (`maxChildren`/`maxDepth`) checked here; handle returned to the spawner ALONE (handles are capabilities: post/wake what you hold, wait only what you spawned) |
| `post(h, item)` | append to inbox; NO transition; bounded inbox — at cap, reject synchronously to the sender (loud, never silent); after close ⇒ error result |
| `wake(h, prompt?)` | `idle→running`; turn input = drain(inbox); **admission is atomic with the verb** (check + slot take + state flip as one step); over `maxConcurrent` per parent ⇒ wake queues FIFO, a completed sibling **transfers** its slot |
| `wait(h, timeout?)` | resolves with the **next result or the last result** (a settled handle answers immediately; registration order is unobservable); timeout ⇒ explicit timeout error, child keeps running |
| `interrupt(h)` | abort the in-flight Run (per-port cancellation contract, table below) → `idle`, **drained inbox items restored** (drain is transactional — consumed only by a completed turn); on a `suspended` handle ⇒ cancel the pending Request → `idle`. Never a kill |
| `close(h, {force?})` | graceful: stop accepting → close children **leaf-first** → running turn may finish bounded by `shutdownMs` (then escalate to interrupt) → `onClose(reason)` → final state kept queryable (close ≠ loss; a successor may spawn from the checkpoint). Stop-all = `close(root)` |

**Call discipline** (or truly-concurrent ports deadlock): handle→handle *blocking* calls
flow strictly **rootward**; parent→child interaction is non-blocking; downward traversal
(close cascade, list, resume) runs from outside the tree.

### Two delivery rails

- **Solicited** — a tool call's own result returns into the live turn (sync `task` rides this).
- **Unsolicited** — posts, timer ticks, background results, inbound events land in the
  inbox and enter ONLY as a fresh turn at idle. One wake drains the WHOLE inbox as one
  coalesced context block (timer ticks dedupe to one counted entry); every item renders
  with provenance `{from: handle-path|"external", channel}`, and non-ancestor/external
  senders render inside an explicitly untrusted block.

### Backpressure — three gates, always loud

1. **Inbox gate**: bounded; full ⇒ synchronous reject to the sender.
2. **Concurrency gate**: `maxConcurrent` running children per parent; atomic admission; queued wakes FIFO via slot transfer.
3. **Turn gate**: global `maxConcurrentTurns` wraps **ONLY the LLM HTTP call** — never a
   whole Run (holding it across a Run deadlocks parent against child) — and **releases on
   acquirer death**, never only via the acquirer's cleanup path.

### Budgets (hierarchical, live-enforced)

`Budget { maxTurns, maxTokens, maxToolCalls, maxWallMs, maxChildren, maxConcurrent, maxDepth }`.
Carve at spawn + **live ancestor-chain walk before each turn and spawn** (carve alone
misses sibling spend). Usage roll-up (§7D task, below) is the ledger; between turn
boundaries budget reads are eventually consistent. Money is excluded (vendor data; hosts
convert in `onBudget`). Any limit stop ⇒ `status:"incomplete"` with the limit named —
never silent `"done"`, never a crash; partial work + transcript preserved. Optional
`onBudget(info) → "stop"|"extend"|"suspend"` ("suspend" routes §10 as an approval).

**The `limit` vocabulary is CLOSED and canonical.** `limit` names the `Budget` field that stopped
the run, **spelled exactly as this document spells it**, plus the two non-budget stops:

```
maxTurns · maxTokens · maxToolCalls · maxWallMs · maxChildren · maxConcurrent · maxDepth
completion · timeout
```

Identical strings in all eight ports, like the `loopUnsupported` vocabulary. **A port MAPS its
internal pool or dimension name onto these at the boundary** — an internal spelling (`tokens`,
`wallMs`, `maxWall`) is an implementation detail and MUST NOT leak into the field. The field exists
so a host can *branch*; a value that differs per port defeats the field entirely, which is the
original complaint re-created inside its own fix. A timeout settle sets **both** the status and the
`limit` — a `"timeout"` status with an empty `limit` is a contradiction, not an omission.

`maxChildren`, `maxConcurrent` and `maxDepth` are **spawn/admission** refusals. Where they surface
is NOT pinned here: a port may report one as a verb error rather than a settled result, and no port
invents a settle path to make the string appear. The spelling is pinned *wherever* a port reports
such a stop; a port that only ever raises simply never emits those three.

**The status/limit invariant — normative, and it binds every construction site, not one branch:**

> **A limit stop NAMES its limit. A non-limit stop leaves `limit` EMPTY.**

A result whose status says it was stopped while the field a host branches on is empty is a
contradiction, not an omission — the two fields disagreeing inside the very field that exists so a
stop can be branched on. It is stated as an invariant rather than as a list of cases because the
cases are where it was lost: a branch that forwards an upstream `limit` straight through reproduces
the contradiction for any stopped result that arrives without one, and a construction site that
happens to pass the right constant is correct by accident. Every status value and every limit value
is written at its construction site as a **named constant, never a string literal**, so a rename
cannot silently desync the two. Where a language allows it, close the hole **by construction** — a
mapper whose return type cannot express an internal pool name is a stronger guarantee than a test.

**Both vocabularies are PUBLIC API in all eight ports.** A host must branch on `limit` and on
`status` without hard-coding strings, which is the entire reason the field exists; every value in
each closed set is reachable as a named public constant. The holder's *name* stays port-local (as
above). Two things that are deliberately NOT public: the **invariant predicate** — it exists so the
ports' own tests can assert the rule, and a rule a test can hold does not become permanent API in
eight languages — and the **internal pool-name mapper**, whose export would leak exactly the
internal spellings the mapping obligation exists to keep out of the field.

Public visibility is verified **from outside the module boundary** — by reflection, an
out-of-package test, or (where a language encodes visibility in the name) the spelling itself —
never from a test suite's ambient access. Every port has an escape hatch that makes a suite a bad
witness here: `InternalsVisibleTo` in csharp, same-package test access in golang and java,
convention rather than enforcement in python, elixir and clojure. A constant demoted to internal
would keep every suite green while breaking every real consumer.

### Model surface: the `task` tool (team tools opt-in, default OFF)

`task { agent:string, prompt:string }` = spawn→wake→wait→close fused. Child runs on a
fresh transcript; parent gains EXACTLY one tool message per call; child usage rolls up
into parent usage. Parallel task calls in one turn run concurrently (§8). The tool's
description advertises ONLY the caller's **team** (sorted by name, composed from each
agent's `does` — the §3 skillsPrompt pattern); out-of-team targets ⇒ error listing team
names. Children get no `task` unless their own def declares a team (recursion opt-in).
The registry = transitive closure of the entry agent's team graph.

**A `TaskResult`'s counters mean ONE thing on EVERY status** — `done`, `pending`, `incomplete`,
`interrupted`, `closed`, `timeout` and `error` alike. A field that means one thing on three
statuses and another on the other three is unreadable by construction, and that — nothing more —
is the defect being closed. What each counter means:

- **`totalTokens` is ROLLED UP**: the handle's cumulative subtree total, descendants included.
  A parent therefore never reports fewer tokens than a child it delegated to. `ownTokens` carries
  the per-handle figure excluding descendants, for a host attributing spend.
- **`turns` is NOT rolled up**: it is the handle's OWN cumulative LLM round trips. A delegated
  subtree's turns are not added to its parent's. **A parent CAN report fewer turns than its
  child** — one turn spent delegating to a child that takes five is the ordinary case — so no
  `parent >= child` relation holds for turns, and none may be spec'd. (It holds in a specific
  one-delegation fixture, where it is a fixture assertion and not a guarantee.)

That difference is deliberate and is the interesting part: tokens are *cost*, which a parent owns
for everything spent beneath it; turns are *this handle's control flow*, which stays its own. **No
port adds a turns roll-up** — that would be new behaviour, not a parity fix, and none does it today.

**There is no `ownTurns`.** With no roll-up, `turns` already IS the own-figure; a second spelling
of the same number would only invite a roll-up to justify it.

### Background runs (a recipe, not a new verb)

A host that wants a subagent to run in the background — an id back at once, a callback when it
finishes, so it can tell the parent turn — composes the six verbs; there is no seventh:

```
h = runtime.spawn(parent, "researcher")      // h.id is the id to hand back
runtime.wake(h, prompt)                      // returns at once; the turn runs
in the background: r = runtime.wait(h); onDone(h.id, r)   // goroutine / task / Task / spawn
```

`wake` never blocks on the turn, and `wait` delivers exactly the next settle (`done`, `pending`,
`error`, …) with the full `TaskResult`. A host that needs the parent model to learn of it posts
the result to the parent with `post` (the inbox rail) and wakes it. Pinned by a test in every
port (`examples/` has no fixture: the recipe adds no observable behaviour).

### Suspension escalation & durable resume

A suspending child agent presents to its parent EXACTLY as a suspending tool — §10
verbatim, no new pending type. Nearest interpreter wins, strict one-hop: child's
`waitFor` → else child suspends and the parent's task result carries the child's Request
(+ `data.path`, §10) → parent's `waitFor` → … → root returns `status:"pending"`. Parked
levels burn zero tokens. Resume: the Answer routes to the **deepest** suspended handle,
which resumes at its checkpoint (turns/usage grow, never reset); the upward cascade
re-runs each parent — and `resume` returns the result of the **topmost handle the cascade re-ran**,
not the deepest one that accepted the Answer — and a re-invoked `task` **REATTACHES to the existing child by task
key** (agent+prompt) — settled ⇒ its recorded result; suspended ⇒ its pending; running ⇒
await — and never spawns a duplicate. Reattachment (not transcript inspection, not a
completion cache) is the required idempotency mechanism.

**Reattachment covers `task` calls and nothing else — read this before you resume anything.**
A durable resume replays the suspended turn **from its pre-turn checkpoint**: the handle's
persisted transcript is rewound, and **every tool that ran in that turn runs again**. Reattachment
by task key makes a re-run *parent* idempotent with respect to its children; a leaf agent's own
side-effecting tools — `git push`, a payment, an email, a `POST` — have no equivalent protection
and are the **host's responsibility**. The rule to design against:

> **Any tool reachable in a turn that can suspend must be idempotent, or must be guarded by the
> host.** This is true on the inline path too: §10's resolution mechanism re-executes the
> suspended tool itself with `Context.answer` set, so at least one tool is always called twice
> across a resume.

Replaying the suspended leaf's stored transcript instead of rewinding it — which would remove the
re-run for everything except the suspended tool — is **deferred to its own change**
(`openspec/changes/fix-consumer-issues-86-93`, D3). It is a §0 conformance change, not a bugfix,
because the placeholder's shape would become a byte-identical obligation in all eight ports.
Today's behaviour is the rewind described above, in every port.

Three pins the first implementations forced: (1) **rewind-to-checkpoint** — on a durable
pending the runtime restores the handle's PERSISTED transcript to its pre-turn snapshot
(the §10 placeholder-append rule is scoped to bare-client runs; a persisted placeholder
would make the resumed parent skip re-invoking `task`); (2) **two resume shapes** —
inline resume traces `suspended→running` (the Run never ended); durable resume traces
`suspended→idle` (Answer accepted, checkpoint restored) then `idle→running` (the replay
wake); the Answer remains the only exit from `suspended` in both; (3) **result status
vocabulary is closed**: `"done" | "pending" | "incomplete" | "interrupted" | "closed" |
"timeout" | "error"` — identical strings in all eight ports.

**This seven-value set is NOT the client's.** §8's `RunResult.status` is a *different*, three-value
closed set (`"done" | "pending" | "incomplete"`) that does **not** contain `"timeout"`, `"closed"`,
`"interrupted"` or `"error"`. The two fields share a name and nothing else; `"timeout"` here means
a `wait(handle, timeout)` expired, and a client run that hits its own deadline reports
`"incomplete"` + `limit:"timeout"` instead. Every port ships named constants for both sets, and
prose that names a status value must say which vocabulary it is drawing from (issue #92).

### Errors: one boundary rule

Mechanical retry/backoff (§8) runs at the level where the failure occurred. A failed
child Run crosses the handle boundary as a uniform `isError` result — **never an
exception** — for the parent's model to judge (reprompt / respawn / reroute / abandon).
Only the root may throw to the host. A failing `beforeLLM` hook (§8) follows this rule too: it
throws from a level-1 loop run and is an `isError`/`status:"error"` result at a handle boundary,
with no provider request sent in either case.

### Lifecycle & runtime obligations

`AgentDef` may declare `onSpawn(h)` (once, pre-first-turn — the session-start injection
point) and `onClose(h, reason: closed|interrupted|budget|error)` (pre-final-checkpoint).
The runtime owns: **one ConversationStore for all handles** (conversation id = handle id
— transcripts genuinely survive turns; resume reads real history), an **injectable
clock** (all timers/timeouts/deadlines; fixtures run virtual), the **handle table**
(rebuildable tree), and **name-sorted registry iteration** wherever prose or traces are
composed. That store is **readable back off the runtime** — `store` (js) /
`conversation_store` (python, elixir) / `conversationStore()` (java) /
`ConversationStore` (csharp, golang) — returning the injected `Store` itself when one was
supplied. It is a read handle for inspecting a handle's transcript, not a seam for
swapping the store; supply it at construction for that.

### The §8 seams on an agent run (`hooks`, `onMetric`)

The runtime builds each handle's client itself, so the §8 seams reach an agent run only
by being handed to it. Both the runtime options and `AgentDef` accept two optional
values, spelled as each port's client already spells them:

| option | is | on runtime | on `AgentDef` |
|---|---|---|---|
| `hooks` | the §8 lifecycle callbacks | applies to every agent | applies to that agent |
| `onMetric` | the §8 observability sink | applies to every agent | applies to that agent |

Four rules, identical in all six ports:

1. **Resolved def-over-runtime, replace never merge.** For each field independently: the
   def's value when set, else the runtime's, else none. A def that sets `hooks` means the
   runtime-wide `hooks` does **not** also run for that agent (composing two transcript
   rewrites has no defined order). The two fields resolve independently — a def may
   override one and inherit the other.
2. **Forwarded verbatim, never interpreted.** The runtime does not compose, wrap, reorder,
   default, or read either value. All §8 hook and metric semantics hold identically
   whether the client was built by the host or by the runtime.
3. **Not a route to the runtime's own options.** Supplying either value can never change
   the handle's composed soul (`systemPrompt`), its §10 escalating `waitFor`, its
   turn-gated HTTP seam, or the runtime-wide store. This is why the seam is two typed
   fields and not a `configureClient` escape hatch.
4. **Unset ⇒ byte-identical.** With neither set at either level, a run's wire transcript,
   stored transcript, transition trace and result are unchanged from a runtime without
   the fields.

This is how **§7F compaction reaches a §7E persona agent**: a compactor is a `beforeLLM`
hook, so it attaches through `hooks` — per agent, which is what lets two agents in one
runtime carry different budgets. Because compaction rewrites the working transcript and
that list is what gets persisted, it interacts with the durable-pending rewind above: a
turn that compacts and then suspends is rewound to its **full pre-turn transcript**, the
compaction discarded, and the resumed replay compacts again. A port that persists the
compacted head across a suspension is non-conformant.

### Cancellation contract (per port)

| port | seam | guarantee |
|---|---|---|
| js | `AbortSignal` on `run/ask` | mid-request abort |
| golang | `context` cancellation (cause owned by the runtime) | mid-request abort |
| csharp | `CancellationToken` (interrupt classified by token state, not exception type) | mid-request abort |
| elixir | Run-process termination (structural; turn-gate slot released by monitor) | mid-request abort |
| python | cooperative cancel | between attempts (transport abort where the stack allows) |
| java | cooperative cancel (interruptible virtual thread) | between attempts / interruptible send |

Only abort **latency** may differ; the observable outcome is identical everywhere:
`idle` + restored inbox + an interrupted error result to waiters.

### Level-1 surface

`agent(name, { does, uses?, soul?|soulFile?, team?, budget?, model? ("inherit"),
waitFor?, onSpawn?, onClose?, hooks?, onMetric? })` → `.run(prompt)` (one-shot) and
`.asTool()` (the bridge into `extraTools` — the axiom's other direction). `serve(agent)` =
§7B unchanged.

### Two doors on one agent: `Agent.Run` vs `Agent.Loop(...).Run`

An agent has two public entry points and they honour **different subsets of its spec**. `Run` goes
through the runtime (handle, budget carve, conversation store, escalating `waitFor`). `Loop` is a
driver over a client and a toolkit the **caller** already built — so anything the spec expresses
*through* the runtime cannot reach it. Which is which is normative:

| spec field | `Agent.Run` (runtime) | `Agent.Loop(...).Run` |
|---|---|---|
| `soul` / `soulFile` | honoured → system prompt | **honoured** — but the **caller's `systemPrompt` WINS when set** |
| `model` | honoured as the default | **honoured as a Loop default**; a per-call model override still wins |
| `budget.maxTurns` | honoured, plus the live ancestor walk | **honoured as the Loop's `maxTurns` default** — the rest of `budget` is not |
| `guardrails` | honoured (compiled into hooks) | **honoured** |
| `hooks` / `completion` | honoured | **honoured** |
| `tools` | honoured | **ignored** — the caller hands `Loop` a built toolkit |
| `team` | honoured (`task` tool composed from it) | **ignored — a Loop-driven agent has no `task` tool and CANNOT DELEGATE AT ALL** |
| `budget` (beyond `maxTurns`) | honoured, hierarchical | **ignored** |
| `waitFor` | honoured (the §7D escalator) | **ignored** — suspension resolves through the caller's own client option |
| `onMetric` | honoured | **ignored** |
| `onSpawn` / `onClose` | honoured | n/a — a Loop has no handle lifecycle |

Two rules make the ignored half detectable rather than silent:

1. **Caller-wins precedence, one sentence for all eight ports:** where both the spec and the
   caller's client options set the system prompt, **the caller's value wins**; the soul is the
   default, not an override.
2. **`loopUnsupported(spec)`** (idiomatic per port) returns the names of the spec fields this
   agent's Loop will discard. The returned strings are a **CLOSED canonical vocabulary, identical in
   all eight ports** — `"tools"`, `"team"`, `"waitFor"`, `"onMetric"` — not each language's own
   spelling of the field, exactly as the `limit` strings are. It is additive and non-fatal: constructing a Loop with such a spec is not an error
   (that would be a breaking change), but a host can print or assert on the list. A guardrail that
   silently does not run is the failure this exists to prevent (issue #87).

---

## 7E. Agent home — personas (source: "agent", persona surface)

The persona archetype over the §7D runtime: an identity that lives in **files**, durable
**memory** the agent can edit, and a **heartbeat** so it can act unprompted. All three ride
shipped seams — `onSpawn` injection, the six verbs, the runtime-wide store — and add no
runtime behavior.

### The directory is the agent

`fromDir(dir)` builds a persona from a folder. These files, in this order, are each injected
(when present) into the agent's `soul` (system prompt) as a `## <filename>` section:

| # | file | role |
|---|------|------|
| 1 | `AGENTS.md` | operating instructions |
| 2 | `SOUL.md` | identity / voice |
| 3 | `IDENTITY.md` | who the agent is |
| 4 | `USER.md` | model of the user |
| 5 | `TOOLS.md` | tool guidance |
| 6 | `HEARTBEAT.md` | what to do on a heartbeat |
| 7 | `MEMORY.md` | durable long-term notes |

Absent files are skipped. Each is read with a **2 MB cap** — measured in **bytes**
(`2097152`), not characters; truncation is byte-based and may split a multibyte character —
larger ⇒ truncated with a notice, on-disk file untouched. The `memory` tool returns a plain
success string (a full `{output, isError:true}` only on a miss). Composition happens **at
session start**; the soul is fixed for the run (frozen snapshot — the cache-stability rule,
for free).

### The `memory` builtin (file-backed, opt-in)

A `memory` tool — **not** one of the default §4A builtins — exists only when a home dir is
wired (`fromDir`, or `memoryTool(dir)` added to `uses.tools`). One tool, three actions:

| action | effect |
|--------|--------|
| `add` | append an entry |
| `replace` | swap the **first** occurrence of an existing substring (`with`) |
| `remove` | delete the **first** occurrence of an existing substring |

`target` = `self` (`MEMORY.md`, default) or `user` (`USER.md`). **All actions write to disk.**
A `replace`/`remove` whose substring is absent ⇒ loud `isError`. The tool **does not** mutate
the current session's prompt — persisted memory loads at the **start of the next session**
(the frozen-snapshot rule that keeps a long-lived persona cache-stable; the tool description
states this to the model). Omittable per persona (read-only agents).

### Heartbeat

`startAgent(agent, …, { everyMs })` gives a persona its own clock. Each interval it `post`s a
tick to the agent's **own inbox** (the unsolicited rail — ticks **coalesce**, so a slow beat
can't pile up) and, when idle, `wake`s it with a prompt to read `HEARTBEAT.md` and act, else
reply `HEARTBEAT_OK`. A `HEARTBEAT_OK` reply is **silent** (no report) — silence is the
default, only a substantive reply surfaces to the host's `onBeat`. All timing goes through the
runtime's **injectable clock** (fixtures run on a virtual clock). Inbound **channels are the
host's job**: deliver external events by calling `post`/`wake` — the library owns the
trigger→turn seam, not a scheduler or gateway.

### Memory hierarchy (opt-in; fixture `examples/memory-hierarchy/`)

Three tiers on existing seams. **Every option below is opt-in; absent, the soul, the `memory`
tool (schema, description, behavior) and the files on disk are byte-identical to the above.**

| tier | file(s) | injected? | written by | read by |
|------|---------|-----------|------------|---------|
| index | `MEMORY.md` (+ `USER.md`) | yes, at session start | `memory` target `self`/`user` | the soul |
| notes | `<home>/memory/<slug>.md` | **never** | `memory` target `note:<slug>` | `memory` `read`/`list` |
| ground truth | a `ConversationStore` | never | the client loop | `transcriptSearchTool` |

**Index cap — `fromDir(dir, { memoryIndexCap })`** (also `composeSoul(dir, { memoryIndexCap, notes })`).
Value `true` ⇒ preset `{maxLines: 200, maxBytes: 25600}`; an object's missing field takes the
preset's; a value `< 1` or non-integer ⇒ construction error. *Permitted per-port difference:*
Go's `IndexCap` is a struct of plain `int`s, so a zero field means "missing ⇒ the preset's"
(`&IndexCap{}` is the preset) and only a negative field is rejected; every other port rejects `0`. Applies to `MEMORY.md` only,
**after** the 2 MB read cap and **before** the section `trim`. Algorithm (exact):
1. `lines` = content split on `"\n"`; if content ends with `"\n"`, drop the final empty element.
2. If `len(lines) <= maxLines` and UTF-8 length of `join(lines, "\n") <= maxBytes` ⇒ content unchanged.
3. Else `kept` = first `maxLines` lines; while `len(kept) > 1` and UTF-8 length of
   `join(kept, "\n") > maxBytes`, drop the last; if the lone remaining line still exceeds
   `maxBytes`, cut it at the last whole code point whose UTF-8 end is `<= maxBytes`.
4. Result = `join(kept, "\n")` + notice, where the notice is exactly (`<N>`/`<B>` = the cap
   values, not the kept counts):
   - notes on: `\n\n[MEMORY.md index truncated at <N> lines / <B> bytes. Keep MEMORY.md a short index; move detail into notes (memory target "note:<slug>").]`
   - notes off: `\n\n[MEMORY.md index truncated at <N> lines / <B> bytes. Keep MEMORY.md a short index (keep entries short).]`

Disk is never touched. `USER.md` is not capped.

**Notes tier — `fromDir(dir, { notes: true })` / `memoryTool(dir, { notes: true })`.**
Notes off ⇒ the tool is exactly the one above (an unrecognised `target` still means `self`;
`read`/`list` ⇒ `unknown action: <action>`). Notes on, the tool becomes:

- description (exact): `Persist durable memory. MEMORY.md is a short index loaded at the start of every session; put detail in notes (target note:<slug>, stored in memory/<slug>.md, never loaded automatically) and point to them from the index. Record what will change a future decision. action=add appends an entry; replace swaps the first occurrence of an existing substring (with); remove deletes it; read returns a file; list lists the notes. target=self (MEMORY.md, default), user (USER.md) or note:<slug> (slug: lowercase letters, digits, '.', '_', '-'). Writes persist to disk and load at the START of your NEXT session — they do NOT change your current context.`
- schema: `action` enum `["add","replace","remove","read","list"]`; `target` a plain string (no enum)
  described `self=MEMORY.md (default), user=USER.md, note:<slug>=memory/<slug>.md`; `text`/`with`
  as above; `required: ["action"]` (property order as listed; fixture-pinned).
- `target` resolution: absent ⇒ `self`; `self`/`user` as above; `note:<slug>` ⇒
  `<home>/memory/<slug>.md` when slug matches `^[a-z0-9][a-z0-9._-]{0,63}$` **and** does not
  contain `..`, else `isError` `invalid note slug: <slug>` with **no I/O**. The match is anchored at
  the true end of the string — `abc\n` is invalid (use `\z` / a full match where `$` also
  matches before a final newline); 64 characters is the longest valid slug; anything else ⇒
  `isError` `unknown target: <target>`.
- `add`/`replace`/`remove`: same semantics as `self` (in every target, `replace` inserts
  `with` **literally** — `$&`, `$1`, `$$`, `\1`, `${1}` are never expanded); `text` not a string ⇒ `isError`
  `text is required`. `add` to a missing note creates it (and `memory/`). Success:
  notes ⇒ `ok (<action> → memory/<slug>.md)`; `self`/`user` ⇒ unchanged
  (`ok (<action> → MEMORY.md); loads next session`).
- `read`: the file's content with the 2 MB byte cap + bootstrap truncation notice (never
  written back); missing file ⇒ `isError` `not found: <target>` (`<target>` as given, `self`
  when absent).
- `list` (ignores `target`): one line `<slug>\t<bytes>` per regular file (checked **without
  following symlinks** — a symlink, dangling or not, and a directory are skipped, never an error) `memory/<slug>.md` whose
  slug is valid, sorted by slug ascending **by explicit sort** (code-point order — never rely on
  directory order), joined by `"\n"`, no trailing newline; none ⇒ `(no notes)`. `log.md` is listed.
- Notes are **never** injected into the soul.

**Write safety (always on).** Every `memory` write is atomic: a temp file in the same
directory, flushed (fsync), renamed over the target; an existing file's permission bits are kept.
Read-modify-write (`add`/`replace`/`remove`) reads the **full** file (never the capped view) and
is serialized per **resolved absolute path** — symlinks resolved (a file that does not exist
yet: its directory resolved, the name appended), so a home reached through a symlink and through
its real path shares one lock — within one runtime/process (two tools over one home
in one runtime lose nothing). Across processes the last rename wins (not fixed). On a case-insensitive filesystem
two spellings of one path may map to two locks — host-dependent, not normalized.
*Permitted per-port difference:* clojure writes in place (no temp file + rename — `koine.fs`
has no rename yet) and its per-path lock is an in-process lock only; serialization within one
runtime and full-file read-modify-write hold, atomicity against a crash mid-write does not.
Tracked in `openspec/changes/add-memory-hierarchy` (tasks).

**`transcriptSearchTool(store, { maxResults? = 20, snippetChars? = 200, name? = "transcript_search" })`** —
a read-only `Tool` over a `ConversationStore`. Construction throws
`transcriptSearchTool: the store must implement list()` when the store has no `list()`; a
`maxResults`/`snippetChars` `< 1` throws. Description (exact): `Search past conversation transcripts — the ground truth of what actually happened. Case-insensitive substring match over message text. Returns one line per matching message: <conversationId>#<index> <role>: <snippet>. Read-only.`
Schema: `query` (string, `Text to find (case-insensitive substring).`), `conversationId`
(string, `Search only this conversation.`), `limit` (integer, `Most hits to return (default and max <maxResults>).`); `required: ["query"]`.

- **Message text** = pieces joined by `"\n"`: string `content`; for array content, each part in
  order — `text` parts' `text`, `tool_use` parts' `input` as compact JSON (no spaces; object keys
  **sorted** lexicographically by code point, recursively for nested objects; arrays keep their
  order; non-ASCII — U+2028/U+2029 included — emitted as-is, never HTML-escaped (`<`, `>`, `&` raw too),
  `JSON.stringify` escaping otherwise), `tool_result` parts' content (recursively, same rules); other parts (images…)
  contribute nothing; then each OpenAI `tool_calls[].function.arguments` string verbatim. The
  text is then **normalized**: every run of ASCII whitespace (space, `\t \n \r \f \v`) ⇒ one
  space, leading/trailing space trimmed.
- **Query** is normalized the same way; empty ⇒ `isError` `query is required` **before** the
  store is read. `limit` present (JSON `null` counts as present) and not an integer `>= 1` ⇒ `isError` `limit must be an integer >= 1`;
  else effective limit = `min(limit, maxResults)` (absent ⇒ `maxResults`).
- **Match** = substring after **ASCII-only** case folding (`A–Z` ⇒ `a–z`; no Unicode
  lowercasing). One hit per message, at its first match. Positions and lengths are in **code
  points**.
- **Order**: conversations in `list()` order (newest first) — or only `conversationId`
  (`get` it; absent ⇒ no hits) — messages ascending by 0-based index.
- **Line** per hit: `<conversationId>#<index> <role>: <snippet>` (`role` = the message's `role`,
  `unknown` if not a string). Snippet: whole text if it is `<= snippetChars` code points; else a
  window of `snippetChars` code points starting at
  `clamp(matchStart + floor(queryLen/2) - floor(snippetChars/2), 0, len - snippetChars)`,
  prefixed `…` if it does not start at 0 and suffixed `…` if it does not reach the end
  (the `…` are not counted).
- **Output**: hit lines joined by `"\n"`; when total hits exceed the limit, a final line
  `(+<k> more)` (`k` = hits not shown); no hits ⇒ `no matches`. Never writes.

### Dreaming (fixture `examples/dreaming/`; build gate: Mt. Moon)

A dream is a heartbeat pass in which a persona checks its memory against the transcripts and
tidies it. One preset, one option — no new verb or loop (ADR 0016/0017 stand).

**`DREAM_PROMPT`** — byte-identical in every port (lines joined by `"\n"`, no trailing newline):

```
You are dreaming: an offline pass over your own memory. Memory exists so that a future session decides better. MEMORY.md is a short index loaded at the start of every session; notes (memory target "note:<slug>") hold the detail; the transcripts (transcript_search) are the ground truth of what actually happened.
Work in this order:
1. Verify: read MEMORY.md and the notes it points to (memory read, memory list) and check each claim against the transcripts. Fix or remove a claim only when it is contradicted by the transcripts; a claim they do not mention stays (transcripts may be pruned).
2. Demote: move detail out of MEMORY.md into a note and leave a one-line [[slug]] pointer, so the index stays short.
3. Merge: fold duplicate or conflicting notes into one.
4. Repair links: point every [[slug]] at an existing note or create it; give every note an index line.
5. Log: if you changed anything, append exactly one entry with memory add, target "note:log", text starting "dream: " and naming every change and why.
If nothing needs changing, write nothing and reply HEARTBEAT_OK.
```

**`dreamer(dir, { store, instructions?, name?, model? })`** returns a plain agent:
- tools **exactly** `[memory (notes on, over dir), transcript_search (over store)]`, in that
  order — never the persona's own tools;
- the dreamer's `memory` tool is the notes-on tool behind a **dream guard** (same name,
  description and schema), checked before anything else: `target` `user` (any action) ⇒
  `isError` `dreamer: USER.md is off-limits`; `target` `note:log` with `action` `replace` or
  `remove` ⇒ `isError` `dreamer: memory/log.md is append-only`. Nothing is read or written on a
  refusal. `add`/`read` on `note:log` and every other target behave as the plain tool, so the
  audit trail can only grow and the user model is never touched by a dream;
- soul = `## HEARTBEAT.md\n\n` + parts joined by `"\n\n"`, parts = `DREAM_PROMPT`, then
  `<dir>/DREAM.md` (2 MB cap, trimmed, only if non-empty), then `instructions` (trimmed, only if
  non-empty). Because the prompt sits in a `HEARTBEAT.md` section, the ordinary
  `HEARTBEAT_PROMPT` wake drives a pass and `HEARTBEAT_OK` keeps an idle pass silent;
- `name` default `<basename(dir)>-dreamer`; `model` default `"inherit"` (the persona's client —
  docs recommend a cheap model); `does` = `dreams over the memory in <dir>`;
- `store` missing ⇒ throws `dreamer: store is required`; a store without `list()` ⇒ the
  `transcriptSearchTool` error. Schedule it with `startAgent(d, …, { everyMs })` or run one
  pass with `d.run(HEARTBEAT_PROMPT, …)`.

**`fromDir(dir, { dream: { everyMs, store, instructions? } })`** — opt-in sugar. `everyMs <= 0`
⇒ throws. When the returned persona is started with `startAgent`, a
`dreamer(dir, { store, instructions, name: "<persona name>-dreamer" })` is registered on the
**same runtime**, spawned under its root, and given its own heartbeat at `everyMs` (same tick/
coalesce/wake rules as above); `stop()` stops both. If the persona's agent tree already registers
`<persona name>-dreamer`, `startAgent` throws `startAgent: dreamer name collision: <name> is already registered`
before anything is spawned or scheduled; if the dreamer otherwise fails to spawn, the persona's
heartbeat is cancelled before the error propagates (nothing keeps running). Dreamer replies never reach `onBeat` /
`beats`. `run()`/`asTool()` of the persona never dream. Absent `dream` ⇒ only the persona is
registered and spawned (byte-identical).

**`memory/log.md`** — the audit/revert trail. A pass that changes anything appends exactly one
entry through the memory tool (`add`, target `note:log`, text beginning `dream: `), so the on-disk
entry is `- dream: <every change and why>\n`. A pass that changes nothing writes nothing. The
library does not enforce the log's content or the `[[slug]]` link syntax — `DREAM_PROMPT` asks for them —
but the dream guard (above) makes the log append-only and `USER.md` unreachable for the dreamer.
No pre-pass snapshot is taken (not done; the log is the trail).

### Composition, not API

Higher patterns are recipes over the above: **dream / consolidation** ships as the one preset,
`dreamer()` (above) — a plain agent over the `memory` tool and `transcriptSearchTool`, not a new
verb or loop; a **channel assistant** = the host's inbound handler calling `post`/`wake`.

---

## 7F. Context compaction (keep a long-lived agent under budget)

A long-lived agent grows its transcript until it overflows the model's window. `compactor(opts)`
returns a **`beforeLLM` hook** (§8) that summarizes the older transcript and keeps a recent
tail. It rides the existing seam — the loop applies a `beforeLLM` message rewrite by
**replacing the working transcript**, and that array flows into `RunResult.messages` and the
`ConversationStore` — so compaction is a pure `messages → messages` helper and adds **no loop
behavior**. Compaction is the canonical use of the §8 `beforeLLM` hook.

On a bare client, hand the compactor to `hooks.beforeLLM`. On a **§7D agent run**, hand it to
the runtime's or the `AgentDef`'s `hooks` (§7D "The §8 seams on an agent run") — per agent, so
two agents in one runtime may carry different budgets. A compacted turn that then suspends is
rewound with the rest of the turn: the stored transcript returns to its full pre-turn state and
the resumed replay compacts again.

| option | meaning |
|--------|---------|
| `maxTokens` | compact only when the estimate exceeds this; at/below ⇒ **no-op, byte-identical** to no compactor |
| `keepTail` | keep at least this many tokens of the most recent tail (default `maxTokens/2`) |
| `summarize(older) → string` | produces the summary; **MAY call an LLM** — the library makes no model call on the host's behalf by default |
| `countTokens(messages) → number` | token estimate; default `ceil(chars/4)` summed over messages (an **estimator, not a tokenizer** — exactness is the host's call) |
| `flushToMemory` | when set, inject a pre-compact system reminder to persist durable facts via the §7E `memory` tool before the head is summarized (off by default) |

The compacted transcript is `[leading system prompt (verbatim), summary system message,
(flush reminder?), …tail]`. Two invariants ports MUST hold:

- **Tool-pair safety.** The retained tail SHALL begin at a `user` turn that does **not** carry a
  tool result, so no tool result is ever orphaned from the assistant turn carrying its matching
  tool-call id. The split is the largest such tail that fits `keepTail`; if none fits, extend to the
  most recent valid boundary (safety over size); if no valid boundary exists at all, the body is
  summarized with an empty tail, which is bounded and cannot orphan anything.
  The rule is **dialect-neutral**. Under `openai` a tool result is a `tool` message, so every `user`
  message is a boundary. Under `anthropic` a tool result is a `user` message whose content holds
  `tool_result` blocks — such a message is a tool-group member, **not** a boundary, and splitting
  there would orphan it from the `tool_use` about to be summarized away.
- **System prompt preserved.** A leading `system` message (identity / soul / skills) is kept
  unchanged; only the body between it and the tail is summarized.

Absent a `compactor`, a run is byte-identical to today (compaction is entirely opt-in).

### 7F.1 Reactive compaction on context overflow (change `add-reactive-compaction`, issue #194)

A proactive compactor works from an **estimate**; the provider is the only authority on whether
a prompt fits. When the provider rejects a request because the prompt is too long, the loop can
compact and retry instead of failing the run — opt-in, through one client option:

| option | meaning |
|--------|---------|
| `compactOnOverflow` | a hook with the `beforeLLM` signature (§8) — typically a `compactor(...)` with a **tighter** budget than the proactive one. Idiomatic spelling per port (`compactOnOverflow` / `CompactOnOverflow` / `compact_on_overflow` / `:compact-on-overflow`). **Absent ⇒ byte-identical**: an overflow surfaces as the typed `LlmHttpError` exactly as today. |

**Detection (`isContextOverflow(status, body)`, exported from every port, idiomatic name).** True
iff **both**:

1. `status` is `400` or `413`, and
2. the provider's (redacted) error body, lowercased, contains at least one of these markers:
   `context_length_exceeded` (OpenAI `error.code`), `maximum context length` (OpenAI message),
   `prompt is too long` (Anthropic message), `prompt_too_long`, `request_too_large` (Anthropic
   413 `error.type`), `context window` (OpenAI-compatible gateways: "exceeds the context window").

Nothing else counts: a 413 with no marker, a marker under any other status (e.g. a 429 or 500
mentioning the context length), and transport errors are not overflows. Detection runs on the
**final** failure of an LLM call — after the §8 retry layer and `onError` have finished (none of
`400`/`413` is in the default retryable set, so in practice that is the first attempt).

**Reaction.** On an overflow, with `compactOnOverflow` set, the loop calls the hook with
`{messages, tools, model, turn}` (the working transcript and the values of the failing call). If
it returns `messages` that are **strictly fewer** than the working transcript, they replace the
working transcript (exactly as a `beforeLLM` rewrite does — they flow into `RunResult.messages`,
the store, and every later turn) and the **same turn** is re-sent with the same tools and model.
`beforeLLM` does **not** run again for the retry; the retry does **not** consume a turn (`turn`,
`maxTurns` and `RunResult.turns` count turns, not attempts). If the hook returns nothing, or a
transcript that is not shorter, the run fails at once with `ContextOverflowError` (below).

**Breaker — "rapid refill", pinned.** The loop keeps two counters per run: `okSince` (successful
LLM calls since the last reactive compaction) and `streak` (reactive compactions in the current
rapid chain, initially `0`). An overflow is a **rapid refill** when `streak > 0` and
`okSince < 2` — the transcript was compacted and overflowed again within fewer than two
successful LLM calls (the retry itself counts as one when it succeeds). On each overflow:

1. not a rapid refill ⇒ `streak = 0`;
2. `streak == 3` ⇒ fail with `ContextOverflowError` (`compactions = 3`); no hook call;
3. otherwise call the hook (Reaction, above); on success `streak += 1`, `okSince = 0`, retry.

Every successful LLM call does `okSince += 1`. So a run fails after **3 compactions in a row that
did not buy at least two successful calls each**; a run whose overflows are spaced by ≥ 2
successful calls compacts as often as it needs.

**`ContextOverflowError`** — typed, idiomatic per port (a subclass/variant of the port's error
type), carrying `compactions` (the streak at failure: `3` from the breaker, else the number of
compactions in the current chain), `status` and `body` (from the last provider error, same
redaction as `LlmHttpError`). Its message is pinned byte-identical:
`context overflow: <compactions> reactive compaction(s) did not make the prompt fit`.
It is a failure, never a §10 `Pending`; an interrupted-turn save (§8) applies as for any error.

Both loops (`run` and `stream`), both styles, and the resume paths apply it identically. In
`stream` the overflow is an HTTP error before any event of that turn, so nothing is emitted for
the failed attempt. Shared fixture: `conformance/reactive_compaction/cases.json`.

---

## 7G. Media generation (source: "media")

Image, video, speech, music, transcription, voice cloning and talking-head video behind **one
interface with two faces**: typed verbs a host calls, and tools an LLM calls. Providers are
**media clients** — small named classes with one shared config shape (ADR 0037), plus a custom
`MediaClient` interface for anything not built in. The JSON **style engine** of ADR 0036 stays as
the way API clients are defined, and `loadMediaStyle` stays public as the advanced path.
Realtime/live conversation is out of scope. ADRs 0036 + 0037; spikes `spikes/media-a2e/`,
`spikes/media-clients/`. Conformance: `conformance/media/` — `verbs.json`, `schemas.json`,
`cases.json` (style engine), `clients.json` (built-in API clients), `cli.json` (CLI clients over
the fake CLI), `routing.json` (`createMedia` routing and tools). Every port replays all of them
hermetically (§7G.11) and must match them exactly.

### 7G.1 Verbs and tools

Seven verbs, fixed. `verbs.json` is the byte source (order, tool names, descriptions, args, types,
required). Ports embed it verbatim and a test asserts the copy.

| verb | tool | result | canonical args (`*` required) |
|---|---|---|---|
| `image` | `generate_image` | image files | `prompt*`, `width`, `height`, `aspectRatio`, `seed` |
| `video` | `generate_video` | video files | `prompt*`, `image`, `seconds`, `aspectRatio` |
| `speech` | `generate_speech` | audio files | `text*`, `voice` |
| `music` | `generate_music` | audio files | `prompt*`, `seconds`, `instrumental` (boolean), `lyrics` |
| `transcribe` | `transcribe_audio` | `text` | `audio*`, `language` |
| `cloneVoice` | `clone_voice` | `text` = the new voice id | `name*`, `samples*` (array of string) |
| `talk` | `talking_video` | video files | `image*`, `audio`, `text`, `voice` |

`talk` replaces ADR 0036's `talking` (verb renamed; tool name `talking_video` unchanged). `music`
is new. Arg types: `string`, `integer`, `boolean`, `array` (`items: string`).

**Input references.** `image` (video, talk), `audio` (transcribe, talk) and each `samples` entry
are strings: an `http(s)://` URL, a `file://` URL, or a local path. A client that sends the value
on (a style, a2e) passes the string as is. A client that must upload bytes resolves it: `http(s)`
⇒ `GET` with **no** client headers, bounded by the job deadline, capped by `gather.maxBytes`;
`file://` or a path ⇒ read the file. Failure ⇒ `<verb>: cannot read "<value>"` (a port may append
`: <reason>`; only the prefix is byte-fixed — except the HTTP and maxBytes reasons, pinned by §7G.12 D5/D14). The upload filename is the last path segment (URL
query stripped), or `"input"` when empty; its part `Content-Type` comes from the extension table
(§7G.6), else `application/octet-stream`.

### 7G.2 `MediaClient`

```
MediaClient = {
  name:     string                                    // "openai", "grok", "style", or the user's
  supports(verb) -> bool
  args?(verb) -> [{ name, required: bool }]           // accepted canonical args; absent ⇒ every
                                                      //   canonical arg of the verb, canonical required
  image?(args, ctx)  video?(args, ctx)  speech?(args, ctx)  music?(args, ctx)
  transcribe?(args, ctx)  cloneVoice?(args, ctx)  talk?(args, ctx)      -> MediaResult
}
ctx         = { signal, deadline?, progress?, providerOptions? }
MediaResult = { files: [MediaFile], text?: string, jobId?: string, status, usage?: MediaUsage }
MediaFile   = { type, mimeType, url?, path?, data? }
MediaUsage  = { inputTokens?: int, outputTokens?: int, costUsd?: number, raw?: {…} }   // §7G.12 D21
status      ∈ "completed" | "failed" | "timeout" | "cancelled" | "unavailable"
```

- Every verb is optional; `supports(verb)` is the truth. Port shapes: Go interface plus an
  embeddable `UnsupportedMedia` base; Python `Protocol`; Java / C# interface with default methods;
  Rust trait with default methods; Elixir behaviour with optional callbacks; Clojure a map of
  functions (`:name`, `:supports`, `:args`, `:image` …); JS/TS an interface with optional methods.
- `ctx.signal` is the port's native cancellation (AbortSignal, `context.Context`,
  `CancellationToken`, …). `ctx.deadline` is absolute; the effective job deadline is the earlier
  of it and `loop.timeoutMs` from the start. `ctx.progress({verb, client, jobId?, status,
  elapsedMs})` is called for every progress status; when absent, the client's `loop.onProgress`
  is called instead (never both).
- **Errors are typed.** A failed verb raises/returns the port's media error carrying `message`,
  `status` (`failed|timeout|cancelled|unavailable`), and `jobId` when known. `unavailable` must be
  testable without string matching: Go `errors.Is(err, ErrMediaUnavailable)`, JS/TS/Python/Java/C#
  a `MediaUnavailableError` subclass of the media error, Rust `MediaError::Unavailable`, Elixir
  `{:error, %Toolnexus.Media.Error{status: :unavailable}}`, Clojure `ex-info` with
  `{:status :unavailable}`. Cancellation keeps §7G.8's native-cancellation rule.
- `MediaFile.type`, by the **verb's** kind (§7G.12 D3): image ⇒ `image`, audio ⇒ `audio`, video ⇒ `file` (the §1B part types).
  `url` is an `http(s)` URL or a `file://` URL; `path` is an absolute local path; `data` is
  standard padded base64 (§1B). Which fields are set is decided by gather (§7G.5).

**Status `unavailable`** means the call was valid but this client cannot serve it now — an account
precondition, not a bad request. Exactly these cases, nothing else:

| where | condition |
|---|---|
| any API client (style or built-in) | HTTP **402**; HTTP **429** whose body contains `quota`, `credit`, `billing` or `balance` (ASCII case-insensitive) |
| any built-in API client | no key: config `key` absent and the default env var unset or empty — **no request is made** |
| any CLI client | the command cannot be started (not found, not executable) |
| Grok CLI | a failed tool result containing `zero data retention` or `usage limit` |
| Codex CLI | a failed event containing `usage limit` or `quota` |

Message forms: `<client>: HTTP <status>: <body capped per §7G.8>`, `<client>: no API key (set <ENV>)`,
`<client>: cannot start "<command[0]>"`, `<client>: <tool error capped at 400 code points + "…">`,
and Grok ZDR's fixed text (§7G.10). A 429 without those words is an ordinary `HTTP 429: <body>`
failure.

### 7G.3 `createMedia` — routing

`createMedia(client | [client])` returns `media` with the seven verbs (port-idiomatic:
`media.image({prompt})`, `media.Image(ctx, ImageInput{…})`, `media.image(prompt=…)`), a generic
`generate(verb, args, ctx?)`, `supports(verb)`, `verbs()` (every verb some source supports, in
`verbs.json` order) and `tools()`. A loaded style (`loadMediaStyle`, HTTP file or §7G.10a preset)
is accepted anywhere a client is. Normative order for one call:

1. Empty client list ⇒ error at creation: `media: no clients`.
2. Candidates = clients whose `supports(verb)` is true, in list order. None ⇒
   `media: no client supports "<verb>"`, status `failed`, no request — or
   `media: no style supports "<verb>"` when **every** source given to `createMedia` is a loaded
   style (§7G.10a). `supports(verb)` is the only verb-support mechanism; no port special-cases a vendor.
3. **Non-canonical key** (§7G.12 D7/D19): a key that is not a canonical arg of the verb
   (`verbs.json`) ⇒ `<verb>: argument "<key>" not supported` (first in sorted code-point order),
   status `failed`, before any client is tried. A null/nil/None value is absent everywhere.
4. Try candidates in order. Before calling one, check the args against its `args(verb)` (§7G.2; a
   client without `args` accepts every canonical arg and requires the canonical required ones),
   before any request, spawn or key check:
   - a key it does not accept ⇒ the candidate is **skipped** (never called) with reason
     `<name>: argument "<key>" not supported` (first in sorted code-point order);
   - else a required arg missing ⇒ **skipped** with reason `<name>: missing required argument
     "<key>"` (first in canonical order).
   A skip is treated exactly like an `unavailable` error. This holds for **every** candidate,
   the first included (§7G.12 D19). Args are never dropped or rewritten for a candidate.
5. A called candidate's result is returned as is — success **or any error that is not
   `unavailable`** (bad prompt, HTTP 500, timeout, cancellation: no fall-through). An
   `unavailable` error moves on to the next candidate.
6. Every candidate skipped or `unavailable` ⇒ error status `unavailable`, message
   `media: no client available for "<verb>": ` + each candidate's reason (skip reason or error
   message), in candidate order, joined by `"; "`. This includes a single-client list.

Example: `createMedia([grok, openai])` with `video({prompt, seconds: 5})` — Grok does not accept
`seconds`, so it is skipped and OpenAI serves the call; with `foo: 1` the call fails at once with
`video: argument "foo" not supported`.

### 7G.4 Shared client config

One shape for every built-in client (port-native spelling: `intervalMs` / `interval_ms` /
`IntervalMs` …). Fields a client does not use are ignored.

| field | type | API clients | CLI clients |
|---|---|---|---|
| `model` | string | the model of the client's **primary verb** (table §7G.9) | passed as the CLI's `-m <model>` |
| `models` | `{verb: string}` | per-verb model override; wins over `model` and the default | – |
| `key` | string | default: the client's env var, read **at call time** | – |
| `url` | string | base URL override (trailing `/` trimmed) — any compatible server | – |
| `command` | string or [string] | – | argv prefix (a string is one executable, never shell-split); default the CLI's name |
| `loop.intervalMs` | int | poll interval; default per client (§7G.9) | – |
| `loop.timeoutMs` | int | job deadline from the start; default 600000 | run deadline; default 600000 |
| `loop.onProgress` | fn | progress callback when `ctx.progress` is absent | same |
| `gather.mode` | `url\|download\|inline` | default `download` (style clients: `url`) | default `download` |
| `gather.dir` | string | default `<os temp dir>/toolnexus-media`, created when missing | same |
| `gather.maxBytes` | int | default 104857600 (100 MiB) | same |
| `gather.keep` | bool | – | default `true`; `false` deletes the CLI's original after a successful copy |
| `httpClient` | port seam | the same HTTP-client injection seam as the LLM client | – |

`loop.*` values absent, `<= 0` or not a number ⇒ the default. For a style client, a positive
`loop.intervalMs` / `loop.timeoutMs` overrides every verb's `poll.intervalMs` / `poll.timeoutMs`.
A key is never logged and never appears in an error message.

### 7G.5 Gather — turning a provider result into `MediaFile`

A provider returns media in one of five shapes. `gather.mode` decides what the host gets:

| result shape | `url` | `download` | `inline` |
|---|---|---|---|
| bytes (HTTP body) | saved, as `download` | saved to `dir`: `path`, `url = "file://"+path` | `data` |
| base64 string | decoded, saved, as `download` | decoded, saved | `data` |
| `data:` URL | decoded, saved, as `download` | decoded, saved | `data` |
| `http(s)` URL | `url` as given | `GET`, saved | `GET`, `data` |
| local path (CLI) | `url = "file://"+path`, `path` (the CLI's own file) | copied to `dir`; `keep:false` then deletes the original | read, `data` |

- **mimeType.** Bytes: the provider's stated type (pinned per client). URL: extension table on the
  URL's path, else the kind default. Downloaded URL: the response `Content-Type` (parameters
  stripped) when present and not `application/octet-stream`, else as for a URL. `data:` URL: its
  own mime. Local path: extension table.
- **Saved file name** `<client>-<verb>-<unixMillis>-<seq><ext>`, `seq` a per-process counter from 1;
  `<ext>` (§7G.12 D22): for a file that came from a URL, the URL path's own extension when it has
  one (last segment, `.` + 1–5 ASCII letters/digits, lowercased); otherwise from the mime type:
  image/png `.png`, image/jpeg `.jpg`, image/webp `.webp`, image/gif `.gif`, video/mp4 `.mp4`,
  video/webm `.webm`, video/quicktime `.mov`, audio/mpeg `.mp3`, audio/wav · audio/x-wav ·
  audio/wave `.wav`, audio/ogg `.ogg`, audio/mp4 `.m4a`, audio/flac `.flac`, audio/aac `.aac`,
  text/plain `.txt`; `.bin` only for a mime type not in this table.
  `path` is absolute; `url` is `file://` + the absolute path, not percent-encoded.
- **Download** is a `GET` with **no** client headers (no key leaves the provider origin) — only the
  default `User-Agent` (§7G.12 D23) — follows
  §7G.8's redirect rules and the job deadline. Non-2xx ⇒ `<verb>: download failed: HTTP <status>`.
- **maxBytes.** Any saved or inlined file larger than `maxBytes` ⇒
  `<verb>: file exceeds gather.maxBytes (<maxBytes> bytes)` (a download: `<verb>: download failed: file exceeds …`, §7G.12 D14); a download stops reading at
  `maxBytes + 1`. `url` mode on a URL never reads it, so never checks.
- **Inline `data`** is standard padded base64 of the bytes; `url` and `path` are absent.

### 7G.6 Tools (tool face)

`media.tools()` returns one `Tool` (source `"media"`) per verb **any** client supports, in
`verbs.json` order, named per `verbs.json`. A tool's `inputSchema = {type:"object", properties,
required}` comes from the **first supporting client** (the one a call tries first): properties =
the canonical args it accepts, in canonical order where the port's schema type preserves key order;
`required` = its required args in canonical order (always present, possibly `[]`). Arg schemas:
`{type, description}`; arrays `{type:"array", items:{type:"string"}, description}`. Expected bytes:
`schemas.json`, `routing.json`. `createToolkit({ media })` registers them after A2A agent tools and
before `extraTools`; `toolkit.register(...media.tools())` is equivalent; enable/disable lists apply.

Execute ⇒ the §7G.3 call; never throws. Success:
`ToolResult{ isError:false, output, parts, metadata:{source:"media", verb, client, jobId?, status} }`
(`client` = the name of the client that served it; `jobId` only when the result has one;
`usage` = the result's `MediaUsage` only when it has one, §7G.12 D21).

- Media verbs: `output = "<word> ready: " + lines.join("\n")`, `word` = `image` | `video` |
  `audio` by the verb's kind (§7G.12 D2); a line is the file's `path`, else its `url`, else
  `inline <mimeType> <n> bytes` (url mode ⇒ the URL; download ⇒ the saved file's path).
  `parts` = one §1B part per file: `data` when the file has `data`; else `url` when the url is
  `http(s)`; else (local file) the file's bytes read now as `data`. A part never holds a path (§1B).
- **Model visibility.** Only **image** parts of a media tool result reach the model, emitted per
  §8A as today. Video (`file`) and `audio` parts of a `source:"media"` tool result are **never
  emitted** to the model (no placeholder, no warning): they go only into `toolCalls[].parts` and
  `RunResult.files`, and the model sees just `output`. Rationale: a base64 video in context is huge
  and most models cannot read it. Conformance: each success `tool` expectation's `modelParts`.
- Text verbs (`transcribe`, `cloneVoice`): `output = text`, no `parts` key.
- Any error ⇒ `ToolResult{ isError:true, output:<the error message> }`.

**Scheduling.** Every media tool is concurrency-safe for every argument set (§8 *Tool scheduling*).

### 7G.7 Style clients (the JSON style engine)

`loadMediaStyle(path)` reads one style file; `styleMediaClient(style, config?)` (port-native:
`NewStyleMediaClient`, `StyleMediaClient(...)`, `Toolnexus.Media.style_client/2`,
`style-media-client`) makes a `MediaClient` named `style.name ?? "style"` from a parsed style. It
uses `url`, `loop`, `gather` (default mode `url`) and `httpClient` from the config; `key`, when set,
is what `${<ENV>}` expands to for **every** `${…}` in the style's headers. The style format:

```
Style = {
  name?:          string                    // client name in messages; default "style"
  baseUrl:        string                    // trailing "/" trimmed before joining with a path
  headers?:       { [name]: string }        // "${VAR}" expands from the process env at call time
                                            // (unset ⇒ ""); values are never logged
  errorEnvelope?: { codePath, okValues: [json], messagePath? }
  verbs:          { [verb]: Verb }          // verb ∈ the seven of §7G.1
}
Verb = {
  mode:       "sync" | "async"
  kind:       "image" | "video" | "audio" | "text"
  start:      { method?: string = "POST", path: string }
  defaults?:  object                        // deep-copied, then args are written over it
  args:       { [normalisedArg]: dotPath }  // which canonical args this style accepts, and where
  required?:  [normalisedArg]               // extra required args, beyond canonical ∩ mapped
  idPath?:    dotPath                       // async only
  poll?:      { method?: "GET", path /* contains {id} */, statusPath, done: [string], failed: [string],
                errorPath?, intervalMs?: 5000, timeoutMs?: 600000 }   // async only
  resultPath: dotPath
}
```

A style client's `args(verb)` = the mapped canonical args; required = (canonical required ∩
mapped) ∪ `required`. A style that declares a verb outside the seven (e.g. the old `talking`) is a
style error at load: `style: unknown verb "<verb>"`.

**dotPath.** Segments split on `.`; a segment of only digits indexes an array. *Read*: missing ⇒
absent. *Write*: creates objects, and arrays when the next segment is numeric (padding with null).

**Engine (normative order).**

1. Arg checks (§7G.3). With several unsupported args, the error names the first in sorted order.
2. body = deep copy of `defaults`; each present arg is written at its dotPath; `providerOptions`
   (function face only, never the tool face) top-level keys overwrite the body last.
3. Start request: `start.method` to `baseUrl + start.path`, JSON body, `Content-Type:
   application/json`, style headers.
4. Every response: HTTP 402, or 429 with `quota`/`credit`/`billing`/`balance` ⇒ `unavailable` (§7G.2,
   `<name>: HTTP <status>: <body>`). Other non-2xx ⇒ error `HTTP <status>: <raw body text>`.
   Unparseable JSON ⇒ `<verb>: response is not JSON`. If `errorEnvelope` is set and the value at
   `codePath` is present and not JSON-equal to one of `okValues` ⇒ `API error <code>: <message>`
   (`message` = string at `messagePath`, else empty).
5. `sync` ⇒ the start response is the final response; `status = "completed"`.
6. `async` ⇒ jobId = value at `idPath`; absent ⇒ `<verb>: no job id at <idPath>`. Loop: wait
   `intervalMs`, request `poll.method` to `baseUrl + poll.path` with `{id}` replaced, read the
   status at `statusPath` (absent ⇒ ""), report progress. In `done` ⇒ final response, `status` = it.
   In `failed` ⇒ error `job <id> <status>: <msg>` (`msg` = string at `errorPath`), or
   `job <id> <status>` when absent/null/empty. **Any other status keeps polling.** After a
   non-terminal poll, if time since the first wait began ≥ `timeoutMs` ⇒
   `job <id> timed out after <timeoutMs>ms`. Cancellation stops the loop with the port's
   cancellation error.
7. Result: value at `resultPath`. `kind:"text"` ⇒ a string (or number, rendered) becomes
   `MediaResult.text`, `files = []`. Media kinds ⇒ a string or an array of strings (flattened,
   empty strings dropped), each a URL result gathered per §7G.5. Nothing found ⇒
   `<verb>: no result at <resultPath>`.
8. mimeType for a URL: extension of the URL path (query and fragment stripped, case-insensitive):
   png→image/png, jpg|jpeg→image/jpeg, webp→image/webp, gif→image/gif, mp4→video/mp4,
   webm→video/webm, mov→video/quicktime, mp3→audio/mpeg, wav→audio/wav, ogg→audio/ogg,
   m4a→audio/mp4, flac→audio/flac; else the kind default image/png, video/mp4, audio/mpeg.

### 7G.8 Edge rules (pinned after the first port; apply to every API client)

- **Headers** — client/style headers go on **every** request (start and polls); `Content-Type:
  application/json` only on requests with a JSON body. Polls send no body. Every media HTTP request
  (start, poll, download, input fetch) also sends `User-Agent: toolnexus/<version> (<port>)` unless
  the client/style headers set `User-Agent` (§7G.12 D23).
- **Job id** — only a non-empty string or an integral number counts; anything else (incl. `""`) ⇒ `no job id`.
- **Envelope code** rendering — string as-is, integral number as integer text, anything else JSON-encoded.
- **Media result** — arrays flatten to any depth; non-string and empty-string entries are dropped.
- **Text result** — a string (including `""`, e.g. silence) or a number is a result; absent/null/other ⇒ `no result`.
- **Absent `done`/`failed`** lists are empty (the job polls until timeout).
- **Number rendering** — a non-integral number (text result, envelope code) uses the shortest
  round-trip decimal form (`1.5`).
- **dotPath write through a scalar** — an existing non-container value on the path is replaced by
  an object (or an array, when the next segment is numeric).
- **Transport errors** (no HTTP status, e.g. connection refused) — `<verb>: <port's error message>`;
  not byte-fixed.
- **Redirects** — every port follows redirects itself, with one rule set:
  - Followed statuses: 301, 302, 303, 307, 308 **with** a `Location` header (resolved against the
    current URL). Any other 3xx, or one of these without `Location`, is a non-2xx response ⇒
    `HTTP <status>: <body>`.
  - Method: 301/302/303 after a request whose method is not GET/HEAD ⇒ the next request is **GET
    with no body** (and no `Content-Type`). 307/308 re-issue the **same method and body**.
  - Hop limit: at most **10** redirects are followed (11 requests). A redirect response after that ⇒
    error `<verb>: too many redirects`.
  - Headers: client headers are **never sent to a different origin** (scheme + host + port) than the
    origin of the client's base URL. A same-origin redirect keeps them; a cross-origin redirect —
    and any absolute URL a provider hands back (fal's `status_url`) on another origin — is
    requested **without** them.
  - Every hop is bounded by the same job deadline (Per-request timeout below).
  - Gap: a host-injected HTTP client that follows redirects on its own (e.g. a custom JS `fetch`
    that ignores `redirect: "manual"`, or the cljgo host's Go client) is outside these guarantees.
- **Per-request timeout** — every HTTP request (start, each poll, each download) is bounded by the
  time remaining until the job deadline: `timeoutMs` measured from the start request for async
  verbs; sync verbs use the verb's `poll.timeoutMs` if given, else the loop default. When the
  deadline expires the error is `job <id> timed out after <timeoutMs>ms`, or
  `<verb>: timed out after <timeoutMs>ms` when there is no job id yet; status `timeout`.
- **Poll status rendering** — the value at `statusPath` renders like the envelope code: string
  as-is, integral number as integer text, other number in shortest round-trip form; absent/other ⇒
  `""`. The rendered text is what progress reports, what appears in `job <id> <status>` errors,
  and what is matched against `done` / `failed`.
- **Empty dotPath** — `""` addresses the whole value for reads. An `args` entry mapped to `""` is a
  style error raised when the client is created/loaded: `style: empty path for argument "<key>"`.
- **Job id in a URL path** — `{id}` (and every id a built-in client puts in a path or query) is
  percent-encoded per RFC 3986: keep `A-Z a-z 0-9 - . _ ~`, encode every other UTF-8 byte as
  `%XX` (uppercase hex).
- **Echoed error bodies** — in `HTTP <status>: <body>` the body is capped at its first 1000 Unicode
  code points; when truncated, `…` (U+2026) is appended.
- **dotPath write through an array with a non-numeric segment** — the array is replaced by an
  object; never a crash.
- **dotPath write with a numeric segment through an existing object** — the object is kept and the
  segment is written as an ordinary string key (`"0"`).
- **Cancellation** — the function face raises the port's native cancellation error (status
  `cancelled`); the tool face returns `isError:true` with that error's message (not byte-fixed) —
  except **Python**, where `asyncio.CancelledError` must propagate.

### 7G.9 Built-in API clients

Each is code on the API base (§7G.8 rules, gather, unavailable mapping). `<url>` is the config
`url` or the default. **Live-verified** = one real call succeeded in a spike; everything else is
**implemented per the provider's docs, unverified** and is listed in the CHANGELOG as such.

| client (`name`) | key env, header | default url | verbs | primary model default | interval default |
|---|---|---|---|---|---|
| `A2EMediaClient` (`a2e`) | `A2E_API_KEY`, `Authorization: Bearer <key>` | `https://api.a2e.ai/api` | image, video, speech, talk | – | per style verb |
| `ElevenLabsMediaClient` (`elevenlabs`) | `ELEVENLABS_API_KEY`, `xi-api-key: <key>` | `https://api.elevenlabs.io` | speech, music, transcribe, cloneVoice | speech `eleven_flash_v2_5` | – |
| `OpenAIMediaClient` (`openai`) | `OPENAI_API_KEY`, `Authorization: Bearer <key>` | `https://api.openai.com/v1` | image, video, speech, transcribe | image `gpt-image-1-mini` | 5000 |
| `OpenRouterMediaClient` (`openrouter`) | `OPENROUTER_API_KEY`, `Authorization: Bearer <key>` | `https://openrouter.ai/api/v1` | image | image `google/gemini-2.5-flash-image` | – |
| `FalMediaClient` (`fal`) | `FAL_API_KEY`, `Authorization: Key <key>` | `https://queue.fal.run` | image, video | image `fal-ai/flux/schnell` | 500 |

Accepted args (`*` = required for that client):

| client | image | video | speech | music | transcribe | cloneVoice | talk |
|---|---|---|---|---|---|---|---|
| a2e | prompt\*, width, height, seed | prompt\*, image, seconds | text\*, voice | – | – | – | image\*, audio\* |
| elevenlabs | – | – | text\*, voice | prompt\*, seconds, instrumental | audio\*, language | name\*, samples\* | – |
| openai | prompt\*, width, height | prompt\*, seconds | text\*, voice | – | audio\*, language | – | – |
| openrouter | prompt\* | – | – | – | – | – | – |
| fal | prompt\*, width, height, seed | prompt\*, image, seconds, aspectRatio | – | – | – | – | – |

**A2E** — a style client over the embedded preset `examples/media-styles/a2e.json` (byte source;
ports embed it verbatim and assert the copy), named `a2e`, with built-in defaults (key env, gather
`download`). `key` (or `A2E_API_KEY` at call time) fills `${A2E_API_KEY}`; `url` replaces
`baseUrl`; `model`, when set, is written to the image body's `model_type`. Errors keep the style
engine's texts. image, video, speech live-verified (PR #123); **talk unverified**
(`POST /v1/talkingPhoto/start {name:"toolnexus", image_url, audio_url}`, poll
`/v1/talkingPhoto/{id}`, `data._id`, `data.result_url`).

**ElevenLabs**
- speech *(live-verified, incl. a cloned voice by name)*: voice absent ⇒ id `JBFqnCBsd6RMkjVDRZzb`.
  Otherwise first `GET <url>/v2/voices?page_size=100&search=<voice percent-encoded>` ⇒ JSON
  `{voices:[{voice_id, name}]}` (snake_case); the first entry whose `name` equals `voice` (ASCII
  case-insensitive) or whose `voice_id` equals it wins; else, when `voice` is 20 characters with no
  space, it is used as the id; else error `speech: voice "<voice>" not found`. Then
  `POST <url>/v1/text-to-speech/<id>?output_format=mp3_22050_32` body
  `{"text": text, "model_id": model}` ⇒ **bytes**, `audio/mpeg`. jobId = the response header
  `request-id` when present.
- music *(unverified)*: `POST <url>/v1/music?output_format=mp3_44100_128` body
  `{"prompt": prompt, "music_length_ms": seconds*1000 (default 10000)}` plus
  `"force_instrumental": true` when `instrumental` is true ⇒ bytes, `audio/mpeg`.
- transcribe *(unverified)*: `POST <url>/v1/speech-to-text` multipart: field `model_id=scribe_v1`,
  then `language_code=<language>` when given, then file part `file` ⇒ JSON `text` ⇒ `MediaResult.text`.
- cloneVoice *(unverified)*: `POST <url>/v1/voices/add` multipart: field `name`, then one file part
  `files` per sample in order ⇒ JSON `voice_id` ⇒ `MediaResult.text`.

**OpenAI** (`url` points it at any OpenAI-compatible server)
- image *(live-verified)*: `POST <url>/images/generations` body `{"model", "prompt", "n": 1,
  "size": "<w>x<h>"}` — size default `1024x1024`; with only one of width/height the other equals
  it — plus `"quality": "low"` when the model starts with `gpt-image`. Response `data[]`: an entry's
  `b64_json` ⇒ base64 result, mime from top-level `output_format` (`png`→image/png,
  `jpeg`→image/jpeg, `webp`→image/webp, absent/other→image/png); else its `url` ⇒ URL result.
  Empty or absent `data` ⇒ `image: no result at data`.
- speech *(unverified)*: `POST <url>/audio/speech` body `{"model": models.speech ??
  "gpt-4o-mini-tts", "input": text, "voice": voice ?? "alloy"}` ⇒ bytes, `audio/mpeg`.
- transcribe *(unverified)*: `POST <url>/audio/transcriptions` multipart: `model=<models.transcribe
  ?? gpt-4o-mini-transcribe>`, `language` when given, file part `file` ⇒ JSON `text`.
- video *(unverified)*: `POST <url>/videos` body `{"model": models.video ?? "sora-2", "prompt",
  "seconds": "<seconds ?? 4>"}` (a **string**) ⇒ `{id}` = jobId. Poll `GET <url>/videos/<id>` ⇒
  `status`: `completed` done; `failed` ⇒ `job <id> failed: <error.message>` (or `job <id> failed`);
  anything else keeps polling. Then `GET <url>/videos/<id>/content` ⇒ bytes, `video/mp4`.

**OpenRouter** — image *(live-verified)*: `POST <url>/chat/completions` body `{"model",
"modalities": ["image","text"], "messages": [{"role":"user","content": prompt}]}`. For each
`choices[]`: `message.content` (string) is appended to `text`; each `message.images[].image_url.url`
is a `data:` URL result, or a URL result when it is not a data URL. jobId = `id`. `text` is set
only when non-empty. No image ⇒ `image: no image in response`, plus `: <text capped 200>` when
text is non-empty. Video/audio are not built in (no spike).

**fal** — the queue API for any hosted model id:
- Submit `POST <url>/<model>` JSON input ⇒ `{request_id, status_url, response_url}`; jobId =
  `request_id` (absent URLs are built per §7G.12 D10). Poll `GET <status_url>`: `status == "COMPLETED"` done; a non-empty `error` ⇒
  `job <request_id> failed: <error>`; anything else (`IN_QUEUE`, `IN_PROGRESS`, …) keeps polling
  and is reported. Then `GET <response_url>` ⇒ result URLs, in this order: `images[].url`,
  `image.url`, `video.url`, `audio.url`, `audio_file.url`. None ⇒ `<verb>: no result in response`.
  `status_url` / `response_url` follow the origin rule of §7G.8.
- image *(live-verified on `fal-ai/flux/schnell`)*: input `{"prompt", "num_images": 1}`; when the
  model contains `schnell`, `"image_size": "square", "num_inference_steps": 4`; width/height ⇒
  `"image_size": {"width", "height"}` (overrides `square`; a missing one equals the other);
  seed ⇒ `"seed"`.
- video *(unverified)*: model = `models.video`, else `fal-ai/kling-video/v2.1/standard/image-to-video`
  when `image` is given, else `fal-ai/kling-video/v2.1/standard/text-to-video`; input
  `{"prompt", "duration": "<seconds ?? 5>"}` (a string), `image` ⇒ `"image_url"`,
  aspectRatio ⇒ `"aspect_ratio"`.

`providerOptions` (function face) overwrite the JSON body's top-level keys last, or add/replace
multipart fields; never on the tool face.

### 7G.10 CLI clients

`CliMediaClient` runs a vendor's official CLI **once**, in its documented headless mode,, reads its JSON-lines stdout,
and collects files. ACP is not used (ADR 0037). One run, normative:

1. Make a fresh temp dir `cwd`. Spawn `command ++ client argv` with working dir `cwd`, the process
   env plus the client's fixed env, **stdin closed/empty**, stderr drained and discarded. Spawn
   failure ⇒ `unavailable` `<client>: cannot start "<command[0]>"`.
2. Read stdout line by line (lines up to 64 MiB). A line that is not a JSON object is ignored.
   Each object goes through the client's `parse` ⇒ `{session?, text?, paths[], error?, status?}`:
   `session` sets jobId (last wins), `text` is appended, `paths` are collected, `error` replaces the
   last error, `status` is reported as progress.
3. Cancellation (`ctx.signal`) or the deadline (`loop.timeoutMs`) **kills the process** (the whole
   process group where the port can) and stops reading: status `cancelled` (native cancellation
   error) or `timeout` (`<client>: timed out after <timeoutMs>ms`).
4. After exit, candidate files in order: parsed `paths` (event order); then absolute paths in the
   collected text matching `/[^\s"'()\[\]]+\.(png|jpe?g|webp|gif|mp4|mov|webm|mp3|wav)`
   (extension ASCII case-insensitive, scan order); then the client's `folder(session)` entries
   (non-recursive, sorted by name), when it has one and a session is known. Duplicates (same
   string) and anything that is not an existing regular file are dropped.
5. **Wrong-kind guard**: keep only files whose extension-table mime matches the verb (`image` ⇒
   `image/*`, `video` ⇒ `video/*`). Kept files are gathered as local paths (§7G.5) ⇒ `completed`,
   regardless of the exit code.
6. None kept: the last `error` set ⇒ the client's unavailable matcher; match ⇒ `unavailable`,
   else `failed` `<client>: no <verb>: <error capped at 400 code points + "…">`. No error ⇒
   `failed` `<client>: no <verb> file in the run (exit code <n>)`, plus `: <text capped 300>` when
   the text is non-empty.
7. Remove `cwd` (after any copy-out).

The client's `model` becomes `-m <model>` (agy: `--model <model>`); the prompt is the client's
template with `{prompt}` replaced by the **folded prompt** below. CLI clients accept: image —
`prompt*`, `width`, `height`, `aspectRatio`; video — `prompt*`, `seconds`, `aspectRatio`. Any other
arg (e.g. `seed`) ⇒ the §7G.3 / D19 unsupported-arg skip.

**Size-hint folding** (pinned 2026-11-08, consumer report): a CLI takes no size flags, so the
hints become prompt text. `folded = prompt`, then, if any hint is present, `" (" + hints.join(", ") + ")"`
where `hints` are the present args in `verbs.json` order rendered: `width` ⇒ `width <n> px`,
`height` ⇒ `height <n> px`, `seconds` ⇒ `about <n> seconds long`, `aspectRatio` ⇒
`aspect ratio <v>` (values as `argText`: string as-is, integral number as integer text). Example:
`{prompt:"a red apple", width:1024, aspectRatio:"16:9"}` ⇒ `a red apple (width 1024 px, aspect ratio 16:9)`.
Cases `grok_size_hints_folded_into_prompt`, `grok_video_seconds_and_aspect_folded`, `codex_aspect_folded`.

**Grok** (`GrokMediaClient`, `grok`; image *live-verified*, video *live-verified after opting in*,
see below). Command default `grok`. Argv: `-p <prompt> --cwd <cwd> --output-format streaming-json
--yolo --no-auto-update`, then `-m <model>` when set. Fixed env:
`GROK_CONFIG={"features":{"image_gen":true,"video_gen":true}}`. Templates:
- image: `Generate exactly one image with your image generation tool: {prompt}. Do not write code. Reply only with the file path.`
- video: `Generate exactly one video with your video generation tool: {prompt}. Do not write code. Reply only with the file path.`

Parse by `type`: `text` ⇒ text `data`; `tool_call` ⇒ status `tool <toolName>`;
`tool_call_update` with a non-empty string `status` ⇒ status `tool <status>`; when `completed`,
`rawOutput.path` (non-empty string) is a path; when `failed`, error = `rawOutput.message`, else the
compact JSON of `rawOutput` with keys sorted (§7G.12 D15); `end` ⇒ session `sessionId`, status `end <stopReason>`, and `usage` from its
`usage.input_tokens` / `usage.output_tokens` / `total_cost_usd` / `total_cost_usd_ticks` (§7G.12 D21); `error` ⇒ error
`message`. Unavailable matcher (ASCII case-insensitive): `zero data retention` ⇒ the fixed message
`grok: <verb> blocked by Zero Data Retention — run /privacy and opt in, or configure ZDR video storage (docs/media#grok-video-zdr)`;
`usage limit` ⇒ `grok: <error capped 400>`. The client **never edits the user's Grok settings**.

*Grok video and ZDR.* Grok's video tools obey the account's coding-data setting, not the API
console. Under Zero Data Retention (Opt out in `/privacy`) the video tool fails and Grok often ends
the turn normally with only a still image — the wrong-kind guard turns that into the `unavailable`
above, and `createMedia` falls through to the next video client. Fix: run `grok`, `/privacy`, Opt
in, restart `grok` (xAI may then retain and train on CLI coding data); a user bucket in
`~/.grok/managed_config.toml` is documented by xAI but did not work on a personal account
(ADR 0037). The docs media page carries these steps under the anchor `grok-video-zdr`.

**Codex** (`CodexMediaClient`, `codex`; image *live-verified*). Command default `codex`. Argv:
`exec --json --skip-git-repo-check -s workspace-write`, then `-m <model>` when set, then the
prompt as the last argument. Template:
`Generate exactly one image with your built-in image generation tool: {prompt}. Do not write code or use scripts. Reply only with the absolute path where the image was saved.`
Parse by `type` (every line's `type` is reported as status): `thread.started` ⇒ session
`thread_id`; `item.completed` with `item.type == "agent_message"` ⇒ text `item.text`; `error` /
`turn.failed` ⇒ error = `message`, else `error.message`, else the raw line. No event carries the
file: it comes from the text scan and `folder(thread) = $CODEX_HOME/generated_images/<thread>`
(`CODEX_HOME` from the process env, default `<home>/.codex`). Unavailable matcher: `usage limit`
or `quota` ⇒ `codex: <error capped 400>`.

**Google Antigravity** (label `agy`, `agy`; image *live-verified* with agy 1.4.12, 2026-11-08).
Command default `agy`. Argv: `-p <prompt> --output-format stream-json --dangerously-skip-permissions`,
then `--model <model>` when set. Template:
`Generate exactly one image with your image generation tool: {prompt}. Do not write code. Reply only with the absolute path where the image was saved.`
Parse by `event`: `init` ⇒ session `conversation_id`, status `init`; `step_update` with
`step_update.tool_name` and `.state` ⇒ status `tool <name> <state>`; `result` ⇒ session
`result.conversation_id`, text `result.response`, status `result <status>`, usage from
`result.usage.input_tokens` / `output_tokens`; when `result.status != "SUCCESS"`, error =
`result.error` (string), else `result.error.message`, else the text, else the compact sorted JSON of
`result`; `error` ⇒ error `message`. A `SUCCESS` result whose text contains `quota` or `resource_exhausted`
(ASCII case-insensitive) also sets error = the text: live, agy reports an exhausted image quota
that way and saves no file. No event carries the file (agy delegates to an
`image-generator` subagent); it comes from the text scan, then `folder(conv) =
<home>/.gemini/antigravity-cli/brain/<conv>`. Unavailable matcher: `quota` or `usage limit` ⇒
`agy: <error capped 400>` (live-verified 2026-11-08: `429 RESOURCE_EXHAUSTED`).

**Permissions.** Each preset runs headless with no interactive prompt: Grok `--yolo`, agy
`--dangerously-skip-permissions`, Codex `exec -s workspace-write` (sandboxed: it can write its image
into `$CODEX_HOME`, so no bypass flag is used).

### 7G.10a CLI presets as styles (ADR 0042)

`loadMediaStyle(pathOrPreset, config?)` also takes a **built-in preset** name; the result is a
style backed by the CLI client above with `config` (§7G.4). Preset names are the byte contract,
spelled per port as an enum/constant (`MediaStyle.XaiGrokCli`, `MediaStyleXaiGrokCli`,
`MediaStyle.XAI_GROK_CLI`, …) — an owner-accepted exception to "no vendor names in the public API":

| preset | client | verbs |
|---|---|---|
| `xai-grok-cli` | Grok | image, video |
| `openai-codex-cli` | Codex | image |
| `google-agy-cli` | Google Antigravity (`agy`) | image |
| `xai-grok-cli-mock`, `openai-codex-cli-mock`, `google-agy-cli-mock` | the same client, mocked | same as the preset |

A **mock** preset is the same client (label, verbs, args, folding, errors) that never starts a
process: it writes `<gather.dir or <tmp>/toolnexus-media>/<label>-mock-<verb>.<png|mp4>` (absolute)
holding the bytes `toolnexus mock <verb>`, gathers it like a CLI file (§7G.5), and returns
`text` = the exact templated prompt, `jobId` `mock`, status `completed`. Use it to test code
written against a real preset without a CLI, an account or a network.

`generateMedia(style, verb, args, config?)` is one-shot sugar for
`createMedia(loadMediaStyle(style, config)).generate(verb, args)` — same results and errors. Its
shell twin is the Go CLI `toolnexus media <verb> --style <preset|file> --prompt … [--aspect-ratio]
[--width] [--height] [--seconds] [--model] [--out dir] [--timeout-ms]`, which prints each file's
path (or URL) per line and exits non-zero with the error on stderr.

Docs and examples use **one** style per `createMedia`. A list still routes as §7G.3 describes, but
fall-through between CLI presets is not advertised.

Conformance: `cli.json` cases with `style`, `oneShot`, and `verbCases` (verbs, tool names and the
unsupported-verb error for each preset, mock and an HTTP style mixed with presets).

### 7G.10b Availability, file names, who served it

- **`style.available()`** (idiomatic: `Available(ctx)`, `available()`, `AvailableAsync`) answers
  `{installed, loggedIn, reason}` in well under a second, generating nothing and reading no
  secret. CLI preset: `installed` = the command (config `command[0]`, else the CLI name) is found
  (on `PATH`, or as a path); `loggedIn` = the CLI's own login file **exists** — grok
  `~/.grok/auth.json`, codex `$CODEX_HOME/auth.json` (default `~/.codex/auth.json`), agy
  `~/.gemini/antigravity-cli/antigravity-oauth-token`. Reasons, byte-exact:
  `<label>: "<cmd>" not found on PATH` · `<label>: installed, not logged in (<file> missing)` ·
  `<label>: installed, logged in (<file> present)`. Mock preset: `{true, true, "<label>: mock"}`,
  or `{false, false, "<label>: mock set unavailable by TOOLNEXUS_MEDIA_MOCK_AVAILABLE=0"}` when that
  env var is `0`. HTTP style: `installed` true; `loggedIn` = config `key` set (`<name>: key from
  config`) or every `${VAR}` in its headers set (`<name>: env present`), else
  `<name>: <VAR> is not set` (first missing, sorted). `<name>` = the style's `name`, else `style`.
- **`gather.name`** — when set, saved files are `<slug><ext>`, then `<slug>-2<ext>`, `<slug>-3<ext>`…
  (the first name not already in the folder). `slug` = the name with every byte outside
  `[A-Za-z0-9._-]` replaced by `-`, then leading `.` and `-` removed; empty ⇒ the default naming.
- **`MediaResult.style`** — who served the call: the preset id (`xai-grok-cli`, …) for a preset,
  the style's `name` (else `style`) for an HTTP style, the client's `name` for any other client.
  **`MediaResult.model`** — the configured model for the verb (`models[verb]`, else `model`) of a
  loaded style, when set; omitted otherwise, never guessed. **`usage`** stays exactly what the
  provider or CLI reported (D21); no price is ever estimated.

### 7G.11 Hermetic conformance

- **API cases** (`cases.json`, `clients.json`, `routing.json`): an in-process fake HTTP server
  serves `script[]` in order (the last entry repeats). An entry is `{status, body (JSON) |
  rawBody (text) | bodyBase64 (bytes), headers?}`; `{server}` is substituted in URLs, header
  values and any JSON string. Every request is recorded (method, path exactly as sent incl. query,
  JSON body or parsed multipart parts, headers). `{dir}` = a fresh temp dir the harness passes as
  `gather.dir`; `{inputs}` = a temp dir where the harness first writes `inputFiles`
  (`name → base64`). `env` is set and `unsetEnv` removed for the case.
- **CLI cases** (`cli.json`) spawn the portable fake CLI `conformance/media/fake-cli/fake-cli.sh`
  with **`/bin/sh`** (Linux/macOS; Windows is not run): the client's `command` is
  `["/bin/sh", "<abs>/fake-cli.sh", "<fixture.jsonl>", "<out>"]`, so the fake needs no env. It
  records its argv to `<out>/argv.txt` (one per line), its working dir to `<out>/cwd.txt` and
  `$GROK_CONFIG` to `<out>/env-GROK_CONFIG.txt`, then replays the fixture (see `fake-cli/README.md`).
  Grok fixture lines use the live headless `streaming-json` shapes; the `end` line is
  `{"type":"end","stopReason":…,"sessionId":…,"usage":{"input_tokens":N,"output_tokens":N},"num_turns":N,"total_cost_usd":X,"total_cost_usd_ticks":N}`
  (case `grok_usage_from_end_event`, live-verified).
- **File results** are asserted as `saved: {bytesBase64, ext}` — the file is under `{dir}`, named
  `^<client>-<verb>-[0-9]+-[0-9]+<ext>$`, `url == "file://" + path`, and holds exactly those bytes.

### 7G.12 Edge rules (pinned after the first ports)

Pinned 2026-11-03 after seven ports implemented §7G.1–§7G.11 and disagreed where the text was
silent. Each rule names its case(s); where a rule and an earlier paragraph differ, **this rule
wins**.

- **D1 fal poll order** — `status == "COMPLETED"` ⇒ done (an `error` field is ignored); else a
  non-empty `error` ⇒ `job <request_id> failed: <error>`; else keep polling. Cases
  `fal_completed_ignores_error_field`, `fal_error_field_while_in_progress_is_failed`.
- **D2 Ready word** — the tool output's `<word> ready:` comes from the **verb's** kind (image ⇒
  `image`; video, talk ⇒ `video`; speech, music ⇒ `audio`), never from the files' types or mimes.
- **D3 `MediaFile.type`** comes from the verb's kind (image ⇒ `image`, video/talk ⇒ `file`,
  speech/music ⇒ `audio`); `mimeType` still comes from the file (§7G.5). Cases
  `kind_word_and_type_from_verb_not_file`, `speech_kind_audio_from_verb_not_file`.
- **D4 Every text cap** (OpenRouter text 200, CLI text 300, CLI/tool error 400, echoed bodies 1000)
  counts Unicode code points and appends `…` (U+2026) **only when it truncated**. Cases
  `openrouter_no_image_text_capped_200`, `openrouter_no_image_text_exactly_200_not_capped`,
  `grok_text_capped_300`, `grok_tool_error_capped_400`, `codex_error_exactly_400_not_capped`.
- **D5 Downloads and input fetches are never `unavailable`.** The 402 / quota-429 rule of §7G.2
  applies only to the provider's API requests. A result download keeps
  `<verb>: download failed: HTTP <status>`; an input fetch is `<verb>: cannot read "<ref>": HTTP
  <status>` (status `failed`). Cases `download_402_is_failed_not_unavailable`,
  `download_429_quota_is_failed_not_unavailable`, `input_fetch_402_is_failed_not_unavailable`,
  `input_fetch_429_billing_is_failed_not_unavailable`.
- **D6 Style `args()`** = only the **canonical** args of the verb that the style maps (plus its
  `required`). A style may map a non-canonical name (it stays loadable), but that name is not an
  accepted arg and never appears in a tool schema. Case `style_noncanonical_mapped_arg_is_not_accepted`.
- **D7 Non-canonical arg keys** (amended by D19) — a key that is not a canonical arg of the verb
  is accepted by **no** client (a client without `args()` accepts the canonical args only), so it
  fails the call at once: `<verb>: argument "<key>" not supported`, status `failed`, no client
  called. A canonical key a client does not accept is D19's skip. Cases
  `client_without_args_rejects_non_canonical_key`, `builtin_client_rejects_non_canonical_arg`,
  `non_canonical_key_plain_error_even_with_fallbacks`.
- **D8 Model visibility** — only `image` parts of a media tool result reach the model; no other
  part, **text parts included** (§7G.6).
- **D9 No image parts** — when a media tool result emits no image part, every message style
  (Anthropic included) sends the plain `output` string as the tool-result content: no empty content
  array, no placeholder. Asserted where `modelParts` is `[]` (each file's `_doc`).
- **D10 fal URLs** — when the submit response lacks `status_url` / `response_url`, use
  `<url>/<model>/requests/<id>/status` and `<url>/<model>/requests/<id>` (id percent-encoded,
  §7G.8). Case `fal_missing_status_and_response_url_builds_them`.
- **D11 `models.<verb>`** overrides `model` and the default for that verb on **every** built-in
  client (ElevenLabs speech/transcribe, OpenAI speech/transcribe/video, fal video, …); defaults
  are unchanged. Cases `elevenlabs_transcribe_models_override`, `elevenlabs_speech_models_beats_model`,
  `openai_transcribe_models_override`.
- **D12 Deadline vs cancel** — the effective deadline (earlier of `ctx.deadline` and
  `loop.timeoutMs`) expiring is status `timeout`: `job <id> timed out after <ms>ms`, or
  `<verb>: timed out after <ms>ms` with no job id (CLI: `<client>: timed out after <ms>ms`);
  `<ms>` is byte-fixed only when it comes from `loop.timeoutMs`. Only an explicit cancel
  (`ctx.signal`) is `cancelled`. Cases `caller_deadline_is_timeout_not_cancelled`,
  `grok_caller_deadline_is_timeout`.
- **D13 Missing-result texts** — every API client says `<verb>: no result at <path>` and
  `<verb>: no job id at <path>`, `<path>` being the provider field: `transcribe: no result at text`,
  `cloneVoice: no result at voice_id`, `image: no result at data` (OpenAI), `video: no job id at id`
  (OpenAI), `<verb>: no job id at request_id` (fal). fal's `<verb>: no result in response` and
  OpenRouter's `no image in response` stay. Cases `elevenlabs_transcribe_no_text`,
  `elevenlabs_clone_voice_no_voice_id`, `openai_transcribe_no_text`, `openai_video_no_job_id`,
  `fal_no_request_id`.
- **D14 maxBytes texts** — an input over `gather.maxBytes` ⇒ `<verb>: cannot read "<ref>": file
  exceeds gather.maxBytes (<n> bytes)` (a local file is checked before any request); a download
  over it ⇒ `<verb>: download failed: file exceeds gather.maxBytes (<n> bytes)`; a saved/inlined
  provider body keeps `<verb>: file exceeds gather.maxBytes (<n> bytes)`. Enforced **regardless of
  an injected HTTP client**: read at most `maxBytes + 1` bytes and stop (use `Content-Length` to
  stop early when present); an oversize body is never accepted. Cases
  `input_file_exceeds_max_bytes_no_request`, `input_url_exceeds_max_bytes`,
  `download_exceeds_max_bytes`, `gather_max_bytes_exceeded`.
- **D15 Grok failed tool, no message** — the error text is `rawOutput` as compact JSON (no
  whitespace) with object keys sorted by code point at every depth; array order kept. Case
  `grok_failed_raw_output_keys_sorted`.
- **D16** — *superseded by D19*: a missing required arg skips **every** candidate, the first
  included; there is no first-client special case. Cases
  `fall_through_skips_candidate_missing_required_arg`,
  `fall_through_missing_required_arg_joins_unavailable`, `client_declared_required_arg`.
- **D17 CLI working dir** — the dir passed to the CLI (`--cwd`, spawn cwd) is the **realpath** of
  the temp dir (macOS `/var` ⇒ `/private/var`); `cli.json`'s `{cwd}` compares byte for byte with
  the fake's `pwd -P`.

- **D19 Fall-through on unsupported args** (pinned 2026-11-04 from live example runs) — a
  candidate that does not accept a canonical arg, or lacks a required one, is skipped like
  `unavailable` (never called) with reason `<name>: argument "<key>" not supported` /
  `<name>: missing required argument "<key>"`; every candidate, the first included (§7G.3). All
  skipped/unavailable ⇒ `media: no client available for "<verb>": <reasons joined "; ">`, status
  `unavailable`. A non-canonical key stays D7's plain `failed` error. Replaces the earlier "check
  the args against the first client" rule, the `… not supported by <client>` / `by this style`
  texts, the `is required` failed error, and fall-through arg dropping. Cases
  `first_candidate_rejects_arg_falls_to_next`, `every_candidate_rejects_an_arg_joined`,
  `skipped_and_unavailable_reasons_join_in_order`, `candidate_not_accepting_arg_is_skipped_after_unavailable`.
- **D20 Local path on run files** — `MediaFile.path` (absolute) is set whenever gather has a local
  file (download mode, any saved base64 / bytes / `data:` result, CLI copy-out, CLI url mode). The
  matching `RunResult.files` entry carries the same `path` in all 8 ports. Parts and anything sent
  to a model or over A2A never contain a path (§1B). Conformance: `runFilePath` (each file's
  `_doc`), asserted within the tool face; in `url` mode a CLI file's `path` is the CLI's own
  absolute file, not under `{dir}`.
- **D21 Usage** — `MediaResult.usage` and the tool's `metadata.usage` are filled only from what the
  provider returns, never estimated: OpenAI images `usage.input_tokens` / `usage.output_tokens` ⇒
  `inputTokens` / `outputTokens`; OpenRouter `usage.prompt_tokens` / `usage.completion_tokens` /
  `usage.cost` ⇒ `inputTokens` / `outputTokens` / `costUsd`; Grok CLI headless `end` event
  `usage.input_tokens` / `usage.output_tokens` / `total_cost_usd` ⇒ `inputTokens` / `outputTokens` /
  `costUsd`, and `total_cost_usd_ticks` (1 tick = 1e-10 USD) ⇒ `raw.total_cost_usd_ticks` verbatim,
  **never converted** (live-verified: stdout carries no `costUsdTicks`). Every
  other client: no `usage`. A field the provider omits is absent; no fields ⇒ no `usage` key. There
  is **no run-level sum** of media usage in v1 (`RunResult.usage` stays LLM tokens only). Cases
  `openai_image_usage`, `openrouter_image_usage_cost`, `grok_usage_from_end_event`,
  `usage_passes_through_to_tool_metadata`; `noUsage` elsewhere.
- **D22 Saved-file extension** — URL path extension first, then the mime table of §7G.5, `.bin`
  only for an unknown mime. Cases `download_ext_from_url_extension`,
  `download_ext_wav_from_x_wav_mime`, `download_ext_aac_from_mime`, `download_ext_unknown_mime_is_bin`.
- **D23 User-Agent** — every media HTTP request (start, poll, download, input fetch) sends
  `User-Agent: toolnexus/<version> (<port>)`, `<version>` the package version and `<port>` one of
  `js python golang java csharp elixir clojure rust`, unless the client/style headers set a
  `User-Agent` (then that value, unchanged). A **download** sends that client/style `User-Agent`
  only when the download URL is on the client's base-URL origin (scheme + host + port, as §7G.8);
  a download on any other origin sends the default toolnexus UA, matching §7G.5's no-client-headers
  rule. CDNs reject requests without one (A2E CloudFront 403).
  Conformance: `expectHeaderPatterns`. Cases `user_agent_on_start_poll_and_download`,
  `style_user_agent_default_on_start_and_poll`, `style_user_agent_header_overrides`.

### 7G.13 Not in v1

Provider-side job cancellation, webhooks, price quotes, a run-level sum of media `usage` (§7G.12 D21), §10 suspension for long jobs, streaming
`file` events, ComfyUI, a generic ACP media client, Replicate (reachable through a custom client),
Gemini/Grok-API/Seedance/Kling/Runway direct clients, OpenRouter video/audio, image editing.
Tracked in `openspec/changes/add-media-clients`.

---

## 8. Unified LLM client (the host loop)

The payoff: give it a plain base URL + a "style", and it runs the whole tool-calling
agent loop against a `Toolkit`.

```
client = createClient({
  baseUrl,            // "https://openrouter.ai/api/v1" or "https://api.anthropic.com"
  style,              // "openai" | "anthropic"
  model,
  apiKey?,            // from env if omitted (OPENAI_API_KEY / ANTHROPIC_API_KEY / OPENROUTER_API_KEY)
  headers?,           // extra headers
  systemPrompt?,      // prepended to the toolkit's skillsPrompt()
  maxTurns?,          // default 10
})

client.run(prompt, { toolkit }) -> RunResult
```

`prompt` is a **string or a list of `ContentPart`** (§1B), in that same first position so the
caller's text/image ordering is preserved — ordering is semantic to a model. Given a string the
assembled user message is **byte-identical** to a pre-0.17 port. Each port expresses the
either/or in its own idiom (a widened parameter, an overload, a named sibling, or value
dispatch); what is normative is the position and the byte-identical string path.

`RunResult` carries the full outcome + telemetry:
```
RunResult {
  text:          string        // final assistant answer
  messages:      [...]          // full transcript
  toolCalls:     [{ name, args, output, isError, metadata, parts? }]   // every call + its result;
                                                                      // parts present iff the ToolResult had parts
  files:         [{ type, mimeType, url?, data?, name?, path?, from, callId }] // every non-text part produced
                 // by tool calls this run (any source: media, MCP, built-in file reads…), in call order;
                 // from = tool name, callId = the model's tool-call id; name present iff the part had one.
                 // path (absolute) iff the part came from a media file with a local path (§7G.12 D20);
                 // it is carried port-internally, never inside a part or anything sent to a model.
                 // Always present ([] when none). The final `text` never gets markup for them (§7G).
  toolCallCount: number         // = toolCalls.length
  turns:         number         // LLM round trips
  usage:         { promptTokens, completionTokens, totalTokens }  // summed across turns
  model:         string
}
```
Token usage is summed from each response's `usage` (OpenAI `prompt/completion/total_tokens`;
Anthropic `input_tokens`→prompt, `output_tokens`→completion). `metadata` on each tool call is
the tool result's metadata (e.g. MCP `server`, HTTP `status`).

Loop (identical for both styles, only wire-format differs):
1. system = `systemPrompt + "\n\n" + toolkit.skillsPrompt()`, then the user prompt.
2. Call the endpoint with the toolkit's tool schema for that style
   (`toOpenAI()` for `"openai"`, `toAnthropic()` for `"anthropic"`).
3. If the model returned tool calls: run each via `toolkit.execute(name, args)`, append the
   results in the provider's tool-result shape, go to 2.
4. No tool calls ⇒ return the final assistant text (and the transcript).
5. Stop after `maxTurns`.

- **openai style** → `POST {baseUrl}/chat/completions`, `Authorization: Bearer <key>`,
  tools = `toOpenAI()`, tool results as `{role:"tool", tool_call_id, content}`.
- **anthropic style** → `POST {baseUrl}/messages` (append `/v1` only if not already present),
  headers `x-api-key` + `anthropic-version: 2023-06-01`, tools = `toAnthropic()`, tool
  results as a `user` message with `tool_result` content blocks.

This makes "bring any OpenAI- or Anthropic-style endpoint + point at mcp.json/skills =
working agent" a few lines in any of the three languages.

### Tool scheduling (change `add-tool-concurrency`)

The tool calls of one model response do not all run at once. Each call is **concurrency-safe**
or **unsafe**, decided per call (name + parsed arguments):

1. A tool MAY carry its own predicate `concurrencySafe(args) -> bool` (idiomatic name per port);
   when present it decides.
2. Otherwise a tool is safe **only** when its `ToolHints` say `readOnly`. A tool with no hints is
   **unsafe** (conservative: an unlabelled native, HTTP or MCP tool may write).
3. With tool tiers on, `tool_search` is safe and `call_tool` takes the safety of the tool it
   names (with its `arguments`). An unknown tool is unsafe.
4. Built-ins follow their hints: `read`, `grep`, `glob`, `webfetch`, `websearch`, `question`,
   `todowrite`, `bash_output` are safe; `bash`, `write`, `edit`, `apply_patch`,
   `notebook_edit`, `kill_shell` are unsafe.
5. Two library tools set the predicate to always-safe: **relay tools** (the host executes them,
   and every relay call of a turn surfaces in one Request, §10) and the §7D **`task`** tool (each
   subagent is isolated, and the runtime's own per-parent concurrency gate schedules the children).

The calls, in the order the model emitted them, are split into consecutive runs. A run of safe
calls executes concurrently, at most **`maxToolConcurrency`** at once. An unsafe call waits for
every earlier call to finish, runs **alone**, and no later call starts until it finishes. Results,
`RunResult.toolCalls`, and the transcript keep the **emitted order**, exactly as before; the
schedule changes timing only. Suspension is unchanged: when several calls suspend, the first in
emitted order wins (§10).

`maxToolConcurrency` is a client option (also on the in-process client). Resolution: a positive
option value wins; else the environment variable **`TOOLNEXUS_MAX_TOOL_CONCURRENCY`** when it
parses as a positive integer; else **10**. Zero, negative or non-numeric values fall back. The
schedule applies in every loop that runs tools: `run` and `stream`, both styles, the resume paths
(`runWithAnswer` / `askWithAnswer`), and §7D agent runs (they run through this loop).

Before this change every call of a response ran concurrently with no cap, so two `write` calls on
one file could race. A host that relied on unlabelled tools running in parallel marks them
`readOnly` or gives them a predicate.

### Stop-reason recovery (change `add-stop-reason-recovery`, opt-in)

`ClientOptions.stopRecovery` (idiomatic spelling per port: `stopRecovery` / `stop_recovery` /
`StopRecovery` / `:stop-recovery`), a boolean, **default `false`**. Off, the loop is
byte-identical to the paragraphs above. On, three response shapes that today end a run badly are
answered with one pinned user message and another model call instead. It applies in every loop
that runs the provider: `run` and `stream`, both styles, the resume paths and §7D agent runs.
`translate` (§11) and the in-process client are unaffected (they have no loop / no stop reason).

Each response is classified **in this order**; the first rule that matches acts:

1. **Malformed tool call** — the response has tool calls and at least one has arguments that are
   not a JSON object. OpenAI: `function.arguments` is a non-empty string (after trimming
   whitespace) that does not parse as JSON, or parses to anything but an object. Anthropic:
   `input` is present and not an object (non-streaming), or the accumulated `partial_json` is
   non-empty (after trimming) and does not parse to an object (streaming). An empty/absent
   argument string is `{}` and is **not** malformed. At most **1** per run. Action: **no tool of
   that response runs**, no `tool_call`/`tool_result` stream event and no `toolCalls` record is
   produced for it, the assistant message is **removed** from the transcript, and the user message
   `CORRECTIVE` is appended. Once the budget is spent, a malformed call runs as before this change
   (its arguments become `{}`).
2. **Truncated** — no tool calls and the stop reason is OpenAI `finish_reason: "length"` or
   Anthropic `stop_reason: "max_tokens"`. At most **3** per run. Action: the partial assistant
   message **stays** in the transcript, its text is carried, and the user message `CONTINUE` is
   appended. Once the budget is spent, the run ends as before with the carried text.
3. **Empty answer** — no tool calls, any other stop reason, and the response text is empty after
   trimming whitespace (the observed case is a thinking-only `end_turn`: reasoning blocks and no
   text; a reasoning model that hides its reasoning is indistinguishable and is treated the same).
   At most **1** per run. Action: the assistant message is **removed** from the transcript and the
   user message `NUDGE` is appended. Once spent, the run ends as before.

Otherwise the loop proceeds exactly as without the option.

**Carried text.** Text of a truncated response that was continued is carried; the run's final
`text` (and `done.result.text` in a stream) is the carried text followed by the final response's
text, concatenated with no separator. The carry resets to empty whenever a response's tools run.
A stream emits the `text` deltas of every response as they arrive, so in a run where no tool
ran its deltas concatenate to the same string (as today, text streamed before a tool turn is not
part of the final `text`).

**Accounting.** Every recovery call is an ordinary turn: it fires `beforeLLM`/`afterLLM`, counts in
`turns` and usage, and is bounded by `maxTurns` (a recovery never extends `maxTurns`). A recovery is taken only when a turn remains: on the
last permitted turn every rule is skipped and the run ends exactly as without the option. Budgets are
per `run`/`stream` call and are not shared between calls of a conversation.

**The appended user message** is `{ "role": "user", "content": TEXT }` in both styles (a plain
string content). The three texts are byte-exact, ASCII, no trailing newline:

```
NUDGE      = "Your previous response contained no answer. Continue and give your answer."
CONTINUE   = "Your previous response was cut off at the output token limit. Continue exactly where it stopped, without repeating anything."
CORRECTIVE = "Your previous tool call could not be used: its arguments were not a valid JSON object. Call the tool again with arguments that are a single valid JSON object matching its input schema."
```

Fixture: `conformance/stop_recovery/cases.json` (scripted responses ⇒ expected appended messages,
turn count and final text), replayed by every port's suite.

### Hooks (lifecycle middleware)

`ClientOptions.hooks` — five optional, async-capable callbacks around the loop. Each may
observe; the noted ones may mutate or short-circuit.

- `beforeLLM({ messages, tools, model, turn })` → optionally return `{ messages?, tools? }`
  to replace them (trim/inject history, swap tools). Returning `messages` replaces the working
  transcript for the rest of the run — the canonical use is **context compaction** (§7F).
  It may also return `model` (change `add-judge-batteries`): a non-empty `model` is transmitted
  for **that turn only** (request body and the `afterLLM` event), in every loop and style, run,
  stream and the single-call `translate`; absent, null or empty ⇒ the configured model, verbatim.
  **The model reported is the model transmitted**: that turn's `llm` metric event carries the
  override; `RunResult.model` and the `run` metric event carry the model of the **last model call
  the run made** (the configured model when no call was made or none was overridden, including a
  pending or failed run); `translate`'s `result.model` carries the transmitted model. This is the seam an
  opt-in `ModelRouterClassifier` (§8B *Batteries*) uses; nothing in the library returns it unless
  the host attached one.
  **A `beforeLLM` hook that fails stops the call** — in every loop (run, stream, the §7D agent
  run) and in `translate`: the error (a thrown exception, a rejected promise, Go's returned
  `error`, an Elixir `{:error, _}`/raise) propagates to the caller as that entry point's failure,
  and **no provider request is sent** for that turn. It is never swallowed, logged-and-ignored, or
  retried. On a §7D agent the same failure has exactly two shapes, identical in all eight ports:
  the agent's **level-1 loop run throws/raises** the hook's error, and a **runtime handle turn**
  (`runTurn`, `wake` + `wait`, the one-shot agent run) resolves the §7D *one boundary rule*
  result — `isError: true`, `status: "error"`, text = the hook's message. Neither sends a request
  (fixture `examples/agent-hooks` H7).
- `afterLLM({ response, model, turn })` → observe (logging, cost, tracing). `response` is
  the raw provider payload (carries `usage`).
- `beforeTool({ name, args, id, turn })` → return `{ result }` to **short-circuit** the tool
  (deny / cache hit / dry-run — the real tool never runs), or `{ args }` to rewrite the call.
- `afterTool({ name, args, result, id, turn })` → return `{ result }` to transform the output
  (redact, annotate).

- `afterRound({ turn, final, text, messages })` → optionally return `{ inject: [string…] }` (change
  `add-round-boundary-hook`, issue #192). The **round-boundary** seam: it fires once at the end of
  each loop round, in run and stream, every style, both entry points:
  - **non-final round** (the model called tools): after **all** of that round's tool results are
    appended to the transcript, before the next round's `beforeLLM`. `final: false`, `text: ""`.
  - **final round** (the model answered with no tool call): only when **a turn remains**
    (`turn + 1 < maxTurns`). `final: true`, `text` = that round's answer text. If it returns a
    non-empty `inject`, the loop **continues** — the round's answer stays in the transcript, the
    stream emits no `usage`/`done` for it, and the next round is requested. Empty/absent ⇒ the run
    ends exactly as without the hook.
  - Each `inject` string is appended, in order, as one plain-text **user** message
    (`{role:"user", content:"<string>"}`, same shape for every style) — the transcript, the
    `ConversationStore` save and `RunResult.messages` all carry it. Empty strings are skipped.
  - With `stopRecovery` on, recovery is classified first: a response answered with a recovery
    message is not a round end and fires no `afterRound`. On a final round `text` is the full answer
    (carried text + this response's text); if `afterRound` continues the loop, the carry resets.
  - It does **not** fire on a §10 pending halt or a thrown error. A non-final round fires even when
    it is the last allowed turn; its injection is appended and the run then ends at `maxTurns`
    exactly as before (`incomplete` when there is no answer). `turn` is the 0-based round index
    (same as `beforeLLM`). `messages` is the working transcript (read-only by contract).
  - A failing `afterRound` propagates like a failing `beforeLLM`: the run/stream fails, no further
    request is sent. `translate` (§11) never fires it (no round). An ACP model source never fires it — the
    agent owns its own loop (an in-process model runs the normal loop and does fire it).
  - Absent ⇒ byte-identical behaviour. Why not `beforeLLM`: `beforeLLM` can replace the transcript
    but cannot tell a round boundary from the first call, cannot see the round's answer, and cannot
    keep a loop going once the model stops — the loop has already returned. Todo reminders and
    sub-agent notices need exactly those two things.

These are what make it programmable as an agent: permissions/guardrails (deny in `beforeTool`),
caching, arg rewriting, and observability (cost/latency in `afterLLM`).

**Two entry points, one semantics.** `hooks` and `onMetric` reach a client either directly
through `ClientOptions` or by being forwarded, verbatim and uninterpreted, by the §7D agent
runtime (§7D "The §8 seams on an agent run"). Everything above holds identically on both paths;
the runtime adds, renames, drops, buffers, reorders and aggregates nothing.

### Streaming

`client.stream(prompt, { toolkit, id? })` returns an async iterator of events (same loop, hooks,
tools, telemetry as `run()` — just incremental). Like `ask`, an optional **`id`** makes it stateful:
the thread's transcript is loaded as history before the stream, and saved back to the
`ConversationStore` when the `done` event fires (§ Conversation memory). No `id` ⇒ stateless.

- `{ type: "text", delta }` — assistant text token deltas
- `{ type: "thought", delta, via }` — the agent's reasoning text, only from an in-process stream
  source (ACP `agent_thought_chunk`, `via:"acp"`); never part of the answer or `RunResult.text`
- `{ type: "tool_call", id, name, args }` — a tool about to run
- `{ type: "tool_result", id, name, output, isError }` — after it ran
- `{ type: "usage", usage }` — token usage
- `{ type: "retry", attempt, max, delayMs, status?, reason }` — the LLM request failed retryably and
  the loop is about to wait `delayMs` and try again (§ Resilience, "Retry event")
- `{ type: "fallback", from, to }` — only with `fallbackModels` (§8 Resilience): the call is switching from model `from` to `to` after overload
- `{ type: "done", result }` — the final `RunResult`

OpenAI: `stream:true` + `stream_options.include_usage`, SSE deltas (assemble `tool_calls` by
index). Anthropic: `stream:true`, SSE `content_block_*` / `message_delta` events. Each language
exposes the idiomatic stream type (JS async generator, Python async generator, Go channel, Java
a callback/Stream).

### In-process models

A client MAY be constructed around a host-supplied **generate** function instead of an endpoint:
`createInProcessClient({ model, generate, …every other client option })` (idiomatic name per port).
It takes **no `baseUrl`, `apiKey` or `style`** — there is no wire — and requires no HTTP type from
the host. `generate(request) -> { content } | { toolCalls }` returns exactly one assistant message
(+ optional `usage`); the library derives `finish_reason`, builds the `choices` envelope, and
encodes tool arguments unless already a string. Tool calls cross flat: `{id?, name, arguments}`.

Messages are always **OpenAI-shaped** (there is no wire to be neutral about). Failures are **final
by default** — no wire means no transient failure to retry. With only a plain `generate`, the
streaming path **raises**, because a `generate` returns a whole answer and a single-chunk stream is
indistinguishable from a real one by content or delta count; the exception is Clojure, which has no
streaming entry point to refuse from.

**Streaming generate (all eight ports).** The host MAY instead (or also) supply a streaming generate
— Go `GenerateStream(ctx, req, emit)`, js `generateStream(req, emit)`, python
`generate_stream(req, emit)`, java/C# `GenerateStream`, elixir `:generate_stream`, clojure
`:generate-stream`, rust builder — that reports the turn as it happens through `emit(event)` and
returns the same response as `generate`. With it, the client streams for real: each non-empty
`text` event becomes a text delta **as it is emitted** (never buffered to the end of the turn);
every other event (`thought`, `tool_call`, `tool_result`) goes straight to the stream consumer and
is **never executed** by the loop. When the generate returns, returned tool calls are executed as
usual; returned `content` is emitted as one delta only if no text was emitted; then usage and
`done`. A non-streaming call with only a streaming generate calls it with a no-op `emit`. Clojure has
no stream entry point: its `run` forwards the events to `:on-event` as they are emitted.
Conformance: `conformance/acp-client/cases.json` `stream.inProcess` — the generate blocks after each
delta until the consumer has received it, so a buffering implementation deadlocks and fails.
The injectable transport (Gap 2) is unchanged and remains the answer for proxy, mTLS and
record-replay — this is a second constructor over it, not a second seam.

#### ACP model source — host hooks (onPermission/onUpdate/streaming: all eight ports; cancellation: all but elixir and clojure, `openspec/changes/add-go-host-asks` 2.6e)

An ACP source (one warm `session/prompt` per turn over a child agent; ADR 0031) MAY take three
opt-in hooks. With none set its behaviour is unchanged: `session/request_permission` is answered
with the first allow-kind option, and only `agent_message_chunk` text forms the reply.

- **`onPermission(ctx, params) -> optionId`** — called for every permission request with its raw
  params; the reply is `{outcome:"selected", optionId}`. An error or empty id answers the first
  reject-kind option, else `{outcome:"cancelled"}`. It runs off the read loop (it may block on a
  human); the turn's permission timeout still applies.
- **`onUpdate(params)`** — the raw params of every `session/update`, before filtering; must not block.
- **Cancellation** — a ctx-taking generate sends the `session/cancel` *notification* (no id) when
  its context is cancelled, waits up to the request timeout for the turn's reply, and returns the
  cancellation error. The process and session stay warm.
- **Streaming (all eight ports)** — a streaming generate emits, as each `session/update` is read,
  `agent_message_chunk` → `{type:"text", delta}`, `agent_thought_chunk` → `{type:"thought", delta, via:"acp"}`,
  `tool_call` → `{type:"tool_call", id, name: title, args: rawInput, via:"acp"}`, and a
  `completed`/`failed` `tool_call_update` → `{type:"tool_result", id, name, output, isError, via:"acp"}`.
  Agents often send `rawInput` and the full `title` only on a later `tool_call_update` (#188): an
  update carrying a non-empty `rawInput` object emits `{type:"tool_call_args", id, name, args: rawInput,
  via:"acp"}` (before any `tool_result` that same update produces), and an update's non-empty `title`
  becomes the call's name for every later event of that id. An update with neither emits nothing.
  Conformance: `conformance/acp-client/cases.json` `stream.acpToolUpdate`.
  An in-process client given a streaming generate streams instead of refusing: text events become
  the stream's text deltas, other events pass straight to the consumer and are **never executed** by
  the loop (the agent already ran them).

### Resilience (retries + timeout/cancel)

`ClientOptions`: `retries` (default 2), `retryBaseMs` (default 500), `retryableStatuses` (optional,
additive — see below), `timeoutMs` (whole-run
deadline, optional). **"No retries" (exactly one attempt) must be expressible and is
byte-identical across ports; only the spelling is per-port.** JS/Python/Java/C#/Elixir already
distinguish an explicit `retries: 0` from an unset field through their native idiom (`??`,
a plain keyword default, a boxed/nullable integer, keyword-list presence) — `0` there means
zero retries, and unset keeps meaning 2. Go's `Retries` is a bare `int` whose zero value is
indistinguishable from unset, so Go alone spells "no retries" as `Retries: -1`; `0` there still
means the default 2, unchanged. Clojure's default is 2, matching every other port. The LLM
request retries on the **enumerated set
`429`/`500`/`502`/`503`/`504`/`529`** and network errors, with exponential backoff + jitter,
honoring `Retry-After`. That set is exhaustive, not shorthand for "5xx": every other status,
including `501`, `505` and the Cloudflare `520`–`527` family, is terminal by default. `529
Overloaded` is in it because TypeSafe documents it as retry-with-backoff. **`retryableStatuses`
(optional) ADDS statuses to that set** and can never remove from it, so a host cannot drop `429`
and lose `Retry-After` handling with it; it sets the default classification only, and `onError`
still runs per attempt and has the final say. **`Retry-After` is honored only in its
`delay-seconds` form** — a run of ASCII digits (RFC 9110 §10.2.3) in `0 … 2147483647`, waited as
exactly that many whole seconds, **including `0`** ("retry now"). Every other value — fractional,
signed, the HTTP-date form, out of range, empty, unparseable — falls back to backoff, and never
raises, waits a negative duration, or retries without delay. Header lookup is case-insensitive.
A run-level abort signal is built from
`timeoutMs` + an external cancel token (`run(prompt, { toolkit, signal })`) and threaded into the
HTTP request, so a timeout or external cancel aborts the in-flight call. Aborts are not retried.

**`onError` — host-classified retry-vs-fail (optional).** The retry-vs-fail decision for each
failed LLM attempt is host-configurable via `onError(info) -> "retry" | "fail"` (idiomatic name +
return per port). `info = { error?, status?, attempt, retryable }` — `status` on a non-ok HTTP
response, `error` on a transport/network throw, `attempt` zero-based, `retryable` = whether the
status/error is in the default set (`429`/`500`/`502`/`503`/`504`/`529`/network, plus anything
`retryableStatuses` added). A `"retry"` is always **bounded by
`retries`** (the classifier cannot loop unbounded); `"fail"` surfaces the error immediately,
skipping remaining retries. **Absent `onError` ⇒ the default classifier `retryable ? "retry" :
"fail"`, i.e. byte-identical to the paragraph above.** There is **no `"suspend"` tier** — a failure
is not a user action, so it never becomes a §10 `Pending`; suspension stays a user-action pause
(§10). A `"fail"` result never carries `status:"pending"`. Aborts (timeout/cancel) bypass `onError`
and are never retried. A context-overflow `400`/`413` is not retried here; with
`compactOnOverflow` set it is answered by reactive compaction instead (§7F.1).

**`x-should-retry` override.** A non-ok LLM response carrying the header `x-should-retry`
(name case-insensitive) whose trimmed value is `true` or `false` (value case-insensitive) sets
`retryable` to that value **before** `onError` runs — it overrides the default status
classification in both directions (a `400` with `x-should-retry: true` is retried; a `503` with
`x-should-retry: false` is terminal). Any other value, or no header, leaves the default
classification unchanged. `onError` still has the final say, and `retries` still bounds every
retry. Applies to `run`/`ask` and `stream` alike. It is never consulted on a network error.

**Retry event (streaming only).** When `stream()` is about to retry the LLM request — the
classifier said `"retry"` and the budget is not spent — it emits, **before** waiting,
`{ type: "retry", attempt, max, delayMs, status?, reason }`:
`attempt` is the 1-based number of the retry about to happen (the zero-based failed attempt + 1),
`max` is the configured `retries`, `delayMs` is the exact wait the loop is about to sleep (an
honoured `Retry-After` in milliseconds, otherwise the backoff-with-jitter value actually drawn),
`status` is the HTTP status (absent on a network error), and `reason` is `"HTTP <status>"` or
`"network"`. A host renders it as "Retrying in Ns · attempt A/M". No event is emitted for a
failure that is not retried (terminal, `"fail"`, or budget spent), for aborts, or by
`run`/`ask` (non-streaming output is unchanged). Field spelling is per-port idiom
(`delay_ms` / `DelayMs` / `:delay-ms`). An in-process client has no wire and emits none.

**`fallbackModels` — opt-in model fallback chain on overload (optional; change `add-model-fallback-chain`).**
An ordered list of model ids (idiomatic per port: js `fallbackModels`, python `fallback_models`,
Go `FallbackModels`, java `fallbackModels(List<String>)`, C# `FallbackModels`, elixir
`:fallback_models`, clojure `:fallback-models`, rust `fallback_models(Vec<String>)`). It is the
**model-only first slice** of `openspec/changes/add-llm-upstream-failover` (same `baseUrl`, `style`,
credentials and transport — only the model changes), and follows that design's D1/D5/D6 verbatim.
Pinned behaviour, identical in all eight ports:

- **Chain.** For each model call the chain is `[turnModel, ...fallbackModels]`, where `turnModel` is
  the model that call would send today (the configured model, or that turn's `beforeLLM` override).
  Entries that are empty or equal to a model already earlier in the chain are skipped. `beforeLLM` is
  **not** re-run per fallback: the fallback list is itself the operator's explicit, ordered choice.
- **Trigger = overload, exactly `503` and `529`.** The retry budget (`retries`, `Retry-After`,
  `onError`) is spent on the current model first, unchanged. Only when that budget is exhausted and
  the **final** attempt's HTTP status is `503` or `529` does the call advance to the next model, with
  a **fresh** retry budget. Nothing else advances: `429` (a rate limit — the same model will serve
  later), other 5xx, network errors, `4xx`, aborts/timeouts, and any attempt `onError` classified
  `"fail"` surface exactly as today. Worst case `(1 + retries) × chain length` attempts.
- **Per call, not sticky.** Every model call (each turn) starts again at `turnModel`; no cooldown or
  cross-call memory (v1).
- **Exhausted chain** ⇒ the last model's error surfaces exactly as a non-fallback client's would.
- **Reporting.** The model that actually served is "the model transmitted" for §8 Hooks reporting:
  the `afterLLM` event's `model`, that turn's `llm` metric event, `RunResult.model` and the `run`
  metric event carry it.
- **Streaming.** Before switching, `stream` emits `{ type: "fallback", from, to }` (both model ids);
  `run`/`ask` emit nothing new. Overload is an HTTP status received before any token, so a fallback
  always precedes the call's first delta; a failure after the first token never falls back.
- **Kill switch.** When the environment variable **`TOOLNEXUS_DISABLE_MODEL_FALLBACK`** is `1` or
  `true` (case-insensitive), read at each model call, the chain is ignored. Any other value or unset
  ⇒ the option applies.
- **Absent / empty `fallbackModels` ⇒ byte-identical** to today. In-process and ACP model sources
  (no wire, no HTTP status) ignore it.
- **Model faithfulness (§8 Right-size routing) still holds:** the configured model is transmitted
  verbatim first; a fallback is an operator-configured, reported substitution, never a silent one.

**Cancellation** beyond `timeoutMs`/abort: the per-port cancellation contract used by the
agent runtime's `interrupt` is tabled in §7D — ports differ only in abort latency, never in
observable outcome.

**Provider failures are values, and the credentials guarantee reaches them.** A non-2xx from the
LLM endpoint surfaces as a **typed** error carrying `status`, `body` and, where the response
supplied one, `retryAfter` as **fields** — not as a sentence a host has to parse out of a message
string.

**`retryAfter` is the raw `Retry-After` header value, verbatim** (idiomatically spelled per port:
`retryAfter` / `RetryAfter` / `retry_after` / `:retry-after`), and is the port's natural *absent*
(`undefined` / `null` / `nil` / `None` / `""`) when the response sent no such header. It is
deliberately **NOT pre-parsed into a number**: `Retry-After` may legitimately be an HTTP-date, or
fractional, signed, out-of-range or unparseable, and a numeric field would have to null out every
one of those — destroying information the response actually supplied and which the host may want
to log or handle itself. The field is for the HOST. **The library's own waiting rule is separate
and unchanged** — internally each port still parses the header per the `delay-seconds`-only rule
above (whole seconds, `0` = retry now, everything else falls back to backoff); that behaviour is
unaffected by what the field carries.

On top of that, one policy, identical in all eight ports and identical to the one §8B's
classifier already applies:

- **Account identifiers are redacted before the body is interpolated into any message**:
  `user_id`, `account_id`, `org_id` and `organization` are replaced with `«redacted»` — replaced,
  not dropped, so the shape of the body survives for debugging. Redaction applies to **both** the
  message and the typed error's `body` field; there is no unredacted copy anywhere.
- **`401` and `403` bodies are blanked** in the message, because an auth failure body routinely
  echoes the credential or the header that was sent.
- **The message's body excerpt is capped at 200 characters — the MESSAGE only.** The typed error's
  `body` field carries the whole redacted body, because a host that reached for a typed error asked
  for the whole thing. A cap is a truncation, not a redaction, and it is listed third because it
  protects nothing on its own: a 96-byte body carrying an account id passes a 200-character cap
  untouched. Redaction is what does the work.

This extends the guarantee stated for headers and `apiKeyEnv` throughout this document — *"never
logged", "no credential value … appears in any log, metric, error message or returned value"* — to
the failure path, which is where a host previously had to re-implement it (issue #91). An
authentication failure names the status and the endpoint and nothing else.

### Conversation memory

`run(prompt, { toolkit, history })` accepts a prior transcript and continues it; `RunResult.messages`
is the full updated transcript to pass back next turn (the low-level, stateless primitive).
`client.conversation({ toolkit })` wraps this as a stateful object: `convo.send(prompt)` retains
history across calls, `convo.messages` is the transcript, `convo.reset()` clears it.

**`ask` + `ConversationStore` (the durable path).** The client takes a conversation **provider** at
construction — `createClient({ ..., store })`, defaulting to an **in-memory store** (per-client,
process lifetime). A `ConversationStore` is two methods: `get(id) -> messages | undefined` and
`save(id, messages)` — implement it for a file/db/redis provider to persist across processes.

`client.ask(prompt, { toolkit, id?, on_text? })`:
- **with `id`** — loads that id's transcript from the store, `run`s the loop with it as `history`,
  `save`s the updated `RunResult.messages` back under `id`, and returns the `RunResult`. So the next
  `ask` with the same `id` continues the conversation. Works identically for `openai` and `anthropic`.
- **without `id`** — a stateless one-shot, identical to `run` (the store is untouched).
- **with `on_text`** — a callback invoked with each assistant text delta as it streams; `ask` still
  returns the final `RunResult` (the return type never changes). Omit it ⇒ non-streaming. This is the
  block-style streaming path; `stream()` remains the idiomatic iterator for consuming tool events too.

**A2A serve uses the same store.** The inbound `serve` (§7B) fulfils each `SendMessage` via
`ask(text, { toolkit, id: <message.contextId> })` when the message carries an A2A `contextId`, so a
peer's turns are remembered through the client's `ConversationStore`; no `contextId` ⇒ stateless `run`.

Each language exposes the idiomatic equivalent (a `ConversationStore` interface + an in-memory default
+ `ask`).

**`FileConversationStore(root)` (durable, shipped).** Root is required — never a default home dir.
Each id is one file `<root>/<id>.json` holding `{"version":1,"messages":[...]}` (writer whitespace is
not normative). `save` writes a temp file in root (mode 0600), fsyncs, and renames it over the old
file, so a reader sees the old or the new transcript, never a torn one; power-loss durability of the
rename is best-effort. `get` of a missing id ⇒ none; corrupt JSON or an unknown `version` ⇒ an
error, never silently none. Ids must match `^[A-Za-z0-9._-]{1,128}$` and not be `.`/`..`; anything
else is rejected by every operation. Same-id saves are serialized in-process; across processes the
last rename wins.

**Durability mode (`sync`).** An option on the file store: `full` (default — the strongest flush
the OS offers, `F_FULLFSYNC` on macOS, then a best-effort directory fsync), `fsync` (a plain
`fsync(2)`, no directory fsync; equal to `full` off macOS), `none` (no flush). Every mode keeps
temp-then-rename, so a process crash never tears a file; modes differ only in what survives power
loss. An unknown mode is a construction error. (Measured, macOS, 200 KB save: full ≈ 7.9 ms,
fsync ≈ 0.4 ms, none ≈ 0.3 ms.)

**`list()` / `delete(id)`.** Both shipped stores provide them: `list()` returns `{id, updatedAt}`
newest first (ties by id ascending; the file store uses file mtime and does not parse bodies);
`delete(id)` removes the conversation and succeeds when it is absent. The `ConversationStore`
contract itself stays `get`/`save` — a custom store need not implement them.

**Interrupted turns are saved.** A stateful run (`ask` with an id, or streaming with an id) that ends
in an error or a cancellation still saves: the prior transcript, the new user prompt, and every
complete assistant/tool message. Every assistant tool call without a result first gets a synthetic
result with `isError: true` and output `interrupted: the turn ended before this tool returned. Whether its side effects happened is unknown. Do not re-run it automatically; check first.`, so the transcript stays valid in both dialects. No rollback is claimed and nothing re-executes the call. The
original error is still returned or emitted.

Pinned details: the in-memory store's `updatedAt` is the time of the last `save`; `list()` on a
root that does not exist yet is empty; a `command` array with an empty FIRST element is invalid
(later empty elements pass through as arguments); `"args": null` is treated as absent; a server
with no `command` key at all still fails at connect (status `failed`), not at parse. **Permitted
gaps:** elixir reads file mtimes at whole-second resolution, so saves within one second list by id;
clojure's file store shells out to POSIX tools (`mv`, `stat`, `sync`) and is not Windows-capable.

### Observability (metrics)

Zero-dependency, two outputs from one internal instrumentation. Both are opt-in and add no cost when
unused.

**`on_metric` — semantic events (forward anywhere).** The `on_metric` client option (idiomatic name
per port, e.g. `onMetric` in JS/Java, `on_metric` in Python) receives a readable record at each
significant point — NOT counter/histogram primitives. Field **names follow each port's idiomatic
casing** (exactly like `RunResult` — `toolCalls`/`tool_calls`), so these are NOT byte-identical across
ports; only the Prometheus text below is:
- `event: "llm"` + `model`, `status` (`ok`/`error`), `ms`, prompt-tokens, completion-tokens — one per LLM call
- `event: "tool"` + `tool`, `source`, is-error, `ms` — one per tool call
- `event: "run"` + `model`, `turns`, tool-calls, total-tokens, `ms`, `error?` — one per `run`/`ask`
Forward these to statsd, logs, OTel, your own exporter — the library holds no opinion.

**Content parts in events and logs.** A port MAY add a `parts` descriptor to the `llm` event; if
it does, each entry is `{type, mimeType, bytes}`. What is **normative is prohibitive**: wherever a
port renders a part at all — an event, a log line, an error message, debug output — it renders
that descriptor and **never the `data`**. Base64 payloads are user content and are treated like
`headers` values: use-only, never logged. The descriptor is deliberately not a required field,
because the `llm` event feeds a bounded-cardinality Prometheus registry and a per-part list has no
business becoming a label.

**`client.metrics()` — built-in Prometheus text (scrape).** The client accumulates those same events
into a tiny in-memory registry and renders the **Prometheus text exposition format** (no third-party
dependency — the format is plain text). The host mounts it at `GET /metrics`. Metrics + labels
(bounded cardinality — no `id`):
- `toolnexus_llm_requests_total{model,status}` · `toolnexus_llm_tokens_total{type}` (type: prompt, completion, plus cache_read / cache_write when > 0, §8D) ·
  `toolnexus_llm_request_duration_seconds{model}` (histogram) ·
  `toolnexus_tool_calls_total{tool,source,is_error}` · `toolnexus_tool_duration_seconds{tool}`
  (histogram) · `toolnexus_run_errors_total{model}`

The `metrics()` **text is byte-identical across all ports** — pin: metrics in the fixed order
above; each with `# HELP`/`# TYPE` lines; series within a metric sorted lexicographically by their
rendered label string; histogram buckets (seconds) fixed at
`[0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60]` + `+Inf` (cumulative `_bucket{le=…}` + `_sum` +
`_count`, observing `ms/1000`, `le` rendered `0.05`/`0.1`/…/`60`/`+Inf`); label values escaped
`\`→`\\`, `"`→`\"`, newline→`\n`; output ends with a trailing newline; before any activity, only the
`# HELP`/`# TYPE` lines render. Label names stay snake_case (`is_error`, `type`) per Prometheus
convention in every port.

OTLP/OpenTelemetry push is intentionally a **future opt-in companion** (heavy SDK per language), not
core. Each port exposes the idiomatic `on_metric` callback + a `metrics()` returning the Prometheus text.

### Right-size routing (model faithfulness + the route-gate seam)

toolnexus is the substrate the fleet routes work *through*: the routing **policy** (which model
for which job class) lives with the operator, and toolnexus guarantees the route is executed
faithfully and can be gated. This follows the model-cascade / routing literature — **FrugalGPT**
(Chen, Zaharia, Zou, arXiv:2305.05176: route each job to the cheapest model that clears a quality
bar; up to ~98% cost reduction at matched quality) and **RouteLLM** (Ong et al., arXiv:2406.18665:
learned strong/weak routing riding the cost–quality Pareto frontier). toolnexus + the fleet
registry implement the **deterministic, per-job-class** point on that frontier (static
operator-chosen tiers), not a learned per-query router — auditable and reproducible, consistent
with the governance ethos (§8 hooks, and `add-governed-execution-layer`).

Two properties are contractual and conformance-tested:

- **Model faithfulness.** `Client.run` (and `toolnexus run --model`) transmits the caller's
  configured `model` id to the endpoint **verbatim** on every turn — no rewrite, alias, or silent
  default when the caller supplied one. A route the operator chose as cheap
  (e.g. `deepseek/deepseek-chat`) is the model actually billed. Identical in all ports (the
  client loop sends `model` unchanged); pinned by `golang/routing_conformance_test.go`.
- **The route-gate seam.** The `beforeLLM` hook (§8) receives the `model` for each turn and may
  abort the call (raise/error). This is where an expensive-tier route is gated: the reference
  pattern shells out to `brain check "<why this model>" --json` and aborts unless the shield
  returns `guaranteed`. toolnexus does **not** hard-depend on `brain`; the adapter is
  host-supplied. Hard veto at the *tool* layer is `add-governed-execution-layer`; the two compose
  (route-gate at the model call, tool-veto at `execute()`).
- **Opt-in per-query routing (owner decision, ADR 0035 D6, 2026-09-28).** The default stays the
  deterministic point above: with no router attached the configured `model` is transmitted
  verbatim, and the model-faithfulness test keeps passing unchanged. A host MAY attach a
  `ModelRouterClassifier` (§8B *Batteries*) as a `beforeLLM` hook. It picks one model per query
  from a **user-supplied** list of model options, each described in prose (ADR 0021: the option
  sentences carry the judgment), and returns it as that turn's `model` override only when the pick
  is **sure** (confidence > high and not nearUniform). An unsure, missing or failed pick falls back
  to the configured model. The router is the host's choice, its option list is the host's data,
  and the model it names is still transmitted verbatim.

**Routing-tier registry contract (fleet interop).** `fleet-nexus` / `huddle-nexus` drive toolnexus
from a runtime registry (`~/.config/deemwar-one-os/openrouter.json`) with this shape — the
contract between the fleet skills and toolnexus, which toolnexus itself never reads:

```jsonc
{
  "base_url": "https://openrouter.ai/api/v1",
  "style": "openai",
  "api_key_env": "OPENROUTER_API_KEY",   // the NAME of the env var, never the value
  "models": {
    "classify_verify": "deepseek/deepseek-chat",  // cheap tier: verify/classify
    "route":           "deepseek/deepseek-chat",
    "aux_default":     "deepseek/deepseek-chat",
    "huddle_voice":    "deepseek/deepseek-chat",
    "fleet_agentic":   "moonshotai/kimi-k2"        // strong tier: agentic work
  }
}
```

A fleet skill maps `base_url`→`baseUrl`, `style`→`style`, `models.<tier>`→`model` onto
`ClientOptions` and reads the key from the env var named by `api_key_env` at call time. Per the
secrets rule, toolnexus reads that key from the environment and never logs it.

### Host-facing extensions (request shaping, empty-tools omission, store accessor)

Additive; grounded in `docs/adr/0001-rag-go-consumer-needs.md`. Neither option set ⇒ body
byte-identical to today.

- **Gap 1 — request shaping.** `RequestParams` (map) is shallow-merged into **every** LLM body after
  the client builds its own keys — a `RequestParams` key **wins** on collision (e.g. `max_tokens`
  overrides the anthropic default 4096). The keys `messages`/`tools`/`stream` are forbidden there
  (stripped + warned). `BodyTransform` receives the fully assembled body (after the merge) just before
  marshal and returns the body to send — the escape hatch for provider-specific rewriting (including
  message rewriting) without a proxy. Ordering: base body → `BeforeLLM` hook → `RequestParams` merge →
  `BodyTransform` → marshal → wire. Applied on all four paths (run/stream × openai/anthropic).
- **Gap 2 — injectable HTTP transport.** The host may supply the HTTP client/transport for LLM
  requests (retries included); nil ⇒ the default. Scope is the LLM path only.
- **Gap 5 — omit empty tool keys.** When the effective tool list is empty (including after a
  `BeforeLLM` override), the `tools` key — and, on the openai style, `tool_choice` — is omitted from
  the body entirely. This is an all-port behavior change (the keys were previously sent unconditionally).
- **Gap 4 — conversation-store accessor.** `Client.ConversationStore()` returns the client's store
  (the instance passed in, else the default in-memory one) so a host can read/rewind the transcript
  and share state with the stateful `ask` — no shadow copy needed.

### 8.x Empty assistant text blocks (issue #235)

Anthropic rejects a request whose history holds a text block with `""` ("text content blocks must
be non-empty"), and it routinely streams an empty text block before a `tool_use`. So when the
`anthropic` loop rebuilds the assistant message from a response, **streaming and non-streaming
alike**, it SHALL omit every text block whose text is `""`. If no block remains, the assistant
message is **not appended** (no placeholder). The run's final text is unchanged: empty blocks
contributed nothing to it. The `openai` style is unaffected (its assistant `content` is a string).

---

## 8A. Content-part emission and the tool-result relocation rule

Emission lives in each port's **message assembly** (`client.*`), not in `adapters.*` — the
adapter modules are tool-**schema** only in every port. Two styles exist (`ClientStyle` is
`"openai" | "anthropic"`); **Gemini request emission is out of scope** because no port has a
Gemini request path, only a declaration adapter.

| part | `openai` (Chat Completions) | `anthropic` |
|---|---|---|
| `text` | `{type:"text", text}` | `{type:"text", text}` |
| `image` + `data` | `{type:"image_url", image_url:{url:"data:<mime>;base64,<b64>"}}` | `{type:"image", source:{type:"base64", media_type, data}}` |
| `image` + `url` | `{type:"image_url", image_url:{url}}` | `{type:"image", source:{type:"url", url}}` |
| `file` + `data` | `{type:"file", file:{filename, file_data:"data:<mime>;base64,<b64>"}}` | `{type:"document", source:{type:"base64", media_type, data}}` |
| `file` + `url` | **refused** — Chat Completions has no URL form for `file` | `{type:"document", source:{type:"url", url}}` |
| `audio` | `{type:"input_audio", input_audio:{data, format}}` | **refused** — Anthropic defines no audio block |

`file_data` **requires** the `data:<mime>;base64,` prefix; a bare base64 string is a 400.

**Positive allowlist.** For each `(style, part.type)` there is a defined block shape or an
explicit refusal, and the encoded block is asserted against that allowlist **before** the request
is sent. A part producing no allowlisted block never reaches the wire. This is normative because
map-and-hope reproduces the bug this rule exists to remove: an unknown block type sent upstream
returns **HTTP 200 with the content silently discarded**, not an error.

**Unsupported parts are handled by provenance:**

- a part the caller **attached** ⇒ **typed error** at assembly, before any HTTP call;
- a part **derived from a tool / MCP result** ⇒ text placeholder naming its type and mime type,
  **warn once**, run continues. Failing a caller's run because a server volunteered an audio clip
  would be a regression — that run succeeds today.
- `onUnsupportedPart: "error" | "text"` overrides both uniformly.

**The tool-result relocation rule.** Non-text parts on a tool result are emitted **natively where
the style defines a shape for them inside its tool-result element** — for `anthropic`, blocks in
`tool_result.content`, keyed to the `tool_use_id`. The `openai` style rejects an image in a
`tool` message (a hard 400: *"Image URLs are only allowed for messages with role 'user'"*), so
there the tool message carries `output` plus **text** parts only, and **all** non-text parts from
**all** tool results answering one assistant turn are relocated, **in tool-call order**, into a
**single synthetic `user` message emitted immediately after the last tool message**, each part
preceded by a text part `Output of tool <name> (<tool_call_id>):`.

The synthetic message is an **adapter artifact only**: it is never written to the canonical
transcript, the `ConversationStore`, or `translate` output. Switching provider mid-conversation
therefore leaves no OpenAI-shaped residue. Uniform relocation on every style was rejected — it
discards the `tool_use_id` association, breaks cache breakpoints, and makes the model read tool
output as user input.

---

## 8B. Typed decisions — `Classifier`

A sibling of the §8 client, not a style inside it. A **System One** model takes a state plus
pre-declared, typed questions and returns calibrated answers with no free text; it has no
messages, no tool calling and no streaming, so it is never selected as a model for `run`/`ask`
and never enters the client loop. `Tool` is the contract for an **action**; `Classifier` is the
contract for a **judgment**.

```
classifier = createClassifier({
  style,              // "systemone" | "llm" | "custom" | "static"   (default "systemone")
  baseUrl,            // default "https://api.typesafe.ai/v1"; OpenRouter: "https://openrouter.ai/api/v1"
  model,              // default "jev-latest"
  apiKeyEnv?,         // the NAME of an env var; default: the backend's own variable, own host only (§8B Key to host)
  headers?,           // values expand ${ENV_VAR} at call time; never logged
  …                   // full table below
})

classifier.evaluate(state, questions) -> Decision
```

`state` is a string, an object, or an array — whatever the host already has. `questions` is a map
from **caller-chosen keys** to question definitions. The keys are addressing, not content: they
are never transmitted to the model, so a key MAY be a tool, skill or agent name verbatim, and two
evaluations differing only in their keys send identical content.

Questions are **independent**. One answer is never context for another. A backend that cannot
guarantee that reports `calibrated: false`, which carries both caveats.

A `Decision` carries one answer per question, keyed by the caller's keys.

**A classifier interprets; it never authorises.** Its output is a reading of intent inside a
boundary, never the boundary. Numeric limits, permission checks and allowlists stay in code.
Schema validity is not correctness: a decision can be confidently wrong, and "cannot hallucinate"
means only that the returned value is in the declared schema. Nothing in this section may be
described as a security control.

### The three question types

```
Question =
  | Noul   { instructions, criteria?: { true: desc, false: desc } }
  | Choice { instructions, criteria: { name: desc } }      // 1..255 named options
  | Score  { instructions, criteria: [desc, …] }           // 2..10 ordered levels, order IS the numbering

Answer =
  | NoulAnswer   { noul: 0..1 }                                            // no confidence
  | ChoiceAnswer { choice, probabilities: {name: p}, confidence, nearUniform }
  | ScoreAnswer  { score, probabilities: {"0": p, …}, legend: {"0": desc, …}, confidence }

Decision { model, answers: {key: Answer}, usage, calibrated }
```

- **noul** — the probability that a statement holds, one number in `0..1`. It reports **no**
  confidence: the number *is* the answer. Its optional `criteria` describes the true and false
  cases; absent and empty are different values and both are preserved on the wire.
- **choice** — one option from a named set, with a probability for **every** offered option and a
  confidence. The selected option is always one of the offered options, and the probability map
  names exactly the offered options.
- **score** — a rating against an **ordered** rubric of 2–10 levels. The answer's score is a number
  that MAY fall between levels (`1.21` is a real answer), always within the rubric's bounds, with a
  probability per level index and the rubric echoed back as a `legend`.

**Limits are enforced client-side, before the request** (≤255 options; 2–10 rubric levels). The
error names the offending **question key** and the limit, and no request is sent — a caller finds
out faster and more legibly than from the backend's own `400 "Too many choices. Must have at most
255 choices."`, which is still surfaced intact if it arrives (a backend may chunk above 255, which
is the backend's business and invisible to the caller).

### The encoding obligation on a `choice` — the caller's, and it is not advice

For a `choice`, **`criteria[id]` is the only thing that differentiates one option from another to
the model.** The instructions describe the question and the state describes the situation; neither
tells the model what picking `left` rather than `right` would mean. Passing the id itself, an empty
string, or a value identical to every other value is **schema-valid**, passes validation, returns
HTTP 200 and a well-formed distribution — and ranks at chance.

Measured (ADR 0021, snake, three games per encoding, identical seeds): options described by
consequence scored **17, 17, 17** apples; the same state with each option's description replaced by
its own id scored **0, 1, 0**, on the floor of a shuffle control that permutes the returned
probabilities onto the wrong options (**1, 0, 1**). Describing the situation buys nothing if the
options are not described.

Two further consequences of the same measurement, stated here because they are properties of the
contract rather than of a style guide: a clause that is **uniformly** wrong on every option costs
little (it carries no signal and no lie); a clause that is wrong about **one** option in **one**
situation is the expensive failure (50% → 100% agreement from a single rewrite). And confidence
reports on the **question**, not on the answer — the worst working encoding measured carried the
**highest** median confidence (0.82).

**Option ids are the caller's strings, and a convenience constructor must not decorate them.**
Where a port offers a `choiceOver`-style constructor over `(name, description)` pairs, a key that
is not already a string SHALL be coerced to its **plain name** — the identifier a host would
write — never to its host's printed form. An Elixir atom `:billing` and a Clojure keyword
`:billing` both reach the wire as `billing`. A printed form that keeps a sigil (`":billing"`)
yields a schema-valid request whose option ids silently differ from every other port's, and from
the string the caller then compares `answer.choice` against.

### Degenerate criteria — detect and report, never repair

A port SHALL detect a `choice` whose criteria are degenerate, defined as **any** of:

1. every value is empty (empty string or absent), or
2. every value equals its own key, or
3. every value is identical to every other value (`n ≥ 2`).

On detection the port emits **one** `classifier.warning` event through the configured `onMetric` /
log sink, **naming the question key**, and sends the request **byte-unchanged**. The advisory text
travels in the event's **warning** field, never in its **error** field, which stays absent: a
warning is not a failure, and a consumer filtering the §8 sink on "has an error" MUST NOT count one.
(The field name follows each port's local casing, as the rest of the §8 event does.) Detection is **once per question
key** per classifier, so a per-turn judge does not flood the sink. The request a caller gets is
identical with and without detection; the warning is the entire observable effect.

This is detection, not repair: repairing would invent option descriptions the caller did not write,
and the library has no way to know what the options mean. A single-option choice (`n = 1`) is never
reported — there is nothing to differentiate.

### `nearUniform` — derived, advisory, and pinned to one tolerance

Every **choice** answer carries a derived boolean `nearUniform`. It is **computed from the
response and never read from the wire**: no wire change, no request change, no fixture change.

Let `n` be the number of entries in the answer's `probabilities` map and `p_i` their values **as
returned** — not renormalised, and an offered option absent from the map counts as `0`. Then:

```
nearUniform  ⇔  max over i of |p_i − 1/n|  ≤  0.05
```

**The tolerance is 0.05 absolute and the comparison is inclusive** (`≤`, so a maximum deviation of
exactly the tolerance is near-uniform). Computed in double precision. It is absolute rather than
relative to `1/n` because a relative tolerance collapses below the noise floor on a large roster:
at 255 options `1/n` is 0.0039, and any relative band is finer than the two-decimal rounding the
wire already applies.

The value 0.05 is chosen against three measured floors, not by feel:

- **wire rounding** — probabilities arrive at two decimals, so ±0.005 of deviation is quantisation
  alone (every recorded fixture);
- **backend non-determinism** — σ ≈ 0.015, spread 0.05 across twelve identical calls
  (`spikes/classifier/reports/00-live-backend.md` F2), so 0.05 is roughly 3σ;
- **the separation it must make** — on a four-option choice (`1/n = 0.25`) the undescribed-options
  encoding returned a median top probability of **0.29** (deviation 0.04, inside) and the described
  one **0.80** (deviation 0.55, far outside) (ADR 0021 §5).

`n = 1` ⇒ `nearUniform` is true (a single option is trivially uniform). Ports MUST NOT sort,
renormalise or round the probabilities before the comparison. Shared fixtures pin the boundary from
both sides (`examples/judge/near-uniform.json`); fixtures never place a deviation within `1e-9` of
the tolerance, so the rule is decidable in double precision without a port-specific epsilon.

**`nearUniform` is advisory and is not a correctness signal.** It detects an encoding that gave the
model nothing to rank on — the one encoding health check available with no ground truth, cheap
enough to run on live traffic. It cannot distinguish a good encoding from a subtly wrong one: a
wrong-but-answerable question still reads as answerable. `calibrated` carries the same caveat.

### Calibration travels with the decision

Every `Decision` reports `calibrated`. **An absent or `null` `calibrated` on the wire decodes as
`true`**, in every port: the systemone wire reports calibration by being itself, and a backend that
is not calibrated says so explicitly. Only the literal `false` yields `false`. This is stated
because eight ports already agree on it and agreement that is never written down is luck rather
than contract — a port that later defaults it to `false` would flip every threshold a host has
tuned, on a field the host never set. The `systemone` style reports **true**. The `llm` style
reports **false** unless it derived its probabilities from provider token probabilities. Measured
on one routing job, the `llm` backend was 3.3–4.4× slower, 2.5–3.4× costlier, returned no
distribution, emitted round self-reported confidence (0.95, 1.00), and on one fixture disagreed
outright (ADR 0020 correction 6). **A threshold tuned against one backend does not transfer to
another**, and the documentation says so wherever a threshold appears.

### The canonical request — what the byte-identity claim covers, and what it does not

For identical `questions` and `model`, **every port emits byte-identical `questions` + `model`
bytes**:

- object keys sorted **recursively** in **ASCII** order (not culture-sensitive order — `10_alpha`
  < `Alpha` < `beta` < `café`);
- **arrays are NEVER reordered** — a `score` rubric's order *is* its level numbering, so a
  "sort everything" canonicaliser silently renumbers the rubric;
- compact separators, no spaces;
- `<`, `>`, `&`, `'`, quotation marks and non-ASCII characters transmitted **raw**, never escaped
  into entities or `\uXXXX`;
- absent and empty are **different**: an absent `criteria` is absent, not `null` and not `{}`.

**`state` is transmitted verbatim as the host supplied it and is explicitly outside the claim.**
Not a caveat — a measured fact. Numbers do not canonicalise across languages: `-0.0` renders four
ways (`-0.0` / `0` / `-0` / `-0.0`), `1e-5` three ways and `1e21` three ways across our own seven
runtimes, and only simple decimals agree everywhere (`spikes/classifier/reports/99-verdict.md` §4).
A claim that covered `state` would be false the first time a caller put a float in it. The claim is
about the structure **the library generates**; `state` is the caller's. Do not re-widen it: the
correct fix for a caller who needs their state pinned is to canonicalise it themselves before
handing it over.

The claim is pinned by shared fixtures at `examples/judge/`, and each fixture records the sha256 of
its canonical `model` + `questions` bytes so a port compares bytes rather than re-deriving what it
believes correct looks like. Four of them exist because one would pass a broken port: **base**;
**hardened** (unescaped `<>&`, a quotation mark and a backslash, unicode text and a non-ASCII key,
ASCII ordering across digit/upper/lower, a rubric in non-alphabetical order, absent-vs-empty
criteria); **numbers** (integer `0`, `1.21`, `0.000016716` — without it an encoder that round-trips
the base fixture byte-perfectly while emitting `0.0` for `0` passes); and **wide** (a criteria map
and a probability map above 32 keys — without it a runtime whose small maps iterate in term order
only up to 32 entries passes by accident). Three more pin behaviour rather than bytes:
**decisions** (the recorded `static` corpus), **degenerate** and **near-uniform**.

### `ClassifierOptions`

Mirrors §8 `ClientOptions` field-for-field wherever a field makes sense, so a host that has
configured one client has configured the other. Idiomatic names per port, as everywhere else.

| option | default | notes / §8 counterpart |
|---|---|---|
| `style` | `"systemone"` | `"systemone" \| "llm" \| "custom" \| "static"`. Same slot as the client's `style`; the values differ because the wires differ |
| `backend` | `"typesafe"` | `typesafe \| openrouter \| cloudflare \| vercel \| openai \| custom` — sets baseUrl, model and apiKeyEnv as a unit (table below) |
| `supports` | the backend row | `{images}`; overrides the table; required with `custom` |
| `cache` | — | opt-in `{get, set}` answer cache (below); absent ⇒ none |
| `baseUrl` | `https://api.typesafe.ai/v1` | same as §8. OpenRouter (`https://openrouter.ai/api/v1`) serves this wire today; self-hosted and open-weights implementations speak it too |
| `model` | `"jev-latest"` | **pin it** (e.g. `jev-1.13.0`) once thresholds are tuned. `Decision.model` echoes what actually answered, which may be more specific |
| `apiKeyEnv` | the backend's own variable | the **name** of the env var, not the value — read at call time and never logged. Named by the caller, it is sent to wherever `baseUrl` points; left unset, the backend's own variable is sent **only to that backend's own host** (§8B *Key to host*). §8's `apiKey` takes a value; this option deliberately does not |
| `headers` | — | extra headers; values expand `${ENV_VAR}` from the environment at call time and are **never logged**, identically to remote-MCP headers (§2) |
| `httpClient` / `transport` | default | the §8 Gap 2 injectable transport. Scope is the classifier path only |
| `timeout` | 10 s | per request, not per run — a classifier has no loop to bound |
| `retries` / `onError` / `retryableStatuses` | retry `408`/`429`/`500`/`502`/`503`/`504`/`529` + network, honour `Retry-After`; `retryableStatuses` adds to that set (never removes), `onError` still decides each attempt | **reuses** the §8 `ErrorInfo → "retry" \| "fail"` classifier and the `Retry-After` `delay-seconds` rule verbatim. There is no second retry policy, and no `"suspend"` tier here either |
| `retryBaseMs` | 500 ms | base of the retry backoff: the delay is `base * 2^attempt`, no jitter, and a `Retry-After` header still wins. Same name, same units and same default as §8's `retryBaseMs`; absent, zero or negative ⇒ 500 |
| `requestParams` / `bodyTransform` | — | the §8 Gap 1 shape, same ordering: base body → `requestParams` merge → `bodyTransform` → marshal. How a gateway's wrapper or extra fields land without a proxy |
| `onMetric` | — | emits `classifier.evaluate` events (latency, tokens, model, status) into the **same** §8 sink — its `error` set only on a failed evaluate — and carries the degenerate-criteria warning as a `classifier.warning` whose text is in `warning`, not `error` |
| `client` | — | `style: "llm"` only — the §8 `Client` to emulate over |
| `evaluate` | — | `style: "custom"` only — the host's own function. Every wire option is ignored |
| `decisions` | — | `style: "static"` only — the recorded corpus, keyed by the canonical request. **This is the option CI runs on**, so it is a core option, not a convenience: a port without it cannot run the shared `examples/judge/decisions.json` fixture. An unmatched request is an error naming the key, never a silent live call |

### Backends

- **`systemone`** — the wire above: one `POST {baseUrl}/systemone` with the canonical body. Chunking
  under the request-token budget and the 255-option cap is the backend's business and is invisible
  to the caller.
- **`llm`** — the three question types rendered as **one** JSON-schema structured-output call on any
  §8 client (`noul` → boolean + probability, `choice` → enum, `score` → bounded integer). Where the
  provider exposes token probabilities the backend reads them; otherwise the model's self-reported
  number passes through with `calibrated: false`. This is what makes the seam vendor-neutral: a host
  with no System One credential runs the same questions on a cheap chat model.
- **`custom`** — the host's `evaluate`: a fine-tuned encoder, a rules engine, or a cache in front of
  either.
- **`static`** — recorded decisions, keyed by the canonical request. **This is what CI runs**: no
  network, no credential. It is not a convenience — the live backend is non-deterministic, so it is
  the only backend a test may assert a number against. No test asserts a live numeric answer; a live
  call, if run at all, asserts shape only.

No port depends on a vendor SDK for any backend. The wire is one POST.

### Secrets, failures, and absence

Credentials resolve at call time from the **named** environment variable, and `${ENV_VAR}` header
references expand at call time. **No credential value and no expanded header value appears in any
log, metric, error message or returned value** — an authentication failure names the status and the
endpoint and nothing else. Transport and HTTP failures are classified through the §8 error tiers;
a backend's own limit error is surfaced with its reported cause intact, so a caller can tell a
limit from a transport fault.

**A host that constructs no `Classifier` observes byte-identical behaviour to a build without this
section**, and constructing one alters no request the client loop makes. This is proven by a test,
not asserted.

---

### Backends, images, cache and validation (change `add-classifier-backends`, ADR 0038)

Every default below is a **proposed default, owner to confirm**
(`openspec/changes/add-classifier-backends/design.md`, PD-1…PD-15). Fixtures:
`examples/judge/backends/`.

**Backend table** — data in every port; `supports` overrides the image column per classifier;
explicit `baseUrl`/`model`/`apiKeyEnv` still win. `${NAME}` in `baseUrl` expands at call time and
error text names the endpoint **unexpanded**.

| backend | baseUrl | model | apiKeyEnv | wire | images | image header |
|---|---|---|---|---|---|---|
| `typesafe` | `https://api.typesafe.ai/v1` | `jev-latest` | `TYPESAFE_API_KEY` | systemone | yes | yes |
| `openrouter` | `https://openrouter.ai/api/v1` | `typesafe/jev-1.14` | `OPENROUTER_API_KEY` | systemone | yes | yes |
| `cloudflare` | `https://api.cloudflare.com/client/v4/accounts/${CLOUDFLARE_ACCOUNT_ID}/ai/run` | `typesafe/jev` | `CLOUDFLARE_JEV_API_KEY` | cloudflare | model contains `clef` | no |
| `vercel` | `https://ai-gateway.vercel.sh/typesafe/v1` | `typesafe-ai/jev` | `AI_GATEWAY_API_KEY` | systemone | no | yes |
| `openai` | `https://api.openai.com/v1` | `gpt-6-luna` | `OPENAI_API_KEY` | decisions | yes | no |
| `custom` | required | `jev-latest` | *(none)* | systemone | required (`supports`) | yes |

Three wires: `systemone`, `cloudflare`, and `decisions` (OpenAI's Decisions API, below). Unknown backend:
`classifier: unknown backend "<b>" (want "typesafe", "openrouter", "cloudflare", "vercel", "openai" or "custom")`;
custom without declarations: `classifier: backend "custom" requires baseUrl and supports`.

**Key to host** (security, issue #155; the §8 client's *API key by host* rule applied to the classifier).
A caller-named `apiKeyEnv` is read and sent as `Authorization: Bearer …` to wherever `baseUrl`
points. Otherwise the backend's own variable is read **only when the dialled endpoint (after `${NAME}`
expansion) is that backend's own host over https** — the host of the table's `baseUrl`, compared
case-insensitively, userinfo and port ignored for matching, plus `*.openrouter.ai` for `openrouter`.
Any other host, plain http, and always `custom` (no default variable), send **no** key, and no error:
a keyless self-hosted server is legal, and credentials can still travel in `headers`. No
cross-backend fallback. Shared fixture: `examples/judge/backends/key-routing.json` (a capture server
per port asserts the `Authorization` of every request).

**Cloudflare wire** — `POST {baseUrl}` (no suffix) with
`{"input":{"images"?,"questions","state"},"model"}`; reply `{success, result}`, `result` may be
`{"state":"Completed","result":…}`. `success` not `true` ⇒ `classifier: cloudflare: envelope not successful` followed by `: <code> <message>` of `errors[0]` when present (code and message each omitted when absent; code rendered as written; nothing else of the envelope), through the same redaction and 200-character cap as any backend's reported cause — Cloudflare reports a missing balance, a bad model and a malformed request alike as HTTP 200 with `success:false`;
another run state ⇒ `classifier: cloudflare: run state "<s>"`.

**Decisions wire** (backend `openai`, issue #157, change `add-classifier-openai-decisions`). Recorded
from OpenAI's API reference (2026-11-08). `POST {baseUrl}/decisions` with `{"input","model","questions"}`.
`questions` is a **list in ASCII caller-key order**, and caller keys are **not** sent (no `name`). The
answers come back in order and are read by position.
- `noul` ⇒ `{"type":"predicate","instructions"}`; criteria, when present, are appended to the
  instructions as `"\n\nTrue means: <true>\nFalse means: <false>"`.
- `choice` ⇒ `{"type":"choice","instructions","choices":[{"value":<id>,"description"?}]}`, ids in ASCII
  order, an empty description omitted. The wire takes 2–255 options.
- `score` ⇒ `{"type":"score","instructions","levels":[{"label"}]}`, in rubric order.
- `input`: a string state verbatim; any other state as its canonical JSON text. With images (lifted and
  checked as above), one message `[{"role":"user","content":[{"type":"input_text","text"},
  {"type":"input_image","image_url":"data:image/<fmt>;base64,…"}…]}]`, images in collection order.
- Before any request: a raw question ⇒ `ClassifierUnsupported` (`classifier: <backend> (<model>) does not
  support raw question type "<t>"`); a one-option choice ⇒ `classifier: question "<key>": the decisions
  wire needs 2..255 choice options, got 1`; more than 400 questions ⇒ `classifier: the decisions wire
  takes at most 400 questions, got <n>`.
- Reply `{model, answers:[…], usage}` is normalised to the System One shape, then decoded, validated,
  cached and metered as any other. `probability` ⇒ `noul`. `choice` keeps `choice`, `confidence` and
  `probabilities` keyed by value, with booleans as `"true"`/`"false"`. `score` keeps `score` and
  `confidence`, with `probabilities` keyed by the 0-based level `value` and `legend` from the question.
  The decision is `calibrated: false`: Decisions models are not System One models, and no calibration
  claim is made. `usage` keeps `input_tokens` / `output_tokens`.
- A `refusal` answer ⇒ `classifier: decisions: question "<key>" was refused`, an error and never a "no".
  The other errors are `classifier: decisions: <n> answers for <m> questions`, `classifier: decisions:
  answer "<key>" is a <t> answer, not <want>` and `classifier: decisions: malformed reply`.
- No native batch: the API takes one `input` per request, so `states().evaluate` keeps its fan-out.
  Gateways serving the same wire (OpenRouter `api/alpha/decisions`, Vercel) work as `backend:"openai"`
  with a `baseUrl` override and a caller-named `apiKeyEnv`. They have no preset row until a live probe
  proves them.
Shared fixture: `examples/judge/backends/openai-decisions.json`.

**Images** (style `systemone` only; `static`/`custom`/`llm` get the state verbatim). A state with no
content part is sent verbatim. Otherwise walk it depth-first, object keys in ASCII order, arrays in
order: an image part with inline data becomes a reference string (the enclosing key if unused,
else the smallest unused `image<n>`, `n ≥ 1`) and an asset
`{"type":"image","format":"png"|"jpeg","data_base64"}` in a top-level `assets` map (cloudflare:
data URLs in `input.images`, in collection order); a text part becomes its text; any other part is
an error. Before any request: images on a backend without image support ⇒ `ClassifierUnsupported`
(`classifier: <backend> (<model>) does not support images`); then per image PNG/JPEG only, ≤ 16 MiB,
each side 280–1568 px (read from the PNG IHDR / first JPEG SOF), then ≤ 32 MiB per request — these
errors start `classifier: image "<ref>": `. Never resized, never described as text.
`TypeSafe-Danger-Zone-Images: true` is sent only when assets are present **and** the backend row says
so; host headers win.

**Value builders.** `classifier.state(v).evaluate(questions…)` = `evaluate` + fail-closed
validation. `classifier.states(v…).evaluate(questions…)` → one `{decision | error}` per state, in
order, ≤ 16 in flight; one failure never fails the batch; a duplicate question name fails before
any request; no states ⇒ empty list. `evaluateBatch` is unchanged.

**Cache** (opt-in `cache: {get(key) → string?, set(key, string)}`, systemone style only, nothing
when absent; `MemoryCache(ttl, max)` ships). Per **request**: joint calibration across a split
question set is unproven. Only validated replies are stored. Keys, with `canon` the canonical JSON
above and `E` the configured `baseUrl` unexpanded:

```
modelKey    = sha256hex(canon({"endpoint":E,"kind":"model","model":<requested>}))      -> served model
decisionKey = sha256hex(canon({"assets"?:A,"endpoint":E,"kind":"decision","model":<served>,
                               "questions":Q,"state":<state as sent>}))                 -> reply body
```

A hit sends nothing and sets `decision.cached` and the event's `cached`. When an alias starts
serving another model, the next live call re-points `modelKey`; otherwise the TTL is the guard. A
cutover gate (ADR 0038 D8) runs with no cache.

**Helpers.** `validateDecision(questions, decision)` — first failure, in order: missing answer
(question keys ASCII), unexpected answer (ASCII), then per key: type mismatch, noul ∉ [0,1], choice
not offered / probability key not offered / probability ∉ [0,1] / non-empty sum outside 1 ± 0.02 /
confidence ∉ [0,1], score ∉ [0, levels−1] / same probability rules over level indices / confidence;
messages start `classifier: invalid decision: ` and name `"<key>"`. `Thresholds{yes 0.8, no 0.2,
minConfidence 0.6}` — inclusive (`p ≥ yes`, `p ≤ no`, `confidence ≥ minConfidence`), no near-uniform
demotion; `Bands` unchanged. `chunkQuestions(questions, size)` — ASCII key order, `size ≥ 1`.

**Metric** — every `classifier.evaluate` event carries `questions` (count), `questionsHash`
(sha256 hex of `canonicalRequest(model, questions)`) and `cached`.

**Open union.** A raw question `{type, instructions, criteria?}` is sent as written (type
non-empty, no limits); an answer of an unknown type decodes to a raw answer `{type, value}`.

**`style: "llm"` is deprecated**, kept byte-identical as an alias for at least one minor release.

### Batch — `evaluateBatch(states, questions)`

The same questions over many states: each state goes through the per-state `evaluate` (every style),
at most 16 in flight by default, decisions returned **in state order**. It fails closed: the
**lowest** failing state's index is named (deterministic under concurrency) and no decisions are returned. No states is an error and sends nothing.
A native batch wire call per backend is not part of this contract.

### Simple judgments — `ask` / `gate` (change `add-judge-adapters`)

A thin layer over any `Classifier`; the wire is unchanged.

```
state     = map | context(ctx, message, extra?)            // sugar merges extra into the map
questions = [ noul(name, instructions),                     // ordered list; duplicate name = error
              choice(name, instructions, options),          //   naming the key, before any request
              score(name, instructions, levels) ]
bands     = { low: 0.30, high: 0.70 }                       // default; overridable per call

ask(classifier, state, questions, bands?)  -> { name: answer + (noul: band yes|no|uncertain,
                                                                choice/score: sure bool) }
gate(classifier, state, questions, rules, bands?) -> { action, target, escalated, request }
```

- Builders produce exactly the §8B `evaluate` inputs; the request body is byte-identical to
  hand-written maps.
- Cut-points are exclusive on the confident side: `p < low` → no, `p > high` → yes, else
  uncertain. A choice is sure iff `confidence > high` and not `nearUniform`; a score is sure
  iff `confidence > high`.
- `gate` rules (`below` / `at_least` / `is`) are first-match. An uncertain, unsure or missing
  answer escalates to `needs_input` with a §10 `Request` (`kind: "input"`, data:
  question, reason, answers). A gate never authorises; it only declines to decide.
- A missing answer's reason is exactly `missing answer "<key>"` (the question key verbatim
  between double quotes, never escaped: a key `a"b` gives `missing answer "a"b"`), and
  `data.question` is that key. The same verbatim quoting holds for every `"<key>"` / `"<name>"`
  below.
- An uncertain noul, or an unsure choice/score, escalates with reason exactly
  `uncertain answer "<key>"` (same quoting; no value or confidence in the reason, the answers
  travel in `data.answers`), and `data.question` is that key.
- A rule escalation's Request id is exactly `gate:<i>:<key>` (`i` = the rule's 0-based index in
  the rules as given, even when `skipUncertain` skipped earlier rules); the no-rule-fired
  escalation's id is `gate:default`, its `data.question` is `""`, its reason `no rule fired`.
  The Request `prompt` is free text and not part of this contract.
- Per rule, the checks run in this order: missing answer, then uncertain/unsure answer, then
  rule fit. So `skipUncertain` skips an uncertain answer even under a mis-typed rule. A rule that
  does not fit its answer's type (`is` on a noul/score, `below`/`at_least` on a choice, or no
  condition) escalates with a port-specific reason and is never skipped.
- `State(role, data)` puts `role` next to the data's fields at the top level (non-object data goes
  under `data`). The wire has no role field; the state carries it. **Each question names the state
  field it judges** ("Does `message_received` contain insults…"), and the role is never copied into
  question instructions (live evidence: ADR 0035 D7).
- `answer.value()` is the one number (noul probability, score value, choice confidence);
  `answer.choice()` is the picked option.
- `Policy{rules, default, bands, skipUncertain}`: a non-empty `default` is the no-rule-fired action;
  empty escalates (`reason: "no rule fired"`). `skipUncertain` skips uncertain rules instead of
  escalating on the first. It skips only a *present* uncertain/unsure answer; a missing answer
  still escalates.
- `Tape` records live decisions by call name and replays them by call name with no network. Replay
  is keyed by call name, not by the canonical request, so the replaying classifier is a
  `custom`-style classifier over the tape (a port may hand a recorded hit to `static`).
  Obtaining a replaying classifier for an unrecorded name never fails; the miss is reported when
  that classifier is **evaluated**, as an error whose message is
  `tape: no recorded decision for call "<name>"`, and no request is sent. Recording forwards to
  the live classifier and stores the decision under the name. The on-disk tape format is not part
  of this contract.
- Permitted naming idiom (behaviour identical): golang `JudgeAnswer` (`Answer` is §10); js named
  builders under `judge.` and `pick()` for the picked option (§8B's `choice` field would be
  shadowed); python rule field `is_`; clojure `:at-least`.
- Sanctioned idiom mapping (spelling differs, behaviour identical; `add-judge-adapters` O1/O3–O5):

  | port | apply a Policy | picked option | one-line static classifier | Tape record / replay |
  |---|---|---|---|---|
  | golang | `policy.Gate(ctx, c, st, qs)` (pure: `policy.Decide(answers)`) | `Choice()` | `StaticClassifier(Recorded(…))` | `tape.Recording(live)` / `tape.Replayer()`, name via `WithCallName(ctx, …)` |
  | js | `decide(c, st, qs, policy)` | `pick()` | `staticClassifier(…)` | `new Tape(live).classifier(name)` / `Tape.replay(entries).classifier(name)` |
  | python | `gate(c, st, qs, Policy(…))` | `choice()` | `static_classifier(…)` | `Tape(live).call(name)` / `Tape(recorded=…).call(name)` |
  | java | `policy.decide(c, st, qs)` | `choice()` | `Classifier.fromRecorded(…)` | `tape.record(call)` / `tape.replay(call)` |
  | csharp | `Judge.GateAsync(c, st, qs, policy)` | `Choice()` | `Classifier.FromRecorded(…)` | `tape.RecordAsync(call, live, st, qs)` / `tape.Replay(call)` |
  | elixir | `Judge.gate(c, st, qs, %Policy{})` | `Answer.choice/1` | `Judge.static/4` | `Tape.record/3` / `Tape.replay/2` |
  | clojure | `j/decide` | `j/picked` (`choice` is the builder) | `jev/static-classifier` | `j/recording` / `j/replaying` |
- Conformance: `examples/judge/state-cases.json`, `examples/judge/gate-cases.json`.

### Batteries — `*Classifier` values (change `add-judge-batteries`, ADR 0035 D3)

A battery is a `Classifier` plus a fixed question set and a fixed reading of its answers. It is
built on the simple-judgment layer above, never on a vendor, URL or model, so the same battery runs
on `systemone`, `llm`, `custom` and `static`. Every battery:

- builds `State(role, data)` with a default role sentence (overridable as `role`) and questions
  that name the state field they judge; **the default role and question text are contract**,
  pinned byte-for-byte by the static corpus in `examples/judge/batteries/`;
- accepts `bands` (default 0.30 / 0.70);
- has a standalone method returning a typed verdict carrying `calibrated` (false on error) and
  `error` (the classifier's error, or absent). A classifier error never propagates from a
  standalone method;
- takes a **required** `onError: "open" | "closed"` with no default when its error outcome is a
  policy choice (a missing one is a constructor error naming `onError`); the two routers take a
  `fallback` instead, which is their error outcome;
- is advisory: ToolGuard's `deny` is a policy aid, not a security control. Allowlists stay in code.

| battery | standalone → verdict | questions | reading | hook |
|---|---|---|---|---|
| ToolGuard | `check({name, arguments, description?})` → `action` allow\|ask\|deny, `reason`, `risk`, `sure` | one `score` `risk` (4-level rubric) | missing ⇒ ask `missing answer`; unsure ⇒ ask `uncertain`; `< askAt` (1.5) ⇒ allow `low risk`; `< denyAt` (2.5) ⇒ ask `medium risk`; else deny `high risk`; error ⇒ open: allow, closed: deny, `classifier error` | `beforeTool` |
| ToolRelevance | `select(prompt, [{name, description}])` → `selected`, `dropped` | one `noul` per tool, keyed by name | band no drops; yes/uncertain/missing keep; error ⇒ open: all, closed: none | `beforeLLM` → `tools` |
| SkillRelevance | `select(prompt, [{name, description}])` → `selected`, `dropped` | one `noul` per skill | as ToolRelevance | none (feed the S2 allowlist; never pass an empty `selected`, empty ⇒ all) |
| ToolResultFilter | `filter(query, chunks)` → `kept`, `dropped` (indices) | one `noul` per chunk, keyed `"0"`, `"1"`, … | as ToolRelevance | `afterTool` |
| IsComplete | `check(task, answer)` → `complete`, `p`, `band` | one `noul` `complete` | complete ⇔ band yes; missing ⇒ false, p null; error ⇒ open: true, closed: false | none (ADR 0035) |
| AgentRouter | `pick(task, agents, fallback)` → `agent`, `path`, `sure`, `probabilities` | one `choice` `agent` per level; a picked node with `agents` descends | unsure/missing/error at any level ⇒ `fallback` | none (host dispatches) |
| ContentGuard | `check(text)` → `action` allow\|review\|block, `flagged`, `uncertain`, `scores` | one `noul` per dimension (default `harmful`, `prompt_injection`; overridable as `dimensions`) | any yes ⇒ block; else any uncertain/missing ⇒ review; else allow; error ⇒ open: allow, closed: block | `beforeLLM` (block raises `content guard blocked: <names joined by ", ">`) |
| ModelRouter | constructed with the user's ordered `[{id, description}]` options; `pick(prompt, fallback)` → `model`, `routed`, `sure`, `probabilities` | one `choice` `model` | sure ⇒ the pick; else `fallback`. **Opt-in** (§8 *Right-size routing*) | `beforeLLM` → `model` |

**`asHook(next)`.** `next` may be absent and is never discarded (ADR 0035 D3.3).

- ToolGuard (`beforeTool`): allow ⇒ `next(ev)`. deny ⇒ short-circuit
  `{output: "denied by tool guard: <reason>", isError: true}`. ask ⇒ short-circuit
  `{output: "approval required: <name>", isError: true, metadata: {pending: Request}}` with
  `Request {id: "toolguard:<call id>", kind: "approval", prompt: "Approve the call to <name>? (<reason>)",
  data: {tool, arguments, reason, risk}}` — §10 path B. `next` is not called on deny or ask. An
  approved Request runs the tool directly (§10 does not re-enter `beforeTool`).
- AgentRouter with **duplicate names at one level**: the **first** node carrying a name is the one
  that counts — its description is that name's criterion and it is the node descended into; later
  duplicates are ignored (`agent-router.json` `duplicate-name-first-wins`). Never last-wins.
- A provider tool entry (openai `{function: {name, description}}` or anthropic `{name, description}`)
  whose `name` or `description` is absent or not a string reads as `""` for that field — never
  null/nil/`"null"`; a nameless tool is judged under the key `""` (`tool-relevance.json` `hookCases`).
- `beforeLLM` batteries judge the **latest user text** (walk back to the first `role: "user"`
  message with text; string content, or every `{type: "text"}` part joined with `"\n"`; a
  tool_result-only user message is skipped; `examples/judge/batteries/user-text-cases.json`). No
  text ⇒ plain delegation, no classifier call. The battery computes its override, calls `next` with
  the event as that override leaves it, and merges field by field: `next`'s fields win. ToolRelevance
  overrides `tools` (the kept provider entries, original order) only when it dropped one; ModelRouter
  overrides `model` only when routed to an id other than the turn's configured model.
- ToolResultFilter (`afterTool`): only a non-error result whose text output splits on the exact
  separator `"\n\n"` into ≥ 2 chunks, and which carries no non-text content parts, is filtered; kept
  chunks re-join with `"\n\n"`; the query is `{tool, arguments}`; `next` sees the filtered result and
  its override wins.
- Hooks judge every turn (no run identity to cache on).

Idiom (behaviour identical; constructor and method spelling follow each port):

| port | construct | methods | hook |
|---|---|---|---|
| golang | `NewToolGuard(c, ToolGuardOptions{OnError: OnErrorClosed})`, `NewModelRouter(c, models, RouterOptions{})`; input `GuardedCall`, `Item`, `AgentNode`, `ModelOption` | `Check` / `Select` / `Filter` / `Pick` | `AsHook(next)`; `LatestUserText` |
| js | `new ToolGuardClassifier(c, { onError: "closed" })`, `new ModelRouterClassifier(c, models, opts?)` | `check` / `select` / `filter` / `pick` (async) | `asHook(next?)`; `latestUserText` |
| python | `ToolGuardClassifier(c, on_error="closed", ask_at=…)`, `ModelRouterClassifier(c, models)` | `check` / `select` / `filter` / `pick` (async) | `as_hook(next=None)`; `latest_user_text`; block raises `ContentGuardBlocked` |
| java | `new ToolGuardClassifier(c, new ToolGuardClassifier.Options().onError(Batteries.OnError.CLOSED))`, `new ModelRouterClassifier(c, models)` | `check` / `select` / `filter` / `pick` | `asHook(next)`; `Batteries.latestUserText`; block throws `ContentGuardClassifier.BlockedException` |
| csharp | `new ToolGuardClassifier(c, new ToolGuardOptions { OnError = OnError.Closed })`, `new ModelRouterClassifier(c, models)` | `CheckAsync` / `SelectAsync` / `FilterAsync` / `PickAsync` | `AsHook(next)` (hooks are sync delegates and block on the call); `Batteries.LatestUserText`; block throws `ContentBlockedException` |
| elixir | `Toolnexus.Judge.ToolGuard.new(c, on_error: :closed)` → `{:ok, g}`; `AgentRouter.new/2`, `ModelRouter.new(c, models, opts)` return the struct | `check/2` / `select/3` / `filter/3` / `pick/4` (`ModelRouter.pick/3`); actions and bands are atoms | `as_hook(battery, next \\ nil)`; `Batteries.latest_user_text/1`; block raises `ContentGuard.BlockedError` |
| clojure | `toolnexus.batteries`: `(b/tool-guard c {:on-error :closed})`, `(b/model-router c models)` | `b/check` / `b/select` / `b/filter-chunks` / `b/pick` | `(b/as-hook battery next)`; `b/latest-user-text`; block throws `ex-info` |

- Conformance: `examples/judge/batteries/*.json` (recorded `static` calls → verdict) and
  `user-text-cases.json`.

## 8C. Vendor agents through the in-process seam (ADR 0041)

toolnexus does not ship a client per coding agent. It ships three vendor-neutral pieces; driving a
particular agent (which binary, which flags, which login, which quirks) is a **recipe** in the docs,
written by the caller on top of them. No public API names a vendor. Status: **all eight ports**.

1. **The seam** — `createInProcessClient({ generate? , generateStream?, … })` (§8 "In-process
   models"), including the streaming generate: text events become stream deltas as emitted;
   `thought`/`tool_call`/`tool_result` events pass straight to the consumer and are never executed.
2. **A plain ACP client** — the §8 ACP model source (`loadACP`), whose `generate`/`generateStream`
   plug straight into (1).
3. **The toolkit as an MCP server for an agent** — `toolkit.asMcpServer(config?)`.

### ACP client (`loadACP`) — passthrough, not policy

`ACPOptions` = the existing §8 options (`command`, `args`, `env`, `cwd`, permission hook, timeouts,
`onUpdate`) plus:

- **`mcpServers`** — a list of JSON objects sent as `session/new` `mcpServers` **verbatim and in
  order**: toolnexus does not validate, rename, reshape or pick between http/stdio forms. Absent ⇒ `[]`.
- **`sessionMeta`** — a JSON object sent as `session/new` `_meta`; the key is absent when not set.
- **`clientCapsMeta`** — a JSON object sent as `initialize` `clientCapabilities._meta`; absent when not set.
- **`model`** — passed through unchanged after `session/new`: `session/set_config_option
  {sessionId, configId:"model", value}`, and if the agent rejects that, `session/set_model
  {sessionId, modelId}`; both failing fails `loadACP`. toolnexus never lists or validates models.
- `args` and `env` reach the spawned agent untouched; `env` values are never logged.

Changing mode or model on a **running** client (#197) — no restart, same process, same `sessionId`:

- **`setMode(mode)`** — sends `session/set_mode {sessionId, modeId: mode}` (the same request the
  `mode` option sends once at load). The agent's error fails the call; the client stays usable.
- **`setModel(model)`** — exactly the `model` option's logic: `session/set_config_option
  {sessionId, configId:"model", value: model}`, and if the agent rejects that, `session/set_model
  {sessionId, modelId: model}`; both failing fails the call (both errors in the message), the client
  stays usable.
- Values pass through unchanged — toolnexus never lists or validates modes or models. The request is
  sent at once, not queued behind a running turn; when the change takes effect is the agent's call.
  On a closed client both fail with the closed-client error.
- Idiom: golang `SetMode(ctx, mode)` / `SetModel(ctx, model)`; js `setMode` / `setModel` (async);
  python `set_mode` / `set_model` (sync, like its `generate`); java `setMode` / `setModel`; csharp `SetModeAsync` /
  `SetModelAsync`; elixir `set_mode/2` / `set_model/2` (`:ok | {:error, reason}`); clojure
  `set-mode!` / `set-model!`; rust `set_mode` / `set_model` (async, `Result`).

Wire behaviour:

- `initialize` sends `clientCapabilities {fs:{readTextFile:false,writeTextFile:false},terminal:false}`
  (+ `_meta` when given).
- The agent is spawned without a shell in its own process group (ports without process groups kill
  the process tree); `close()` ends the group.
- A pending request fails with `agent exited before replying to <method>` as soon as the agent's
  stdout closes — never by waiting out a timeout.
- An agent→client **request** toolnexus does not implement (`fs/*`, `terminal/*`, …) is answered with
  JSON-RPC error `-32601` so the agent never waits on it.
- Each turn is one `session/prompt`; only `agent_message_chunk` text is the answer.
  **Streaming** (`generateStream`): `agent_message_chunk` → `{type:"text", delta}` as each update is
  read; `agent_thought_chunk` → `{type:"thought", delta, via:"acp"}`; `tool_call` /
  completed-or-failed `tool_call_update` → `tool_call` / `tool_result` with `via:"acp"`; an update
  carrying `rawInput` → `tool_call_args` (§8, ACP host hooks).
- Permission requests go to the caller's permission hook (default: first allow-kind option, as in §8).
  Which agent tools to allow is policy, and policy belongs to the caller.

#### ACP content parts (§1B over ACP; `openspec/changes/fix-acp-image-parts`)

**Outbound (`session/prompt`).**

- At `initialize` the client reads `agentCapabilities.promptCapabilities {image, audio,
  embeddedContext}` (each absent ⇒ `false`). Text is always allowed.
- Every message's content is flattened into **one** text block (the usual `role: content` lines +
  supersedes marker). A text part renders as its text; each non-text part renders **in its place** as
  its §1B description `<type> (<mimeType>, <N> bytes)` (N = decoded byte count; e.g.
  `image (image/png, 67 bytes)`), parts joined by `\n`. **Base64 never appears inside a text block.**
- Reading the OpenAI chat content array the seam receives: `text` ⇒ its text; `image_url` with a
  base64 data URL ⇒ image part; `image_url` with any other URL (including a non-base64 `data:` URL)
  ⇒ URL-only image part with an **empty** `mimeType` — never inferred from the URL — so its
  description is `image (, 0 bytes)`; `input_audio` ⇒ audio part `audio/<format>` (`mp3` ⇒
  `audio/mpeg`); `file` whose `file_data` is a base64 data URL ⇒ a part typed **by its mime**
  (`image/*` ⇒ image, `audio/*` ⇒ audio, else file) with `name` = `filename`. Any other item renders
  as its JSON. A data URL is accepted only as `data:<mime>;base64,<payload>` with a non-empty
  `<mime>`; anything else is not a data URL.
- `prompt` = `[ {type:"text", text}, …one block per non-text part, in message order… ]`:
  - image part with `data`, `image` advertised ⇒ `{type:"image", mimeType, data}`;
  - audio part with `data`, `audio` advertised ⇒ `{type:"audio", mimeType, data}`;
  - file part with `data`, `embeddedContext` advertised ⇒ `{type:"resource", resource:{uri:
    "attachment:///<name>", mimeType, blob:data}}` (`<name>` = the part's `name`, else `attachment`);
  - anything else — capability not advertised, or a URL-only part (no `data`) — gets **no block**;
    it reaches the agent only as its description in the text.

**Inbound (session updates).**

- An ACP `image` / `audio` ContentBlock (`{type, mimeType, data, uri?}`) becomes a §1B part: `data`
  set ⇒ `{type, mimeType, data}`; else `uri` set ⇒ `{type, mimeType, url:uri}`; neither ⇒ ignored.
  Other block types are not parts.
- **Completed/failed `tool_call_update`** — `content` is `[{type:"content", content:ContentBlock}, …]`.
  Text blocks concatenate into `output` with **no separator** (unlike the outbound `\n` join);
  image/audio blocks become the `tool_result` event's `parts`
  (in order). With no text, `output` = the parts' §1B descriptions joined by `\n` (the §0.4 MCP rule).
  Each part is also a `RunResult.files` entry with `from` = the tool call's current name (its
  `title`, else `kind`, renamed by a later non-empty `title`) and `callId` = the `toolCallId`.
  The event's `parts` are full §1B parts **with `data`** (as in `RunResult.files`): a stream event
  is a value handed to the host, not a log line, so the §8 "never render `data`" rule (logs,
  observability events, error text) does not strip it.
- **`agent_message_chunk`** carrying an image/audio block is never answer text: it becomes a
  `RunResult.files` entry with `from:"acp"`, `callId:""`. If the turn's answer text is empty and the
  agent sent such parts, the answer is their §1B descriptions joined by `\n`.
- These files travel out of the in-process seam as the response's `files`
  (`InProcessResponse.Files` in Go) and are appended to `RunResult.files` **after** the files of the
  client's own tool calls, in arrival order — for `run` and for `stream`'s `done` result alike.
  `toolCalls` / `toolCallCount` are unchanged (agent-side tool calls are not client tool calls).

### `toolkit.asMcpServer(config?) -> { url, token, close() }`

Serves the toolkit for a local agent to call, built on the §7C server (same tool mapping, same
`MCPServeConfig {name?, version?, tools?}` filter; tool names verbatim — the `skill` tool stays `skill`).

- Listens on `127.0.0.1:<ephemeral>`; `url` = `http://127.0.0.1:<port>/mcp`. Other paths ⇒ 404.
- `token` = 32 random bytes, lowercase hex (64 chars), fresh per call, never logged. Every request
  must carry `Authorization: Bearer <token>`, else **401** with `WWW-Authenticate: Bearer`
  (constant-time compare).
- With a valid token, `POST /mcp` is the stateless §7C streamable-HTTP endpoint; any other method
  ⇒ **405** (a stateless endpoint has no server-sent stream to hold open).
- `close()` stops the listener; idempotent.

The caller builds whatever `mcpServers` entry its agent accepts, e.g. ACP http:
`{"type":"http","name":"toolnexus","url":url,"headers":[{"name":"Authorization","value":"Bearer "+token}]}`.

**Not in the library** (recipes in the docs): per-vendor launch styles or enums, one-shot CLI
transports and reply parsing, prompt preambles or system hints, permission allow-lists keyed on
vendor tool titles, isolation flags, stdio↔HTTP bridges, model lists.

Conformance: `conformance/acp-client/cases.json` — `stream.inProcess`, `stream.acpDrip`,
`passthrough`, `liveSwitch`, `agentExit`, `unknownRequest`, `asMcpServer`.

## 8D. Harness styles — `freehand` and `codemode` (opt-in, issues #262 / #263)

Two **separate, opt-in clients** built only on the public API of every port. Core is untouched and a port that never imports them behaves byte-identically. Each lives in its own package/module/assembly (`harness/freehand`, `harness/codemode` or the port's idiom). Naming: no library prefix (`FreehandClient`, `CodeModeClient`; Go `freehand.NewClient`, `codemode.NewClient`). Both expose `run(prompt)`.

**Trusted mode.** Selecting either style drops the guard layer on purpose. On first construction in a process each MUST print ONE warning to stderr naming what is off; `acknowledgeTrusted: true` silences it.

### freehand
Modelled on Microsoft's FreeHand (MIT; https://github.com/microsoft/FreeHand): the model gets a shell, its own context and a meter, and decides everything else. The goal is **lower context**: a fixed ~170-word prompt, one tool, nothing added that decides something for the model (no plan mode, todo tool, sub-agent tool, automatic compaction or approval prompt). It is opt-in, trusted mode, never the default, and (as FreeHand itself reports) suited to frontier models; weaker models keep the default client or `KeepTools`. OpenSpec `freehand-minimal-default` holds the rationale and scenarios.
- **One tool.** The model sees exactly `bash`, plus any `relay` tools of the host toolkit (host-executed declarations cannot run in a shell). `bash` takes `command` and `timeout_s` (integer; `timeout_seconds` accepted), runs `bash -lc` (configurable `Shell`; default timeout 120 s) and returns the combined output, then one newline when that output is non-empty (always, so everything before the last newline is the output byte for byte), then a tail line `[exit RC, S.Ss]` (S with one decimal; RC is 128+N in every port when the shell itself was ended by signal N other than the timeout's: 137 for KILL) or `[killed after Ts timeout]`: `hi\n` gives `hi\n\n[exit 0, 0.0s]`, empty output gives `[exit 0, 0.0s]`. Output longer than `ToolOutputMaxChars` (code points; unset = default 40000; negative = no cap) is cut in the middle: first `limit/2` and last `limit - limit/2` characters with `\n…[N chars truncated; full output: PATH]…\n` between them. The full output is always written to `<stateDir>/outputs/t<TTT>_c<K>.txt` (turn zero-padded to 3, K = call index in the turn from 1). `history` (`drop: [call ids]`, stub `[pruned by model: call ID]`, batched by `PruneEveryTurns`) exists only with `KeepHistoryTool`; the 0.32 surface (every host tool plus `bash`, optional `history`) only with `KeepTools`. `ModelTools` (a list of tool names, builtin or not) keeps those host tools as model tools beside `bash` on the default surface: offered as they are, not bridged, not listed by `tn-tool list`, not counted in the tools line; names the toolkit lacks, `bash` and `history` are ignored, and `KeepTools` ignores it.
- **Context is a file.** `<stateDir>/transcript.json` = `{"items":[...]}`, written atomically after every turn. Items: `{"id","role":"user","parts":[...]}`, `{"id","role":"assistant","parts":[...],"calls":[{"id","name","args"}]}`, `{"id","role":"tool","call":ID,"parts":[...]}`, `{"id","role":"note","text":"[harness] ..."}`. The file never depends on the provider style; the harness converts to and from the client's wire messages. Before every model call, if the file's SHA-256 differs from the remembered one, it is parsed and validated (an `items` array of objects; first item role `user`; every call id has exactly one `tool` item after the `assistant` item that made it, and every `tool` item follows the assistant item that made its call); items appended since the last save are kept after the edited ones. Adopted: note `[harness] loaded your edited transcript.json (B -> A items; the T items of the current turn were appended after them).` (the `; the T ...` clause only when T > 0). Refused: note `[harness] transcript.json was edited but could not be loaded (<reason>); the previous transcript is used.` and the bad bytes are not reported twice. Rejected by the provider (HTTP 400, or 422 naming messages/input) while carrying an edit: restore the last accepted transcript, note `[harness] the provider rejected your edited transcript.json; restored the last accepted version.`, retry the call once. The host's conversation store keeps the unedited messages. Hosts are told through `OnTranscriptEdit`.
- **Meter (default on, `NoMeter` off).** After every model call that reported usage a note is appended: `[harness] turn N | context C / W tokens | total in I (cached K) out O | $X.XX | M.M min elapsed`. C = last request's input tokens including cache reads and writes (anthropic: input + cache read + cache write; openai: prompt tokens, which already include the cached part); I, K and O are the run's sums of that input count, of cache-read tokens (K is part of I) and of output tokens; ` / W` omitted when the window is unknown; ` | $X.XX` omitted when the host's `Cost` is absent or not-ok (unknown is never shown as zero); thousands separated by `,`; M = wall minutes since the run began, one decimal.
- **First-message context block.** When a transcript is new, a leading `user` item is inserted before the first user message, only if non-empty, with these lines in order, each omitted when empty: `Environment: cwd PATH | OS GOOS | shell NAME | date YYYY-MM-DD | git root PATH`; `Skills (read a skill's SKILL.md when a task matches):` then `- NAME: DESCRIPTION (PATH)` per described skill in code-point order (a data skill with no file lists `(tn-tool call skill '{"name":"NAME"}')` in place of PATH); `N more tools are reachable from bash (SERVERS): tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.` (SERVERS = MCP server names, comma-separated; parenthesis omitted with none); `Attachments (files on disk, open them from bash):` then `- PATH  MIME  NAME  BYTES bytes`. The core skills catalog (§0.10) is never sent.
- **System prompt (pinned; does not vary with the toolkit; joined to the host prompt per `PromptMode`, append by default; `Options.Prompt` replaces it).** `{transcript_path}` is the only placeholder.
  1. `You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.`
  2. `Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.`
  3. `Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {"type":"image","url":"file:///path/to/image.png"} as a part of an item in that file; you will see it on the next turn.`
  4. `After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.`
  Paragraphs are joined by a blank line. With `KeepHistoryTool`, `Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.` is added after paragraph 3.
- **Images and other attachments.** Stored form in the file: `{"type":"image"|"file"|"audio","mimeType","name","blob":"<sha256hex>.<ext>","bytes":N}`, bytes under `<stateDir>/blobs/`. Input form (model edits only): `{"type":"image","url":"file:///abs.png"}` or a path relative to bash's directory. A loaded input form must be a regular file (symlinks resolved) under the working directory, the state directory or the OS temp directories, be png/jpeg/gif/webp by magic bytes, and be at most `ImageMaxBytes` (default 20 MiB); it is copied to `blobs/<sha256>.<ext>` and rewritten to the stored form, otherwise replaced by `[image not attached: REASON]` (`not found`, `not a regular file`, `outside allowed folders`, `not an image`, `too large`). Host-supplied parts (`RunParts`, §1B) of kind image, file and audio are stored the same way; at render time a stored part becomes a §1B part with `data` when the style supports that kind, otherwise the text `[KIND attached: blobs/NAME MIME BYTES bytes; open it from bash]` for that request (never a typed error). A `ContentPart` never holds a path (§1B); paths exist only in the file and the context block. A bridged tool's non-text parts are saved to `blobs/` and announced after its text output by `[KIND saved: PATH MIME BYTES bytes; add it to transcript.json to view it]`.
- **Other host tools: `tn-tool`.** Every non-builtin host tool (mcp, custom, native, http, a2a, media, skill) is callable from bash: `tn-tool list [PREFIX]` prints one `NAME - DESC` line per tool whose name starts with PREFIX, sorted by code point (DESC = trimmed first description line, first 120 code points plus `…` when longer); `tn-tool help NAME` prints the name, the full description and the compact sorted-key input schema; `tn-tool call NAME '<json>'` prints the tool's text output and exits 0, or exits 1 for an error result or a gate's denial. Usage errors go to stderr with exit 2 (`tn-tool: unknown tool NAME`, `tn-tool: invalid JSON arguments: <reason>`, `tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]`). `list`/`help` lines and stderr error lines end with `\n`; an `exit N` reply prints its output on stderr.
- **Bridge transport and gating.** A POSIX `sh` script in a private (0700), absolute, clean per-adapter directory prepended to bash's `PATH` (the prefix is added only for POSIX shells: bash, sh, dash, zsh, ksh, ash, busybox; `TOOLNEXUS_BRIDGE`, `TOOLNEXUS_CALL_ID`, `TOOLNEXUS_RUN` set per command), talking to the host over named pipes; no network listener; needs only `sh`, `mkfifo`, `cat`, `rm`, `base64`; request lines over 512 bytes go through a file. The request carries a per-bash-call `run` token so concurrent runs resolve their own toolkit, context and parent. A bridged call passes the host's BeforeTool and AfterTool like a model call (id `<parent>.<n>`, `ParentID` = the bash call id, `ToolContext.callId` = that id, no `tool` metric); a deny prints the gate's output and exits 1; a hook error is non-fatal (`tn-tool: hook error: <msg>`, exit 1); a result carrying a suspension (§10) skips AfterTool (`tn-tool: NAME needs host input and cannot run from bash`, exit 1); a panicking tool becomes an error result. Cancelling the bash call or `Close` cancels in-flight calls (`tn-tool: bridge closed`, exit 1). The hooks a bridged call passes are `Options.Hooks` when set, else the hooks of the client the adapter is layered on, resolved per run from that run's `RunInfo.HostHooks` (§8D.1), however the adapter is layered (`Attach`, `ClientOptions.Harness`, `WithHarness`) and even when one adapter is layered on several clients, so wrapping an adapter never silently skips the host's permission hooks and one client's hooks never gate another client's run; with neither, bridged calls run ungated. Bare `New` without `Options.Hooks` prints a one-time notice saying so, even when `acknowledgeTrusted` is set. If the bridge cannot start (e.g. Windows) that run falls back to the `KeepTools` surface and prompt with one warning. Linux and macOS; Windows unrun.
- **Compaction and the rest.** Threshold compaction and stop-recovery are off; the host's reactive overflow compaction (provider says the request is too long) stays as the last resort; `KeepHostCompaction` keeps the host's threshold compaction too. `ExcludeEnv` (glob patterns; default none) removes matching variables from bash's environment; the host's BeforeTool on `bash` is the place for a command policy.
- **Host adoption.** Freehand layers over the host's client (HTTP or in-process; the openai and anthropic loop styles, the only ones any port has; streaming), toolkit, hooks, system prompt, budgets (the host's `MaxTurns`/cost limits always win) and conversation store, replacing none. `StateDir` defaults to a private per-run directory under the OS temp dir, removed on `Close`; a host-supplied one is used as given (a subdirectory per conversation id when known), kept on `Close`, and a resumed conversation continues from its files. A resumed run whose host history has no more messages than when the file was last synced (the host rewound or dropped turns) rebuilds the transcript from the host history, keeping only the context block; a host that edits earlier turns in place without shortening them must remove that conversation's state directory itself. Before every call the system message sent has the core text's transcript path re-rendered to this run's `transcript.json`, so a system message stored by an earlier run (often naming a private directory removed since) never points the model at a missing file. Concurrent runs never share a directory. Callbacks: `OnTranscriptEdit(Turn, When, ItemsBefore, ItemsAfter, BytesBefore, BytesAfter, Result)`, `OnMeter(MeterUsage)`. `Shell` may run commands elsewhere (e.g. `docker exec`); `TranscriptPathInShell` overrides the path shown in the prompt.
- **`KeepTools` (opt-in)** keeps the 0.32 surface: every host tool stays a model tool, `bash` replaces the builtin bash, `history` is added, the 0.32 adapter prompt is used; `HideOtherBuiltins` (deprecated) drops the other builtins.

### codemode
- The model sees exactly `REPL` (`code`, `detach?`) and `Poll` (`handle?`, `wait?`). The wrapped toolkit's tools exist only as `ops.<name>(args)` (returns a string; also `ops.a.b(args)`, `ops["a.b"](args)`, `call("a.b", args)`) inside a script that runs in one long-lived node or bun session over the code runtime (§8D "Runtime protocol v1", below); `print(...)` prints a line; `Promise.all` fans out. Top-level `const`/`let`/`function`/`class` declarations persist between `REPL` calls. The reply is the printed lines, then the value of the last expression statement. It is a harness (§8D.1): the host's system prompt, hooks and `MaxTurns` are kept and the adapter's prompt is appended.
- Inner calls (the `ops` calls) do NOT pass BeforeTool/AfterTool/permission gating by default (trusted mode); the outer `REPL` call is an ordinary tool call a host can gate. With `InnerHooks` (and the same hooks passed to the adapter) each inner call passes the host's BeforeTool/AfterTool with `ParentID` = the `REPL` call id and id `<parent>.<n>`; a BeforeTool result denies the call and a BeforeTool `Args` rewrites it.
- `detach:true` returns `script <handle> detached; call Poll` (the handle is the run id); `Poll` waits for all detached scripts (or the one named by `handle`) and returns `script <handle>: <output>` lines, or `(no pending events)`; `wait:false` returns without waiting. Finished runs stay pollable.
- A syntax error or an unknown operation fails before anything runs: `error: check failed` then `<line>:<col> <message>` lines, with `(did you mean <op>?)` for a near miss.
- A script is killed at `scriptTimeout` (default 120 s) and the model gets `error: script timed out`; the clock pauses while a call flagged waiting is outstanding. A synchronous infinite loop is killed by the host watchdog (the child is killed and the session state is lost; the next call opens a fresh session). No child process may outlive its run or the host's `Close`. A throwing script returns `error: <message>`. A missing or too-old runtime is a construction error naming the runtime.

### Cache-token metrics (issue #261, item 1)
The "llm" MetricEvent carries `cacheReadTokens` / `cacheWriteTokens` (default 0). `promptTokens` stays as the provider reports it: **anthropic excludes** cache tokens (context = prompt + cacheRead + cacheWrite), **openai includes** the cached part. `toolnexus_llm_tokens_total` gains `type="cache_read"` / `type="cache_write"` series ONLY when the value is > 0, so output with no cache data is unchanged.

## 8E. Long autonomous runs - verify, resume, cache share (issue #261, items 2-5)

All opt-in or additive; absent options leave every existing byte unchanged.

### Verify-and-retry
`ClientOptions.verify` (idiomatic casing) is a caller function `verify({text, messages, turn}) -> {ok, output}` (it may be async/throw; a throw counts as `ok:false` with the error text as output). It runs when the model finishes WITHOUT tool calls. On `ok:false` the loop appends `output` as one plain user message and continues, counting each as a verify retry (separate from the turn cap but a retry still consumes a turn). `maxVerifyRetries` default 3. Outcomes: `ok:true` -> normal `done`; retries exhausted OR no turn remains -> `status:"incomplete"`, `limit:"verify"` (never a silent done). `RunResult.verify = {passed, retries, output}` is present iff `verify` was configured. This replaces the afterRound workaround and works on the last allowed turn.

### Resume after a limit stop
`RunResult` gains `conversationId` (the id used by ask/askStream; empty/absent for run() without an id) and `resumable` (true iff status is "incomplete"). A run that stops "incomplete" (maxTurns, verify, budget) MUST have persisted its history; calling ask again with the same id continues from it. Stored history never holds an assistant tool call without its result: a cancelled or failing turn is stored whole, and any tool call left unanswered is closed with the existing synthetic `interrupted` result (§8), so a later resume sees a consistent transcript.

### Cache-hit share
The "llm" MetricEvent gains `cacheHitShare` (float 0..1, 0 when no cache data) = cacheRead / total input where total input = promptTokens + cacheRead (+ cacheWrite) for anthropic and = promptTokens for openai (which already includes cached). Compaction MUST keep the system prompt and tools prefix byte-identical and compact only whole older turns (stable boundary); a test pins this. Prometheus is unchanged (derive the share from the counters).

### Minimal preset
There is no separate preset: the `freehand` harness (§8D) is the documented minimal harness (short fixed prompt, `bash` only, model-edited context, no forced compaction). Weaker/local models keep the default client.

### 8D.1 Harness adapters (all eight ports; Go is the reference)

A harness is an object with `Tools(base)`, `Prompt(base)`, `Hooks()`, `ClientOverrides()` and `Close()` (idempotent). `ChainHooks` composes BeforeLLM, AfterLLM, BeforeTool, AfterTool and AfterRound in argument order, host first; a harness never overwrites the host's hooks or system prompt, and host budgets (MaxTurns) win over `ClientOverrides`. Harnesses register by name with an integer `HarnessAPI` (1); an unknown name or API mismatch fails at client creation. With no harness set behaviour is byte-identical to a plain client. Built-ins: `freehand` (one `bash` tool, editable `transcript.json`, meter, `tn-tool` bridge and attachments as in §8D freehand; configurable shell) and `codemode` (REPL + Poll over a code runtime, `InnerHooks` opt-in). Status: golang only; tracked in `openspec/changes/harness-adapter-seam`.

Seam additions the freehand transcript needs (golang; OpenSpec `freehand-minimal-default`). Each is inert when no harness uses it, so a plain client stays byte-identical:
- `LLMOverride.Send` (BeforeLLM): the messages sent for THIS call only. Unlike `Messages`, which replaces the loop's working messages and so reaches the conversation store, `Send` is never kept; the store holds the unedited conversation. `ChainHooks` merges it (a later hook wins).
- `ClientOverrides.OnRejected(ctx, RejectedEvent{Turn, Status, Body, Messages})`: offered a provider error (`ProviderError`; never a context overflow, which stays with `CompactOnOverflow`) at most once per turn, before reactive compaction, in every loop (openai/anthropic, streaming or not). A non-nil `LLMOverride` (`Messages` and/or `Send`) retries the call with it; nil lets the error take its usual path. Harnesses chain: the first non-nil answer wins.
- `AfterLLMEvent.Usage`: the usage of that one call (streaming: the run totals minus their values before the call), so a meter can compute the request's context size per style.
- `RunInfoFrom(ctx)` → `RunInfo{ID, ConversationID, Style}`: set on the run context by every Run/Ask/stream entry point (ID unique per run, ConversationID the ask/stream id when there is one), so a harness can key per-run state and pick a per-conversation directory.
- Optional interface `RunTools{ ToolsForRun(ctx, base) *Toolkit }`: when a harness implements it the client calls it, with the run context, instead of `Tools(base)`. Run end is the cancellation of that context: with a harness set, the client cancels the run context when the run (or stream) returns, even if the caller's context never ends. Optional interface `RunEnder{ EndRun(ctx) }`: called synchronously at that point, before control returns to the caller (an `AfterFunc` on the context would fire on another goroutine, possibly after the next run began). `RunInfo.HostHooks`: the host's own hooks on the client running the run, before any harness's hooks were chained on (nil when none); a harness that runs tool calls on the model's behalf gates them with these.
- `PartSupported(style, part) bool`: whether a §1B part has a wire form in a style, so a harness can replace an unsupported kind with text instead of failing the call.

Golang notes against §8D freehand: the Go client has no threshold compaction (only the reactive `CompactOnOverflow`), so `KeepHostCompaction` only keeps stop recovery on; Go has no gemini client loop (§8 styles openai and anthropic only), so the gemini item conversion has nothing to run against in Go; a final answer given on exactly the last allowed turn gets no AfterRound and reaches `transcript.json` at the next run of the same conversation (resume rule); Windows is unrun (the bridge falls back to `KeepTools` there).

Port notes against §8D freehand (all ports pass `conformance/freehand/`): no port has a gemini client loop (Gemini is a schema adapter only, §0 item 7), so there is no gemini item conversion; Java cannot start bash in its own process group and kills the descendants it can see; a shell ended by signal N that was not the timeout reports `RC` 128+N in every port; C# decodes bash output as UTF-8; Elixir kills a cancelled bridged call instead of answering `[cancelled]`; ports without a relay tool source (JS, Java, Elixir) keep the rule with nothing to exercise it.

### 8D.2 Process ledger

Each code-runtime child gets a JSON file in the toolnexus state directory (`$XDG_STATE_HOME/toolnexus/procs`; macOS `~/Library/Application Support/toolnexus/procs`; Windows `%LOCALAPPDATA%`) with `pid`, `startedAt` (UTC RFC 3339), `procStart`, `hostPid`, `hostStartedAt`, `runtime`, `runtimeVersion`, `sessionId`, `lastSeenAt`, written atomically before the first script and removed on clean close. Children carry an argv tag and `TOOLNEXUS_PROC`, and exit when stdin closes. `ReapStale(olderThan, dryRun)` kills a candidate (host dead or older than the bound, never the current host) only if the live process's start time equals `procStart`; otherwise it removes the entry and kills nothing. SIGTERM, then SIGKILL after a grace period.

## 8D. Runtime protocol v1 (code runtime)

A **code runtime** executes a model-written script against a set of host operations and keeps variables between scripts. node and bun run one shared, dependency-free driver (`conformance/code-runtime/driver.mjs`) that every port embeds byte-identically; CI hashes it. Behaviour is pinned by `conformance/code-runtime/cases/*.json`, replayed by `conformance/code-runtime/run.mjs <node|bun>`. Protocol version: **1**. node and bun are trusted-mode engines, not sandboxes.

### Transport

UTF-8 JSON, one message per line, on the child's stdin (host to engine) and stdout (engine to host). stderr is free text. The engine **exits when stdin closes** (the primary orphan defence). Host to engine requests: `{"id":<n|string>,"method":M,"params":{...}}`. The engine answers each with `{"id":...,"ok":true,"result":...}` or `{"id":...,"ok":false,"error":"..."}`. Engine-initiated messages carry no `id` of a request: `{"log":"text","run":R}` and `{"call":{...}}`. Host replies to a call with `{"callResult":{"id":C,"ok":true,"result":...}}` (or `"ok":false,"error":"..."`).

### Methods

| method | params | result |
|---|---|---|
| `version` | | `{protocol:1, driver, engine:"node"|"bun", engineVersion}` |
| `capabilities` | | `{protocol, methods[], features[], limits[], timeouts[]}`; features today: detach, poll, pause-clock, vars, reset, check, limits |
| `create` | `operations:[{name, schema?, waiting?}]`, `limits?` | `{operations:n}`; replaces the operation set |
| `session.open` / `session.close` | `session` | `{}` / `{closed}`; close cancels the session's runs |
| `session.vars` | `session` | `{vars:[{name,type,preview}]}` sorted by name; type is number, string, boolean, array, object, null, function or class; preview is at most 80 chars |
| `session.reset` | `session` | `{cleared:n}`; cancels runs and empties the scope |
| `run` | `session, run, src, input?, timeout_ms?, detach_ms?, limits?` | see below |
| `poll` | `handle, wait_ms?` | `{status, done, value?, error?, events:[...]}`; events are the log lines since the previous poll; `wait_ms` long-polls until done |
| `cancel` | `run` | `{cancelled:bool}` (false when unknown or already finished) |
| `check` | `src` | `{diagnostics:[{kind,line,col,message,hint?}]}`; runs nothing |

A `run` id is chosen by the host, must be unique among running runs, and doubles as the poll handle. Final run reply: `{id,status,ok,result|error,events}` with `status` one of done, error, cancelled, timeout, limit (plus `cancelled`, `timeout` or `limit` booleans or names). A syntax error or unknown operation fails the run before anything executes: `{ok:false,error:"check failed",diagnostics:[...]}`. If `detach_ms` is set and the run is still going after that many ms, the engine answers `{id,ok:true,detached:true,handle}` and the run continues; its outcome is read with `poll`. Finished runs stay pollable (last 256). Results must be JSON; `undefined` is `null`.

### Scripts and sessions

A script is an async function body. `ops.<name>(args)` (also `ops.a.b(args)`, `ops["a.b"](args)`, `call("a.b", args)`) calls a host operation and returns a promise; `print(...)` emits a log line; `input` is the run's input. Standard globals and timers are available. Top-level `const`/`let`/`var`, `function` and `class` declarations (including destructuring and multi-line forms) persist in the session scope and are visible to later runs; re-declaring is allowed. The value of the **last top-level statement, when it is an expression**, is the run's result (`return x` also works). Rules that are part of the contract: statements are found by a real scanner (strings, nested template literals, comments, regex literals, brackets), not by line; a newline ends a statement unless the previous token is an operator or the next begins with an operator, `.`, `,`, `?`, `:`, `else`, `catch`, `finally`; a line starting with `(`, `[` or a template literal begins a new statement (ASI guard). An `ops`/`call`/`print` call made by a function defined in an earlier run is attributed to the run that is executing it.

### Calls

`{"call":{"id":C,"run":R,"session":S,"name":"read","args":{...},"waiting"?:true}}`. Every call names the run and session that made it. `waiting` is true when the operation was declared `waiting:true` in `create`, or the script passed `{waiting:true}` as the second argument; while any waiting call of a run is outstanding that run's `timeout_ms` clock is **paused**, and it resumes with the remaining time when the last one returns. A failed `callResult` rejects the script's promise with that message (catchable).

### Stops

Cancel, timeout and limit stops are **uncatchable**: the engine never settles that run's pending promises and any later ops call from it never returns, so no `catch` or `finally` runs again; the session and its variables survive. Limits: `max_calls` (calls per run) and `max_events` (log lines per run), from `create.limits` or `run.limits`; exceeding one stops the run with `status:"limit"`. A **synchronous** infinite loop cannot be interrupted inside node or bun: the engine stays silent, so the host MUST keep its own watchdog and kill the child (session state is lost).

### check

Reports, without running anything, syntax errors and references to unknown operations (`ops.x`, `ops["x"]`, `call("x")`) as `line`/`col` (1-based) with `message`, and a `hint` (nearest operation by edit distance, at most 2) for unknown names. Lexer errors (unterminated string, template or comment, unbalanced bracket) are exact; other syntax errors are located at the start of the offending statement. `message` text differs between engines and is not part of the contract. Only names and syntax are checked, not argument schemas.

### Engines

Verified minimums: node 22.23.2 and 24.18.0, bun 1.3.14 (node 18 is the intended floor and not yet run). Hosts resolve the engine and version at client creation and fail with a typed error naming the cause when it is missing or too old. The driver is written to a state directory as `driver-<sha256>.mjs` and run by path so stdin stays the protocol channel.

## 9. Go CLI (`toolnexus`)

A single binary that wraps the library into a continuous interactive agent loop —
opencode's run loop, distilled.

```
toolnexus run \
  --config   mcp.json \         # MCP servers (optional)
  --skills   ./skills \         # skills folder (optional, repeatable)
  --base-url https://openrouter.ai/api/v1 \
  --style    openai \           # openai | anthropic
  --model    openai/gpt-4o-mini \
  --system   "You are a helpful agent." \
  [--once "do X and exit"]      # single-shot instead of REPL
```

- API key from `--api-key` or env (`OPENROUTER_API_KEY` / `OPENAI_API_KEY` / `ANTHROPIC_API_KEY`).
- Builds a `Toolkit` from `--config` + `--skills`, a unified client, then loops:
  read a line from stdin → `client.Run(line, toolkit)` → print the answer → repeat.
- `toolnexus tools --config ... --skills ...` lists the resolved tools and exits.
  `toolnexus --help` documents flags.
- Ctrl-D / `exit` quits; the toolkit is closed (MCP servers torn down) on exit.

---

## 10. Suspension — `Pending` / `waitFor`

Some tools can't finish in one shot: they need an **out-of-band, asynchronous
resolution** — a human logs in, approves a trade, uploads a file, replies "YES".
This is one idea, not one feature: *login* is just the `kind:"authorization"` case.
There is **no auth subsystem** — there is a suspend/resume primitive, and auth is
data on top of it.

The whole thing in one sentence:

> A tool may return **`Pending(request)`** instead of an answer. The client calls the
> host's **`waitFor(request) → answer`**, then **retries the tool** and resumes.

Everything crossing a boundary is **data** (`request`, `answer`) — so this works
identically across the ports, across processes, across agents (A2A), and across
restarts. Only the host's `waitFor` is behavior, and it is not the engine's business:
it may open a browser, message a channel, watch a file, or forward to another agent.

### `Pending` (rides on `ToolResult` — no signature change)

`execute` still returns a `ToolResult`. A result is a **suspension** iff its
`metadata.pending` is present and is a `Request`:

```
ToolResult {
  output:   string             // human-readable fallback ("Login required: <url>")
  isError:  true               // it did not produce a usable answer
  metadata: { pending: Request }
}
```

Keeping it on `metadata` (not a new return type) is deliberate: the uniform
`execute(args,ctx) -> ToolResult` contract (§0.1) is untouched, so no port changes a
signature. A convenience producer helper MAY exist —
`authRequired(url, prompt?)` → a `ToolResult` with `metadata.pending =
{ kind:"authorization", url, prompt }` and a generated `id` — but it is sugar, not
required.

### Two ways to raise one — a tool, or a `beforeTool` hook (path A / path B)

A suspension is produced by the **result**, never by who produced the result. So there
are exactly two paths, and the loop cannot tell them apart:

- **Path A** — the tool's own `execute` returns the pending-carrying `ToolResult`.
- **Path B** — a `beforeTool` hook (§8) short-circuits with `{ result }` whose
  `metadata.pending` is a `Request`. The tool never runs.

Both are detected by the same check on the result the tool step produced, so path B gets
the whole of §10 for free: resolved inline by `waitFor` → the loop re-enters the tool
step with the `Answer` in `ctx`; no `waitFor` → `Status "pending"` carrying that
`Request`, resumable durably. The `AfterTool` skip and the pending-not-error metric
classification apply identically.

Path B is what lets a policy gate ask a human **without the guarded tool being reached
at all** — the tool is not executed, not even to be denied. A `Guardrail` (§7D) cannot
express this, because it returns a string: allow or deny, two states. A gate needing a
third (ask) belongs on `beforeTool`.

```
hooks.beforeTool = (ev) =>
  needsApproval(ev) ? { result: { output: "...", isError: true,
                                  metadata: { pending: { id, kind: "approval", prompt } } } }
                    : undefined
```

**Conformance:** every port MUST resolve a hook-raised suspension through `waitFor`
exactly as it resolves a tool-raised one, and MUST halt with `Status "pending"` carrying
the hook's own `Request` when no `waitFor` is configured.

### `Request` — byte-identical wire data

```
Request {
  id:         string           // unique per suspension; the correlation key
  kind:       string           // "authorization" | "approval" | "input" | ...  (open vocabulary)
  prompt:     string           // what is being asked, in human words
  url:        string?          // present when the action happens at a link
  data:       object?          // kind-specific extra (e.g. choices, or data.schema — see below)
  expiresAt:  string?          // RFC3339; the request is stale after this
}
```

`data.schema` (optional, **R2**) MAY carry a restricted JSON-Schema (flat primitive properties only —
string/number/boolean/enum, the MCP `requestedSchema` shape) describing the expected `answer.data`, so
a generic host/renderer can render and validate input without bespoke glue. Its absence is fully
backward-compatible; carrying the schema under `data` keeps the `Request` shape unchanged.

### `Answer` — byte-identical wire data

```
Answer {
  id:      string              // echoes Request.id
  ok:      boolean             // satisfied, vs declined / aborted / expired
  data:    object?             // kind-specific payload (e.g. the value entered)
  reason:  string?             // when ok==false: "declined" | "cancelled" | "expired"  (R1, advisory)
}
```

`reason` (optional, **R1**) is populated only when `ok == false`, distinguishing an explicit refusal
from a dismissal/timeout. **The loop rule branches only on `ok`** — `reason` is advisory. The MCP
elicitation bridge (§2) uses it to map `ok==false` onto MCP's `decline` (when `reason=="declined"`)
vs `cancel` (otherwise).

`Request`/`Answer` keys are **fixed across all ports** (they serialize over the wire
and cross agent boundaries) — pinned exactly as above, *not* idiomatic-cased like
`RunResult`.

**The `authorization` kind = OAuth2 / OIDC.** By convention `kind:"authorization"` follows
OAuth2 / OpenID-Connect authorization-code semantics: `url` is the authorize endpoint; the
host's `waitFor` performs the redirect → consent → callback (and any token exchange) **out-of-band**;
`answer.ok` marks success and `answer.data` MAY carry the resulting token/claims. **The kernel stays
OIDC-agnostic** — no OIDC library, no token logic in core; OIDC lives entirely inside the host's
`waitFor` at the edge. This is the canonical instance the mechanism exists for (login), but it is
*just data* — the same `Pending`/`waitFor` serves `approval`, `input`, and any other `kind`.

**The `question` kind = ask the human.** The built-in `question` tool (§4A) is the canonical
`kind:"question"` producer: it suspends with `data.questions` (the structured questions) and a
rendered `prompt`, and on resolution returns `answer.data` verbatim — the resolution *is* the
answer, exactly as with `kind:"input"`. A host `waitFor` MAY populate `answer.data` however it
likes; a **recommended, non-normative** shape is `{ answers: [ ... ] }` (one entry per question, in
order), but the tool forwards whatever it receives without interpreting it. **Trust boundary
(normative):** `kind:"question"` and `kind:"input"` MUST NOT be used to collect credentials —
passwords, API keys, tokens, or payment secrets. Those go through `kind:"authorization"` with a
`url`, so the secret is entered out-of-band and never transits the tool's `data`/`answer` channel
or the model's context. (This mirrors MCP elicitation's form-vs-URL security split.)

**When suspension crosses A2A (`serve()`, §7B).** A run that halts with `status:"pending"` and is
being fulfilled as an inbound A2A task MUST surface the protocol's `input-required` state (carrying
`pending.prompt` in the task's status message) — never a `completed` task. Reporting `completed`
would pass the unanswered prompt off as the result and strand the suspension.

### `waitFor` — the one host slot

A client option (`waitFor` in JS/Python, `WaitFor` in Go/Java/C#):

```
waitFor(request: Request) -> Answer      // idiomatic async per port
```

- Signature is **data → data**. Its interior is unconstrained (open browser + poll;
  send link to a channel + poll; write a file + watch; forward over A2A).
- Async flavor is idiomatic per port (JS `Promise`, Go blocking + `ctx`, Python
  coroutine, Java `CompletableFuture`, C# `Task`) — same rule as streaming (§8).
- Named `waitFor`, **never `await`** — `await` is a reserved word in JS/Python/C#.

### Loop rule (the one behavioral pin)

When a tool call returns a suspension (`metadata.pending` = `request`):

1. **`waitFor` configured** → call `answer = waitFor(request)`.
   - `answer.ok == true` → **re-execute the same tool with the same args once**, passing
     the `answer` in `Context.answer`; feed that result back to the model. A tool uses
     `ctx.answer.data` when the resolution *is* the payload (`kind:"input"`) and ignores
     it when the world changed out-of-band (`kind:"authorization"` — the session is now
     valid). If the retry still suspends, feed back an error `ToolResult`
     (`"unresolved: <prompt>"`) — never loop forever on the same request.
   - `answer.ok == false` → feed back an error `ToolResult`
     (`"declined/expired: <prompt>"`). The loop continues; the model decides what to do.
2. **`waitFor` not configured** → the run does **not** hang. It halts and returns a
   `RunResult` with `status:"pending"` and the `request`, so a durable host can deliver
   it out-of-band and resume by calling `run` again later (possibly in another process).

`RunResult` therefore gains:

```
RunResult {
  ...                          // as §8
  status:   "done" | "pending" | "incomplete"
  limit?:   string             // set ONLY when status="incomplete": which limit stopped it.
                               // CLOSED vocabulary, spelled as §7D's Budget spells it:
                               // maxTurns · maxTokens · maxToolCalls · maxWallMs · maxChildren ·
                               // maxConcurrent · maxDepth · completion · timeout
                               // "pending" ⇒ a tool suspended and no waitFor was set
                               // "incomplete" ⇒ a §7D limit stopped the run (loud, named in `limit`)
  pending:  Request?           // present iff status == "pending"
}
```

**Two closed vocabularies are both spelled `status` — they are DISTINCT and must not be
conflated.** This collision is what misled a consumer into branching on `"timeout"` on a client
result (issue #92):

| field | defined in | closed set |
|---|---|---|
| client `RunResult.status` | §8 / §10 (here) | `"done"` · `"pending"` · `"incomplete"` — **three values; `"timeout"` is NOT one of them** |
| agent `TaskResult.status` | §7D | `"done"` · `"pending"` · `"incomplete"` · `"interrupted"` · `"closed"` · `"timeout"` · `"error"` — seven values |

`"timeout"` belongs exclusively to the agent runtime, where it is the outcome of
`wait(handle, timeout)` — a *wait* expiring, not a run. A client run that hits its own deadline is
reported as `status:"incomplete"` with `limit:"timeout"`, reusing the mechanism `"maxTurns"`
already uses, and MUST preserve the turns and usage accumulated before the deadline rather than
handing back a zero value. Every port ships **named constants for both sets**, so a host branches
on a symbol rather than on a string it read in the wrong section. **What conforms is the VALUES,
never the type name that holds them** — a port whose ecosystem already owns the obvious name
spells it locally (csharp calls the seven-value agent set `AgentStatus`, because
`System.Threading.Tasks.TaskStatus` is in scope in every file there). That is a legitimate
port-local spelling, not drift; no other port renames on account of it. The public field names do not
change — renaming either one would break every host to fix a documentation failure.

**A suspension is never a tool error.** A `Pending` result is a distinct state, not a failure: the
`tool` observability event for a suspended call carries `isError:false` and a `pending:true` marker
(so error-rate metrics and circuit-breakers do not count it), and the `afterTool` hook's failure
path does not run on the suspension — only on the resolved result. This holds whether the suspension
comes from the tool's own execution or from a `beforeTool` hook short-circuit (a guard-raised
pending).

**Concurrent suspensions surface deterministically.** When more than one tool call in a turn
suspends and no `waitFor` is set, the run halts on the **first** suspension in tool-call order (not a
scheduling-dependent one) and does not record the other suspensions' placeholder results in the
transcript — those calls re-suspend on resume. With a `waitFor`, each concurrent suspension resolves
independently inline and none is lost.

### Streaming event

`stream()` (§8) emits one more event when a tool suspends, before `waitFor` runs — so a
channel handler can push the link in real time:

- `{ type: "pending", request }` — a tool is waiting on an out-of-band resolution

### Why in-process *and* durable both fall out of one contract

- **In-process** host: provide `waitFor` (block, poll, retry). Simplest; state lives on
  the live process. Rule 1.
- **Durable** host: omit `waitFor`; take the `status:"pending"` `RunResult`, persist the
  `request`, deliver it however (file, HTTP, channel, another agent), and later come back
  through the **answer-carrying entry point** with the `Answer` in hand. Rule 2. Because
  `request`/`answer` are plain serializable data, this survives restarts and lets a
  *different* process/agent resolve it. No extra core machinery. **Two cautions:** calling
  `run`/`ask` again on the stored conversation is NOT a resume (the halt placeholder is already
  in the transcript, so the tool never re-runs), and the answer-carrying entry point is a
  **`golang`-only preview** today — see the durable-resume subsection below.

### Agent escalation addendum (§7D)

- **`Request.data.path`** — when a suspension propagates across an agent boundary, the
  suspended handle's deterministic id path rides `data.path` (array of segments; each
  relaying level stamps its own parent-prefixed path, so the value identifies the
  suspended SUBTREE — Answer routing is defined as deepest-suspended within it) — the
  ONE portable location (closed Request shapes in Go/Java/C#/Elixir forbid grafted
  fields). Each relaying level stamps its own path; parent-prefixed ids make the deepest
  path identify the suspended leaf's subtree, which is how the runtime routes the Answer.
- **Halted-tool transcript rule (verified in all six shipped clients, 2026-07-18)**: on a
  durable halt every BARE-CLIENT run APPENDS the first halted tool's placeholder result (`role:
  "tool"`, content = the pending output) to the transcript, then returns `pending`; later
  concurrent suspensions' placeholders never enter (they re-suspend on resume, §10
  first-in-order). Resume therefore re-invokes the halted tool via retry-with-answer —
  which is why §7D's task REATTACHMENT (not transcript inspection) is the idempotency
  mechanism for delegated work.
- The elicitation bridge (§2) and agent escalation produce byte-identical Request wire
  shapes (modulo `data.path` presence) and resolve through the same single `waitFor` slot
  — there is no second suspension mechanism.

### Relay (declaration-only) tools — §10 addendum

> **STATUS: `golang` only — a preview, NOT part of the §0 conformance contract.** Relay ships in
> `golang/` as of 0.12.0; `js`, `python`, `java`, `csharp`, `elixir` and `clojure` do **not** implement it yet
> (tracked in `openspec/changes/add-tool-relay-mode/tasks.md`). Do not treat this subsection or the
> durable-resume subsection below as a porting obligation until they are promoted into §0. A caller
> that needs cross-port behaviour today should use §11 translation instead — see ADR-0011, which
> explains why translation is the right mechanism for the pass-through posture and relay for
> proxy-managed memory.

A **relay tool** carries a schema but no host-side behavior. The model emits a call, the
call is surfaced to the host, the **host executes it**, and the host's output is fed back
as that call's `tool_result`. Nothing runs in toolnexus. This is what lets a port act as a
pure translator — a proxy — while still supporting standard OpenAI function calling, where
the *client* owns execution.

Relay is a **use of the suspension primitive**, exactly as auth is (`§10` opening). There
is no relay loop mode and no second suspension mechanism.

- **Constructor.** `relayTool(name, description, schema)` (idiomatic naming per port)
  returns a normal `Tool` with `source: "relay"`. It is declared to every provider by the
  §5 adapters like any other tool — no adapter change.
- **Suspension shape.** A relayed call suspends with `kind: "tool_call"` and carries the
  calls under `data.calls` — an array whose entries are pinned as:

  ```
  { id: string,          // the provider's tool-call id — the tool_result correlation key
    name: string,        // the tool the model called
    input: object,       // parsed arguments
    arguments: string }  // the RAW arguments JSON, so an OpenAI-shaped caller can echo it
  ```

  The **loop** stamps `id` (the tool cannot know its own call id).
- **All N calls ride one request.** When several relay tools are called in one assistant
  turn, the single surfaced suspension carries **all** of that turn's relay calls in
  `data.calls`, in tool-call order. The first-in-order halt rule above is **unchanged** —
  only the surfaced request's payload grows. This matches OpenAI's `tool_calls` array
  one-to-one, so a caller never sees a truncated call list.
- **Resolution.** `Answer.data.results` is an array of `{ id, output, isError }`, one per
  relayed call. A single-call relay may instead use the shorthand `Answer.data.output` /
  `Answer.data.isError`. `ok:false` means the host declined and feeds back an error
  `tool_result` — the loop continues either way, and a relayed tool's *failure* is an error
  result, never an aborted run.
- **Not a tool error.** A relay suspension inherits the rule above verbatim:
  `isError:false` + `pending:true` on the `tool` event, no `afterTool` failure path.
  Relaying is normal operation for a translator and must not move error-rate metrics.
- **Collision guard.** Toolkit construction **fails** when a relay tool's name collides
  with a built-in tool's name — **unconditionally, even when builtins are disabled**. The
  guard exists so a *future* builtin cannot capture a declaration-only tool on a proxy, and
  a proxy always runs with builtins off. Ordinary (non-relay) host overrides of builtin
  names are unaffected.
- **Byte-identical when absent.** No relay tool declared ⇒ not one observable difference in
  any port.

### Durable resume — the answer-carrying entry point

> **STATUS: `golang` only — a preview**, same caveat as the relay subsection above.
> `js`, `python`, `java`, `csharp`, `elixir` and `clojure` ship **no answer-carrying entry point**
> at all. Everything in this subsection describes one port.

**What IS at parity, in all eight ports, is the inline `waitFor` path** (Loop rule 1 above): the
whole `Answer` reaches the re-executed tool as `Context.answer`, unfiltered, so the tool reads
whatever keys the host put in `answer.data` and no key is reserved. A host that wants
human-in-the-loop behaviour portable across the eight ports uses `waitFor`. The durable halt
(`status:"pending"`) is also at parity — what is golang-only is the *resume*.

The durable path above (`waitFor` absent → `status:"pending"`) needs a way back in. `golang`
provides:

```
runWithAnswer(toolkit, history, pending: Request, answer: Answer) -> RunResult
askWithAnswer(toolkit, conversationId, pending: Request, answer: Answer) -> RunResult
```

(`askWithAnswer` loads and saves through the conversation store). A port that implements this
preview later MUST use these names, idiomatically cased, and MUST satisfy the rules below.

**Replaying a stored conversation is NOT a resume.** Calling `ask` again on the same
conversation id after a durable halt replays a transcript that already contains the halted call's
placeholder result; the tool is never re-invoked, `waitFor` is never called, and the run returns
`status:"done"` with the model answering off the placeholder. The answer-carrying entry point is
the only durable way back in.

#### `Answer.data` on a durable resume — the keys are part of the contract

On this path the host's `answer.data` is read for a **result per outstanding tool call**, and only
two keys are recognised, in this precedence:

```
answer.data.results  : [ { id: string, output: string, isError: boolean } ]   // one entry per call
answer.data.output   : string          // single-call shorthand
answer.data.isError  : boolean         // optional, pairs with `output`
```

- The keys are **string-keyed and fixed across ports**, exactly like the rest of `Request`/`Answer`
  — not atom-keyed, not keyword-keyed, not idiomatic-cased. A host that round-trips an `Answer`
  through JSON (the entire point of the durable path) must get the same behaviour in every port.
- `output` MUST be a string. A non-string `output` is an **error**, never silently coerced to `""`.
- **`ok == true` with no recognised key is an ERROR TO THE HOST.** The engine does not fabricate a
  result and does not hand the model an invented tool error while reporting `status:"done"` to the
  caller. This is the same class of caller mistake as a mismatched `pending.id`, which already
  errors; the asymmetry was the bug (issue #89).
- The one surviving use of a fabricated `"no result supplied on resume for <name>"` filler is a
  **genuine partial relay answer** — at least one recognised key present, some calls of a
  multi-call relay turn deliberately left unanswered, and the transcript must stay balanced. It is
  never the response to a wholly unrecognised map.
- Hosts are pointed at the typed constructors — `answerOutput(id, output)`,
  `answerDeclined(id, reason)` and `relayAnswer(id, results)`, idiomatic per port and shipped in
  **all seven** — rather than hand-building the map. `answerDeclined` is the natural pair of
  `answerOutput`: a human who says no produces `ok:false` + `reason`, which is a resolution, not an
  error.
- **Recipient note.** On this path the recognised payload is spliced into the transcript as the
  call's result — the tool is **not** re-executed and never sees `ctx.answer`. That is relay
  semantics, and applying it to non-relay kinds (`input`, `approval`, `authorization`) diverges
  from the inline path, where the tool *is* re-executed. Making the durable resume re-execute a
  non-relay tool with `ctx.answer` is **deferred to its own change**
  (`openspec/changes/fix-consumer-issues-86-93`, D4) and is the higher-value of the two.

- The `Answer` **must echo** `pending.id`; a mismatch is an **error**, not a silent
  continue, so a stale or misrouted answer cannot corrupt a conversation.
- The resume fills **every** `tool_result` slot left outstanding on the halted assistant
  turn — not only the halted call's. The halt's placeholder result is **replaced**, not
  left alongside it, and the calls whose placeholders never entered the transcript (the
  first-in-order rule) get their slots filled. The transcript sent to the provider is
  therefore **balanced** — one `tool_result` per `tool_use` — and replayable, which
  providers require.
- A call for which the host supplied no result gets an explicit **error** `tool_result`
  rather than an absent slot, because an unanswered tool call is rejected by the provider.
- **A declined answer carries its reason** (issue #125). `answer.ok == false` (e.g.
  `answerDeclined(id, reason)`) resolves **every** outstanding call of the halted turn with an
  error `tool_result` whose content is exactly `relay declined for <name>: <reason>` — the same
  text as the inline relay path — with `reason` defaulting to `declined` and `<name>` falling back
  to the call id. Any `data` on a declined answer is ignored; it is never the
  `"no result supplied on resume"` filler, and the resume does not fail. Fixture:
  `conformance/resume_decline/cases.json`.
- The resume continues from the transcript and appends **no new user turn**.
- Because `Request` and `Answer` are plain serializable data, resume works across a
  process boundary: persist both, restart, resume with a fresh client.

> The general case of two concurrent **non-relay** suspensions on the durable path still
> leaves an unbalanced turn (N `tool_use`, one `tool_result`). That is a known open defect
> of the durable path, out of scope here; the relay path is fully covered by the rules
> above.

---

## 11. Single-turn translation — `translate`

`translate` is toolnexus used as a **pure wire-format translator**: OpenAI shapes in, exactly
**one** provider call, OpenAI shapes out. No agent loop, no tool execution, no conversation
state. It is the **inbound half of the §5 adapters** — those send declarations *out*, this
reads the provider's tool calls back *in*.

Use it when the CALLER owns the conversation and executes tools itself (the standard OpenAI
function-calling posture, where every request carries the full history including prior tool
results). When toolnexus owns the conversation, use the agent loop with relay tools +
`runWithAnswer` instead (§10). Two postures, two mechanisms.

```
translate(request) -> result

request {
  messages:    []              // OpenAI `messages`, VERBATIM (incl. assistant tool_calls
                               // and tool-role results with tool_call_id)
  tools?:      []              // OpenAI `tools`, VERBATIM
  toolkit?:    Toolkit         // an ordinary toolkit — DECLARED, never executed
  toolChoice?: any             // OpenAI `tool_choice`, VERBATIM
  system?:     string          // overrides the system prompt
  maxTokens?:  int             // 0/absent ⇒ per-provider default
}

result {
  text:         string
  toolCalls:    [{ id, name, arguments }]   // arguments is a JSON **string**
  finishReason: "stop" | "tool_calls" | "length" | "content_filter"
  usage:        Usage
  model:        string         // the model transmitted (a beforeLLM override when one applied)
  raw:          object?        // the provider's decoded response
}
```

**Nothing executes, ever.** There is no execution path in this entry point. A `toolkit`
passed here is declared via the §5 adapters and never run — a property of the design, not of
configuration, so there is no `builtins:false` discipline to remember. `tools` and `toolkit`
compose; toolkit declarations come first.

### Inbound translation (the part a text-flattening translator gets wrong)

To a provider that uses native content blocks:

- an assistant turn's `tool_calls` become **tool-use blocks**, with `arguments` **parsed back
  from its JSON string into an object**;
- a `tool`-role result becomes a **tool-result block** keyed by its `tool_call_id`;
- **consecutive tool results merge into ONE user turn** — providers expect a single
  result-bearing turn answering the preceding assistant turn, not one turn per result;
- `system` (and `developer`) messages are **hoisted** into the provider's separate system
  field; an explicit `request.system` overrides them;
- a `content` given as an array of parts has its **text parts concatenated and its non-text
  parts translated** into the provider's block shape (§8A). Non-text parts are never flattened
  away or dropped. (Six ports previously passed a text-empty array through raw and undocumented;
  this one rule replaces that in all seven, so they agree by specification, not coincidence.)

A port MUST also accept `arguments` supplied as an **object** rather than a string, because
some clients send it that way.

### Outbound translation

- Tool calls are returned in **provider order**, and **none is dropped or truncated**.
- `arguments` is a JSON **string** — the OpenAI wire form — so a caller can hand it to a
  conforming client byte-for-byte.
- `finishReason` mapping: **a turn emitting any tool call is always `"tool_calls"`**,
  whatever the provider said. Otherwise `max_tokens`/`length` ⇒ `"length"`,
  `refusal`/`content_filter` ⇒ `"content_filter"`, everything else ⇒ `"stop"`.

### Shared infrastructure

Retries/backoff (§7), request-param merging (§8) and the `llm` observability event (§9) are
the same as the loop's, so a translating caller loses neither resilience nor metrics.
`beforeLLM` and `afterLLM` each fire **exactly once**. **Tool hooks do NOT fire** — no tool
runs.

> Streaming translation is a deliberate follow-up, not part of this contract. Client styles
> are `openai` | `anthropic`; a Gemini-style *upstream* is out of scope (`ToGemini` covers
> declarations only).

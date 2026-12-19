## Context

FreeHand's rule: "give the model a shell, its own memory, and a meter, and let it decide everything else." Its repo forbids adding anything that decides something for the model (no plan mode, todo tool, sub-agent tool, automatic compaction or approval prompt). toolnexus adds one thing FreeHand's CLI does not need: it is a library embedded in hosts (askx, karya, wfnexus, others) that already own a client, a toolkit, hooks, a system prompt, budgets and a conversation store. So: FreeHand's model-facing contract, toolnexus's host-facing seam (`Harness`: `Tools`, `Prompt`, `Hooks`, `ClientOverrides`, `Close`).

Already built and kept from the Go spike (commits 657eb79, 8ea632e, 48edcb1): the `tn-tool` FIFO bridge with gated calls, cancellation, `Close`, POSIX-only PATH prefix, the e2e suite. What changes is the model-facing surface and the context mechanism.

## Decisions

### Model-facing surface
1. Tools: exactly `bash` (plus host `relay` tools, which a shell cannot run). `history` only with `KeepHistoryTool`.
2. `bash`: params `command` (string, required), `timeout_s` (integer; `timeout_seconds` accepted). Runs `bash -lc` (configurable `Shell`), default timeout `DefaultTimeoutS` (120). Result text = combined output cut by the rule below, then one newline (only when that output is non-empty, whether or not it already ends with one, so everything before the last newline is the output byte for byte), then a tail line `[exit RC, S.Ss]` (S one decimal) or `[killed after Ts timeout]`. Example: `hi\n` gives `hi\n\n[exit 0, 0.0s]`; empty output gives `[exit 0, 0.0s]`.
3. Output cap: when the output is longer than `ToolOutputMaxChars` (characters, i.e. code points; unset = the default 40000; a negative value = no cap), keep the first `limit/2` and last `limit - limit/2` characters and put `\n…[N chars truncated; full output: PATH]…\n` between them (N = removed characters). The full output is always written to `<stateDir>/outputs/t<TTT>_c<K>.txt` (TTT = zero-padded turn, K = the call's index in that turn, from 1) before the cut.
4. Detached jobs need no feature: the tool description says to `nohup CMD > LOG 2>&1 &` and read the log later.

### Context file
5. `<stateDir>/transcript.json` is `{"items":[...]}` written atomically (temp file + rename) after every turn; the harness remembers its SHA-256 and the item count. Item shapes (the harness converts to and from the client's wire messages for openai, anthropic and gemini styles; the file never depends on the style):
   - `{"id":"i3","role":"user","parts":[Part...]}`
   - `{"id":"i4","role":"assistant","parts":[Part...],"calls":[{"id":"call_1","name":"bash","args":{...}}]}`
   - `{"id":"i5","role":"tool","call":"call_1","parts":[Part...]}`
   - `{"id":"i6","role":"note","text":"[harness] ..."}` (rendered as a user text message after the turn's tool results)
   - `Part` = `{"type":"text","text":"..."}` or an attachment part (below).
6. **Adopting an edit.** Before every model call the harness compares the file's SHA-256 with the remembered one. If it differs, the file is parsed and validated; items appended since the last save (this turn's assistant and tool items, when the edit ran mid-turn through bash) are kept after the edited items. Validation: JSON object with an `items` array of objects; the first item has role `user`; every call id has exactly one `tool` item after the `assistant` item that made it and every `tool` item follows the assistant item that made its call. Outcomes, each appends a note and calls `OnTranscriptEdit`:
   - adopted: `[harness] loaded your edited transcript.json (B -> A items; the T items of the current turn were appended after them).` (the `; the T items ...` part only when T > 0)
   - refused (unparseable or invalid): `[harness] transcript.json was edited but could not be loaded (<reason>); the previous transcript is used.` The refused bytes' SHA is remembered so the same bad file is not reported twice.
   - rolled back: if the provider rejects the request that carries an adopted edit (HTTP 400, or 422 naming messages/input), the harness restores the last transcript the provider accepted, notes `[harness] the provider rejected your edited transcript.json; restored the last accepted version.` and retries the call once.
7. The host's conversation store keeps the full, unedited messages (an audit trail). While `StateDir` exists the file decides what is sent; if it is lost, the next run starts from the store.
8. Edited-away content is gone for the model only. Nothing deletes `outputs/` or `blobs/`.

### Meter
9. After every model call that reported usage, a note item is appended: `[harness] turn N | context C / W tokens | total in I (cached K) out O | $X.XX | M.M min elapsed`. C = last request's input context tokens (prompt + cache read + cache write); ` / W` omitted when the window is unknown; `total in/out` are the run's sums, K the cached part of `in`; ` | $X.XX` omitted when the host's `Cost` is nil or returns not-ok (never `$0.00` for unknown); thousands separated by `,`; M one decimal, wall clock since the run began. On by default, `NoMeter` turns it off, `OnMeter` observes it. (This supersedes the 0.32 "cache hit n/a" line; cache share is now readable from `cached`.)

### First-message context block
10. When a transcript is new, a leading `user` item `c0` is inserted before the user's first message, only if it has content. Lines, in order, each omitted when empty:
    - `Environment: cwd PATH | OS GOOS | shell NAME | date YYYY-MM-DD | git root PATH` (git root only inside a repository)
    - `Skills (read a skill's SKILL.md when a task matches):` then `- NAME: DESCRIPTION (PATH)` per described skill, sorted by code point; a skill without a filesystem path (data skill) lists `(tn-tool call skill '{"name":"NAME"}')` in place of PATH
    - `N more tools are reachable from bash (SERVERS): tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.` (SERVERS = comma-separated MCP server names; the parenthesis is omitted with none)
    - `Attachments (files on disk, open them from bash):` then `- PATH  MIME  NAME  BYTES bytes`
    The model can delete this item. The core skills catalog (§0.10) is never sent under freehand.
11. System prompt (pinned, no placeholders except the transcript path; joined to the host prompt per `PromptMode`, append default; `Options.Prompt` replaces it; it never changes with the toolkit):
    ```
    You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.

    Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.

    Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {"type":"image","url":"file:///path/to/image.png"} as a part of an item in that file; you will see it on the next turn.

    After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.
    ```
    Our own wording of FreeHand's idea (FreeHand's prompt is MIT-licensed; we do not copy it). With `KeepHistoryTool` one sentence is added, as its own paragraph, after the third paragraph: `Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.`

### Images and other attachments
12. Attachment part forms in the transcript file (input forms the model or host may write, and the stored form):
    - stored: `{"type":"image"|"file"|"audio","mimeType":"...","name":"...","blob":"<sha256hex>.<ext>","bytes":N}` where the bytes live in `<stateDir>/blobs/`.
    - input (model edits only): `{"type":"image","url":"file:///abs/path.png"}` or `{"type":"image","url":"relative/path.png"}` (relative to the bash working directory).
13. Loading an input form: the path is resolved with symlinks followed; it must be a regular file under the working directory, the state dir, or the OS temp directories; the content must be png, jpeg, gif or webp by magic bytes (the extension is not trusted); size at most `ImageMaxBytes` (default 20 MiB). On success the bytes are copied to `blobs/<sha256>.<ext>` and the part is rewritten to the stored form in the file. On any failure the part becomes `{"type":"text","text":"[image not attached: REASON]"}` (REASON one of `not found`, `not a regular file`, `outside allowed folders`, `not an image`, `too large`). Only `image` is accepted as an input form; a path in a tool argument never attaches anything.
14. **Host-supplied attachments** (`RunParts` / ask with `ContentPart` lists, §1B): every part of kind image, file or audio is written to `blobs/` and stored as a stored-form part; the §1B rule that a `ContentPart` never holds a path is unchanged: paths exist only in this file and in the context block. At render time each stored part is turned back into a §1B part with `data` (bytes read now) for the model request IF the style supports that kind; otherwise it is replaced for that request by the text `[KIND attached: blobs/NAME MIME BYTES bytes; open it from bash]` (no typed error, unlike a plain client: the shell can open the file). The context block lists every attachment so the model can use the shell on any of them (`pdftotext`, `ffmpeg`, `file`).
15. **Tool-result parts through `tn-tool`**: a bridged tool's non-text parts are written to `blobs/`; stdout gets the text output, then one line per part: `[KIND saved: PATH MIME BYTES bytes; add it to transcript.json to view it]`. (Replaces the first draft's "parts are dropped".)
16. The model controls the cost: removing an attachment part from the transcript removes it from every later request.

### Bridge (kept, with the changes from the spike review; see git history)
17. `tn-tool list [PREFIX]` (new optional prefix: names starting with PREFIX), `help NAME`, `call NAME '<json>'`. Everything else as spiked: FIFOs, gating through the host's hooks with `<parent>.<n>` ids, cancellation, `Close`, POSIX-shell PATH prefix, `HooksNotice`.

### Compaction and the rest of FreeHand's "nothing decided for you"
18. No threshold compaction, no stop-recovery, no plan/todo/sub-agent/approval features. Last-resort only: if the host configured reactive overflow compaction (the provider says the request is too long) it stays; `KeepHostCompaction` keeps the host's threshold compaction too.
19. `ExcludeEnv` (list of glob patterns, default none; example `*KEY*`, `*SECRET*`, `*TOKEN*`) removes matching variables from bash's environment (FreeHand's `shell_environment_policy`). The host's `BeforeTool` on `bash` is FreeHand's `pre_bash` hook.

### Host adoption (askx, karya, wfnexus, any embedder)
20. Layering: `Attach(hostClient, opts)` (HTTP or in-process client; openai, anthropic, gemini styles; streaming still emits text and tool events). The host's tools, hooks, system prompt, permission hints, `MaxTurns`/cost budgets and `ConversationStore` are kept; the harness appends its prompt, chains hooks after the host's and never overrides a budget.
21. `StateDir`: default a private per-run directory under the OS temp dir (removed on `Close`); when the host supplies one it is used as given (one subdirectory per conversation id when `ConversationID` is known), kept on `Close`, and a resumed conversation continues from its `transcript.json`, `blobs/` and `outputs/`. Concurrent runs never share a directory.
22. Observability for hosts: `OnTranscriptEdit(TranscriptEdit{Turn, When, ItemsBefore, ItemsAfter, BytesBefore, BytesAfter, Result})` (this replaces 0.32's `OnPrune` for audit); `OnMeter(MeterUsage)`; the bash and bridged calls pass the host's hooks and emit the host's tool metrics for `bash`.
23. Hosts that run commands elsewhere (container, remote) set `Shell` (e.g. `["docker","exec","-i","c","bash","-lc"]`); the transcript path in the prompt is then a path the shell can see: `TranscriptPathInShell` overrides it.
24. Freehand is never the default and is documented as FreeHand documents it: frontier models, trusted mode, no sandbox, use a container for untrusted code. Weaker models keep the default client or `KeepTools`.

## Risks / Trade-offs

- A model editing JSON can corrupt it; validation + rollback make that a note, not a crash. Weaker models should not use this style.
- The edit rule is last-writer-wins within a turn; concurrent edits by two bash calls in one turn are the model's problem.
- Per-style conversion of items to wire messages must be lossless for text, calls, results and attachment parts; a conformance fixture pins it.
- FIFO bridge: Linux and macOS only, Windows unrun. Java cannot kill a process group (known gap).

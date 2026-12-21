# freehand conformance fixtures

Golden files for the **freehand** harness (SPEC §8D "freehand", §8D.1; OpenSpec change
`freehand-minimal-default`, task 3.8). They are generated **from the Go implementation**
(`golang/harness/freehand`) and pin every byte-level behaviour a port has to reproduce. Every port's
test loads these files by relative path from the repo root (`conformance/freehand/<file>.json`) and
checks that its own implementation produces each case's `expected` from its `input`.

Regenerate (Go only, never edit by hand; it rewrites all six files, byte-identically on any machine):

```
cd golang && go test -run Conformance ./harness/freehand/ -update      # or FREEHAND_CONFORMANCE_UPDATE=1
cd golang && go test -race -count=1 -run Conformance ./harness/freehand/   # check mode
```

## File format

Every file is `{"file", "description", "cases": [...]}`. A case is

```
{ "name": "...", "op": "...", "note": "...", "input": {...}, "expected": ... }
```

- `op` selects the function under test where a file holds more than one (omitted when the file has one).
- `input` and `expected` are plain JSON (objects, arrays, strings, integers, booleans, null). No Go types.
- Compare `expected` by **deep JSON equality** after decoding: strings byte for byte (compare code points,
  never normalise Unicode), object key order irrelevant, arrays ordered. Where a field is a JSON string
  holding JSON (tool arguments), it is compared as a string.
- The run-specific directories are tokens in the fixtures: **{CWD}** (the run's working directory) and
  **{STATE}** (the state directory). A port creates its own temp directories, substitutes the tokens in
  the **input** before running and substitutes its own paths back to the tokens in what it produced
  (or substitutes the tokens in `expected`; the two are equivalent). Tokens appear only in transcript.json
  and tn_tool.json.
- **<DETAIL>** stands for the text of the JSON parser's own error (Go's `encoding/json` wording, which no
  other runtime reproduces). It appears after `not valid JSON: `, `an item is not a valid object: ` and
  `tn-tool: invalid JSON arguments: ` (not after `not a JSON object`, which is fixed). A port replaces
  the text of its own parser error, after those prefixes and up to the next `)` or newline, with
  `<DETAIL>` before comparing (or treats `<DETAIL>` as "any text"). Everything around it is pinned.
- **<S>** in bash_result.json op `run` stands for the elapsed seconds (`12.3` style) of a real command.

## What each file pins

### prompts.json (54 cases)

| op | input | expected |
|---|---|---|
| `const` | `name` | the pinned string: `SystemPrompt` (with the literal `{transcript_path}`), `SystemPromptWithHistory`, `HistorySentence`, `KeepToolsPrompt` (the 0.32 text for HideOtherBuiltins), `KeepToolsAdapterPrompt`, `BashDescription`, `BashLegacyDescription`, `SkillsHeader`, `AttachmentsHeader`, `TranscriptPlaceholder`, `HooksNotice` |
| `tools_line` | `n`, `servers` (list) | the tools line of the context block; the parenthesis is omitted with no servers, names joined by `, ` |
| `core_text` | `keepTools`, `hideOtherBuiltins`, `keepHistoryTool`, `prompt` | the core prompt text: `prompt` if non-empty; else (not KeepTools) SystemPrompt, or SystemPromptWithHistory with keepHistoryTool; KeepTools: KeepToolsPrompt with hideOtherBuiltins, else KeepToolsAdapterPrompt. `hideOtherBuiltins` alone changes nothing on the default surface |
| `compose` | `options` (the four above + `promptMode` `""\|append\|prepend\|replace`), `base` (host system prompt), `transcriptPath` | the final system prompt: with an empty `base`, or mode replace, only the core text; append (default) `base+"\n\n"+core`; prepend `core+"\n\n"+base`. Then, when not KeepTools and `transcriptPath` is non-empty, **every** `{transcript_path}` (host text too) is replaced by it |
| `swap_core` | `system`, `core`, `repl`, `mode` | the KeepTools fallback swap (see the case names for each rule) |
| `tool_definition` | `name` `bash\|history\|bash_keeptools` | `{name, description, inputSchema, openai, anthropic}`; `openai` is `{type:"function",function:{name,description,parameters}}`, `anthropic` is `{name,description,input_schema}`: the exact definitions sent on the wire |
| `history_tool` | `args` | the history tool's call result `{output, isError, metadata}` (the queueing itself is not pinned) |
| `history_stub` | `id` | the stub text `[pruned by model: call ID]` |

### context_block.json (13 cases)

Input `{cwd, os, shell, date, gitRoot, stateDir, skills, bridgedTools, servers, attachments}`; expected is the
block text (a string, lines joined by `\n`, no trailing newline).

- `cwd` is absolute; `os` is the OS name as printed (the port passes it in; never read the machine's);
  `shell` is the configured program (the printed name is its base name); `date` is `YYYY-MM-DD`.
- `gitRoot` "" omits ` | git root PATH`.
- `skills`: `[{name, description, location, origin}]`, given **unsorted**. The block lists them sorted by
  name in code-point order, skips those with an empty description, and prints `(tn-tool call skill
  '{"name":"NAME"}')` instead of the path when `origin` is `logical` or `location` is empty.
- `servers` is given in code-point order (Go sorts the MCP server names it reads from the toolkit; §8D does
  not say so, see "Not pinned").
- `attachments`: `[{blob, mimeType, name, bytes}]` printed as `- STATE/blobs/BLOB  MIME  NAME  N bytes`
  (two spaces between the fields, path = `stateDir` + `/blobs/` + blob; an empty name leaves the gap).
- Lines omitted when empty: skills header and lines (no skills), tools line (`bridgedTools` 0), attachments.
  The Environment line is never omitted.

### bash_result.json (48 cases)

- `result`: input `{output | outputRepeat{text,count,suffix}, exitCode, elapsedMs, timedOut, timeoutSeconds,
  toolOutputMaxChars, outputFile}` → the tool result text: the output cut by the cap, then **one `\n` when that
  body is non-empty** (so everything before the last `\n` is the output byte for byte), then the tail line
  `[exit RC, S.Ss]` or, when `timedOut`, `[killed after Ts timeout]` (T = `timeoutSeconds`).
  - Cap: `toolOutputMaxChars` 0 = the default 40000, negative = no cap. Counted in **code points** (not bytes,
    not UTF-16 units). Over the cap, keep the first `limit/2` (integer division) and the last
    `limit - limit/2` code points with `"\n…[N chars truncated; full output: PATH]…\n"` between them
    (N = count - limit, `…` is U+2026, PATH = `outputFile`, or `(not saved)` when empty).
  - S = `elapsedMs/1000` with **one decimal, rounded like C printf `%.1f`**: exact binary value, an exact tie
    goes to even (250 ms → `0.2`, 750 ms → `0.8`, 1250 ms → `1.2`). JavaScript `toFixed` and many
    formatters round ties up; do it by hand or via a decimal type. 50 ms (0.05, slightly above the tie in
    binary) is `0.1`.
  - `exitCode` -1 is an unknown end (the shell could not be waited for). A shell ended by signal N that was not
    the timeout is 128+N (137 for KILL, 143 for TERM); the `run` cases pin it.
- `output_file`: `turns` → the paths under the state directory of the saved full outputs, one per bash call:
  `outputs/t<TTT>_c<K>.txt`, TTT = the turn (model calls so far) zero-padded to 3 digits (more digits when
  larger), K = the call's index in that turn from 1, restarting whenever the turn changes.
- `run`: runs the real tool with the shell `sh -c` and argument names as sent by a model (`timeout_s`, alias
  `timeout_seconds`, which loses to `timeout_s`; `defaultTimeoutS` is the option; default 120; no run state, so
  the cut marker says `(not saved)`). Elapsed seconds in the tail are masked as `<S>`. Optional for a port
  without a shell; four of them take 1 s.

### tn_tool.json (64 cases)

- `script`: the **byte-exact** `tn-tool` sh script a port writes into the bridge directory (mode 0700).
  `usage`: the usage line (without the `\n`).
- `list_desc`: `description` → one list line's description: first line, trimmed, at most 120 code points
  and `…` appended only when cut.
- `dispatch`: the host side of one request, without any pipe. Input:
  - `tools`: `[{name, description, inputSchema (object or absent), source, result}]`; `result` tells the fake tool
    what to do: `{output, isError}`, `echoArgs` (output = the args as compact JSON, keys sorted, no HTML
    escaping), `echoCallId` (output = the call id it was given), `pending` (a §10 suspension), `panic` (the
    tool panics), `parts` (non-text parts `{type, mimeType, name, dataBase64}`).
  - `parent`: the bash call id (also the parent id of the bridged calls); `request`: `{op, name, run?, args?}`
    where `args` is the **raw text** the model typed after the name. The request body is built the way
    the script builds it: `{"op":"OP","parent":"PARENT","run":"RUN","name":"NAME"` then, if `args` is present,
    `,"args":ARGS`, then `}`. `run` defaults to the registered run token `abcdef01`; any other token is unregistered.
    `bodyRaw` replaces the whole body.
  - `hooks`: `beforeTool` is one of `{error}`, `{describe:true}` (answers with a result describing the event:
    `BeforeTool name=N id=ID parent=P args=JSON`), `{result:{output,isError}}` (a gate answer), `{args:{...}}`
    (rewrites the args); `afterTool` is `{error}` or `{output}` (replaces the result). `bridgeClosed`: the bridge
    was closed before the request.
  - Calls are numbered per bridge: the call id is `PARENT.1`, and the call goes through BeforeTool, the tool,
    AfterTool; a suspension skips AfterTool.
  - expected `{status, exitCode, stream, output}`: `status` is the reply status line the host writes
    (`ok`, `err`, `exit N`); the script maps `ok` to exit 0 + stdout, `err` to exit 1 + stdout, `exit N` to
    exit N with the output on **stderr**; `exitCode` and `stream` record that mapping. `{STATE}` in the output is
    the state directory the parts were saved to (blob name = sha256 hex of the bytes + the mime extension).
- `script_run`: runs the script with `sh` and only the early exits that never reach the host (`bridge`
  `none` = no TOOLNEXUS_BRIDGE, `nofifo` = a directory without a `req` pipe, `fifo` = a directory with a `req` named
  pipe nobody reads; `args` are the script's arguments); expected `{exitCode, stdout, stderr}`. These are
  script-level cases: a port that ships the same script gets them for free, one that reimplements the
  script must match them.

### transcript.json (61 cases)

One case is a scripted **session** of the transcript hooks over a fresh state directory. Input:

- `style` (`openai` or `anthropic`: the wire shape of `messages` and of `send`);
- `context`: `{os, shell, date, gitRoot, skills, bridgedTools, servers}`, the same facts as context_block.json
  (the cwd of the block is `{CWD}`);
- `options`: `{cost (a Cost option exists), contextWindow, noMeter, imageMaxBytes}`;
- `files`: `{name: {base64}}` written into the working directory before the run (images for path edits);
- `steps`, run in order; every step may carry `elapsedMs` (the clock, ms since the run began):
  - `{"do":"sync","when":"before-call","turn":N,"messages":[...]}`: the BeforeLLM hook with the loop's whole
    working message list (provider shape; the system message first for openai); adds the new messages
    (those after the ones already seen) to the transcript, then returns `send`, the messages for this call.
  - `{"do":"sync","when":"after-round",...}`: the AfterRound hook (adds messages and the pending meter note, no `send`).
  - `{"do":"usage","usage":{prompt,completion,cacheRead,cacheWrite},"cost":number|absent}`: the AfterLLM hook; `cost` is
    what the Cost option answers for this call (absent = not-ok). Result `line` is the meter note ("" with no usage or NoMeter).
  - `{"do":"edit","file":<object|string>}`: the model overwrites transcript.json (an object is written as JSON, a string verbatim).
  - `{"do":"rejected","status":S,"body":"..."}`: the provider rejected the request; result `retried` and `send`.
  - `{"do":"newrun"}`: the run ends and a new run starts on the same state directory (resume).
- Every step result has `items` (the parsed `items` of transcript.json as it is on disk after the step), `blobs`
  (`[{name,bytes}]` of the blobs directory, absent when empty), `edits` (the OnTranscriptEdit events of the step:
  `turn, when, itemsBefore, itemsAfter, result, reason`; byte counts left out), `send` (the messages for the call),
  `line`, `retried` where they apply.
- Message shapes in `messages`: openai `{role, content}`, assistant `tool_calls[{id,type,function{name,arguments}}]`
  (arguments a JSON string, invalid text becomes `{"_raw": text}`, empty becomes `{}`), tool `{role:"tool",
  tool_call_id, content, parts?}`; anthropic `content` block lists with `text`, `tool_use`, `tool_result`; user
  parts as §1B `{type, mimeType, data|url, name}`. `send` is in the same shape (parts are §1B parts, data base64).
- The file is compared as **parsed JSON**; the layout of the bytes on disk is not pinned (Go writes 2-space
  indent). Item ids `c0` (context block) and `i1`, `i2`... are pinned.
- It pins: the context block item and its position; text/tool/part conversion both ways; stored attachment form and blob names
  (`sha256hex.ext`: png jpg gif webp pdf wav mp3 txt, else bin); the placeholder texts for what a style cannot carry
  (`[audio attached: blobs/NAME MIME N bytes; open it from bash]`, `[file attached: URL]`, `[image not stored: bad base64]`);
  merged notes and merged tool results when rendering; the meter note placement; edit adopted / refused (every
  validation reason) / not reported twice; rollback; image input forms and their refusal reasons; resume and
  host shortening.

### meter.json (29 cases)

- `session_lines`: a transcript session (same input) of `usage` steps only; expected the list of lines, one per
  step, "" when the call reported no usage (it still counts as a turn) or NoMeter is on.
  `[harness] turn N | context C[ / W] tokens | total in I (cached K) out O[ | $X.XX] | M.M min elapsed`:
  - C = prompt + cacheWrite (openai: prompt already includes the cached part) and, for anthropic, + cacheRead;
  - I, K, O = running sums of C, cacheRead, completion; thousands separated by `,`; ` / W` only when the window is
    known; the cost is the running sum of the Cost answers, omitted for ever after one call answers not-ok or when no Cost
    option exists; `$%.2f` (exact ties to even: 0.125 is `$0.12`, 0.375 `$0.38`); M = minutes since the run
    began, `%.1f`, ties to even (15000 ms is `0.2`).
- `keeptools_line`: the 0.32 (KeepTools) meter, input `{event:{prompt,completion,cacheRead,cacheWrite,cacheHitShare},
  cost | costUnknown}` → `[meter] context 1.5k tokens | cache hit 80% | cost $0.0123` (n/a when unknown).

## How a port consumes them

1. Read each JSON with its own parser from `<repo root>/conformance/freehand/`.
2. For every case, build the input exactly as written, run the function under test of the file/op, and compare to `expected` as above.
3. Do not skip a case silently: a port that cannot run a case (no shell, Windows) names it in its test output.
4. Never regenerate from a port. If the Go behaviour is wrong, fix Go, run `-update`, and review the diff of these files in the same change.

## Where the fixtures reach into production code

The drivers (`golang/harness/freehand/export_test.go`) call production code wherever they can: the
bash result composition (`bashResult`), `capOutput`, `ToolsLine`, the context block (`contextBlock` with `skillLines`),
the bridge `dispatch`, the real tn-tool script, the transcript hooks (`BeforeLLM`, `AfterLLM`, `AfterRound`, `onRejected`) over a
run context captured from a real client run, the `Adapter.Prompt`. Three tiny production seams were added, behaviour unchanged: `bashResult` (the
closure's tail composition), `skillLines` (the skill lines of `contextInfo`) and `osName` (so a test can pin the OS name).

## Not pinned, and why

- **The order and presence of MCP server names and of skills in the block** come from the toolkit (the server list is
  sorted by name; skills are listed only when the skill tool is bridged). The fixture passes them in; §8D says neither.
- **tn-tool over the real pipes**: the request line, the 512-byte file spill, the reply FIFO and its status line need
  a running host and shell; only the host-side dispatch and the script's own early exits are pinned.
- **bash tool**: the "[cancelled]" result, the PATH/TOOLNEXUS_* environment, ExcludeEnv, the confinement of the process
  group, a non-POSIX shell. `run` cases use the real shell but only for arguments, combined output, exit code and timeouts.
- **JSON parser error texts** (see <DETAIL>); the quoting of an unknown role in `item b has unknown role "robot"` is
  Go's `%q` (only plain ASCII roles are pinned).
- **Gemini style** (Go has no gemini loop), **Windows**, **streaming**, concurrent runs, state directory naming
  (conversation ids, `safeDirName`), the bytes of `transcript.json`, `freehand.json` and the files under `outputs/`,
  KeepHistoryTool stubbing and its batching, the KeepTools surface and the bridge fallback, one-time stderr notices.
- **Rounding rules** are not stated in §8D ("one decimal"): the fixtures pin printf round-half-even on the binary value.
- **Wall clock**: the fixtures inject it (the `elapsedMs` fields); a port needs a clock it can set.

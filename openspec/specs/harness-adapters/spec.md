# harness-adapters Specification

## Purpose
What the freehand harness adapter shows the model, how it keeps the model's editable context, and the client seam it is built on, identical in all eight ports.
## Requirements
### Requirement: Freehand has exactly one model tool
By default the freehand adapter SHALL offer the model exactly one tool, `bash`, plus any relay tools of the host toolkit. Builtin tools other than `bash`, and every MCP, custom, native, HTTP, A2A, media and skill tool SHALL NOT be offered; they SHALL be reachable from bash through the `tn-tool` command. A `history` tool SHALL be offered only with `KeepHistoryTool`, and the 0.32 surface only with `KeepTools`.

#### Scenario: default tool list
- **WHEN** freehand wraps a toolkit with default builtins, a skill, three MCP tools and a custom tool
- **THEN** every request lists exactly one tool, `bash`, for 0, 3 and 40 host tools alike

#### Scenario: history is opt-in
- **WHEN** `KeepHistoryTool` is set
- **THEN** the tool list is `bash`, `history` and the prompt carries the extra history sentence

### Requirement: Bash result shape and output cap
`bash` SHALL take `command` and `timeout_s` (`timeout_seconds` accepted), return the combined output, then one newline when that output is non-empty, then the tail line `[exit RC, S.Ss]` or `[killed after Ts timeout]` (so the output before the last newline is byte-exact), with `RC` 128+N in every port when the shell itself was ended by signal N other than the timeout's (137 for KILL), cut an output longer than `ToolOutputMaxChars` (default 40000) in the middle with a marker naming the file that holds the full output, and always write the full output to `outputs/t<TTT>_c<K>.txt` under the state directory.

#### Scenario: long output
- **WHEN** a command prints 100,000 characters
- **THEN** the result holds the first 20,000 and last 20,000 characters, the marker `…[60000 chars truncated; full output: PATH]…` between them and the tail line, and PATH holds all 100,000 characters

### Requirement: Context is an editable transcript file
The harness SHALL write `transcript.json` under the state directory after every turn and, before every model call, adopt the file when its content changed, keeping the items appended since it was written after the edited ones. An unparseable or invalid file SHALL be refused with a note and the previous transcript kept. A provider rejection of a request carrying an adopted edit SHALL restore the last accepted transcript, add a note and retry once. The host's conversation store SHALL keep the unedited messages. The host SHALL be told of every edit through `OnTranscriptEdit`.

#### Scenario: the model prunes its own context
- **WHEN** the model removes an old tool result from `transcript.json` with bash
- **THEN** the next request no longer carries it, the note `[harness] loaded your edited transcript.json (B -> A items; ...)` follows and `OnTranscriptEdit` fires with both counts

#### Scenario: broken edit
- **WHEN** the model leaves a tool call without its result
- **THEN** the next request uses the previous transcript and a note names the reason

#### Scenario: provider rejects an edit
- **WHEN** the provider answers 400 to a request that carries an edit
- **THEN** the last accepted transcript is restored, a note says so and the call is retried once

### Requirement: Meter line
After every model call that reported usage the harness SHALL append the note `[harness] turn N | context C / W tokens | total in I (cached K) out O | $X.XX | M.M min elapsed`, omitting the window when unknown and the cost when unknown, never printing a zero for unknown. It SHALL be on by default and disabled with `NoMeter`.

#### Scenario: unknown price
- **WHEN** the host gave no `Cost` function
- **THEN** the line has no cost segment

### Requirement: First-message context block and fixed prompt
The system prompt SHALL be the pinned text and SHALL NOT vary with the toolkit. When a transcript is new, a leading user item SHALL carry the environment line, one line per described skill with the path of its `SKILL.md`, the tools line (with MCP server names) and the attachment list, omitting empty parts. The core skills catalog SHALL NOT be sent.

#### Scenario: skill read by path
- **WHEN** the model runs `cat PATH` for the listed hello-world skill
- **THEN** it reads the same instructions the `skill` tool returns

### Requirement: Images and other attachments
Host-supplied image, file and audio parts, tool-result parts from bridged tools and images the model adds to the transcript SHALL be stored as blobs next to the transcript and referenced by hash. The model SHALL view an image by adding `{"type":"image","url":"file:///path"}` to an item; the harness SHALL accept only regular png, jpeg, gif or webp files under the working directory, the state directory or the OS temp directories, up to `ImageMaxBytes`, and otherwise replace the part with `[image not attached: REASON]`. A stored attachment the style cannot carry SHALL be replaced for that request by a text note naming its file, never by an error. A `ContentPart` SHALL never hold a path.

#### Scenario: user sends an image and a PDF
- **WHEN** the host runs the freehand client with an image part and a PDF part
- **THEN** both are blobs, the image reaches an image-capable style natively, the PDF becomes a note naming its file on a style without file input, and the context block lists both paths

#### Scenario: model looks at a screenshot
- **WHEN** the model writes a PNG with a shell tool and adds an image part for it to the transcript
- **THEN** the next request carries the image and the file now holds a blob reference

#### Scenario: not an image
- **WHEN** the part points at a text file renamed `.png`
- **THEN** it becomes `[image not attached: not an image]`

### Requirement: Freehand bridge
Freehand SHALL make non-builtin host tools callable from bash through `tn-tool list [PREFIX]`, `tn-tool help NAME` and `tn-tool call NAME '<json>'` (pinned output, exit codes, gating, cancellation and cleanup as specified in SPEC.md §8D), over named pipes in a private directory, without a network listener. A bridged tool's non-text parts SHALL be saved as blobs and announced on a line after the text output.

#### Scenario: MCP call from bash
- **WHEN** the model runs `tn-tool call files_read_file '{"path":"todo.md"}'`
- **THEN** the output is that tool's output, exit 0, and the host's BeforeTool and AfterTool saw it with the bash call as parent

#### Scenario: host hooks reach bridged calls however the adapter is layered
- **WHEN** an adapter made with `New` (no `Options.Hooks`) is layered with `ClientOptions.Harness` on a client whose BeforeTool denies tool `guarded`, and the model runs `tn-tool call guarded`
- **THEN** the call is denied by that hook (exit 1) and the tool does not run

#### Scenario: model tools stay model tools
- **WHEN** `ModelTools` names `write_plan` and the toolkit has `write_plan` and two other custom tools
- **THEN** the model is offered `bash` and `write_plan`, `tn-tool list` shows only the other two, and the tools line counts 2

### Requirement: Harness seam for a per-call transcript
The client SHALL let a harness send a per-call message list that is never kept (`LLMOverride.Send`), SHALL offer a provider rejection (not a context overflow) to the harness at most once per turn through `ClientOverrides.OnRejected` and retry with its answer, SHALL report each call's usage in `AfterLLMEvent.Usage`, SHALL expose the run's identity (`RunInfoFrom(ctx)`: run id, conversation id, style) to hooks and tools, and SHALL call a harness's `ToolsForRun(ctx, base)` with the run context when the harness implements it. With no harness using them, requests and stored history SHALL be byte-identical to before.

#### Scenario: edited context does not reach the store
- **WHEN** a BeforeLLM hook returns `Send` with a shortened message list
- **THEN** that call's request carries the shortened list and the conversation store keeps the full, unedited messages

#### Scenario: one retry after a rejection
- **WHEN** the provider answers HTTP 400 and `OnRejected` returns messages to send
- **THEN** the call is retried once with them, and a second rejection in the same turn takes the usual error path

### Requirement: Host adoption
Freehand SHALL layer over the host's own client (HTTP or in-process; openai, anthropic and gemini styles; streaming), toolkit, hooks, system prompt, budgets and conversation store without replacing any of them, SHALL keep per-run state in a private `StateDir` (host-suppliable, durable across a resumed conversation), SHALL isolate concurrent runs, and SHALL report edits and meter lines to the host through callbacks.

#### Scenario: resumed conversation
- **WHEN** a host supplies a `StateDir` and resumes a conversation id
- **THEN** the run continues from the stored `transcript.json`, with its blobs and outputs intact

#### Scenario: host budgets win
- **WHEN** the host set `MaxTurns` and the harness suggests another
- **THEN** the host's value applies


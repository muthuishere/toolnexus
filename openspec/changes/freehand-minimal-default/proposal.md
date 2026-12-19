## Why

Our `freehand` harness is meant to follow Microsoft's FreeHand (issue #262, MIT, https://github.com/microsoft/FreeHand). Its whole point is **lower context**: the model starts with about 0.35K tokens and one tool, and decides for itself what stays in context. The 0.32.0 adapter does not do that. A faithfulness audit against FreeHand's source (README, AGENTS.md, docs/usage.md, `src/freehand/prompt.md`, `runtime/agent.py`, read 2026-12-19) found these differences:

| FreeHand | toolnexus 0.32 / the first draft of this change |
|---|---|
| exactly ONE tool, `bash` | `bash` + a second `history` tool (and, by default, every host tool on top) |
| context is a file, `transcript.json`; the model edits it with bash and the edited file is what is sent next | a tool with call ids and batched prunes; no file |
| a meter line is appended after every turn, always | optional, off by default |
| bash output capped in the middle at 40,000 chars, full output saved to a file whose path is in the cut marker; every result ends `[exit N, 1.2s]` | no cap; `[exit ...]` only on failure |
| first message carries environment + one line per skill (name, description, PATH); the model reads `SKILL.md` itself | skills behind a `tn-tool call skill` indirection, text in the system prompt |
| MCP: the first message names the servers and the `tools`/`call` commands; the model lists tools on demand | roughly the same via `tn-tool` (kept), but the text sat in the system prompt |
| images: the model adds an image part to the transcript to look at it; local images are copied to a blob folder and the transcript keeps a short reference | none; attachments not covered |
| no plan mode, todo tool, sub-agent tool, automatic compaction or approval prompt; last-resort summary only if the context cannot fit the window | compaction off (kept), the rest n/a |

## What Changes

- **BREAKING (pre-1.0): the model sees exactly ONE tool, `bash`.** `history` is no longer offered by default (opt-in `KeepHistoryTool`, for weaker models and existing hosts).
- **Context is a file.** The harness writes `<stateDir>/transcript.json` after every turn; if the model edited it with bash, the edited version is what is sent next (validated; a bad edit is refused or rolled back and the model is told). Hosts get `OnTranscriptEdit`.
- **The meter line is on by default** and appended to the transcript after every turn (turn, context size / window, tokens with cached share, cost when known, minutes elapsed).
- **bash output** is cut in the middle past `ToolOutputMaxChars` (default 40,000) with the full output saved to a file and its path in the marker; every result ends with `[exit N, S.Ss]` or `[killed after Ns timeout]`. Parameter `timeout_s` (the old `timeout_seconds` is accepted).
- **First-message context block** (a leading user item, host prompt untouched): environment line, one line per skill with the path to its `SKILL.md`, a line naming the other reachable tools and the `tn-tool` commands, and any attachments. The system prompt is one fixed, descriptive text (~170 words) and never changes with the toolkit, so it caches.
- **Skills and other tools** stay reachable from bash: skills by reading `SKILL.md` at the listed path; MCP, custom and other host tools through `tn-tool list [PREFIX] | help NAME | call NAME '<json>'` (kept from the Go spike).
- **Images and other attachments** (user `RunParts`, tool-result parts, files the model wants to look at) are stored as blobs next to the transcript and referenced from it; the model views an image by adding it to the transcript; every kind of attachment is also a file on disk the shell can open.
- **Host adoption** (askx, karya, wfnexus and any other embedder): works over the host's own client, toolkit, hooks, prompt, budgets and conversation store; `StateDir`, `OnTranscriptEdit`, `OnMeter`, `ExcludeEnv` options; the host's store keeps the unedited record.
- `KeepTools` (0.32 surface) stays as the escape hatch. The stand-alone `FreehandClient` in the seven non-Go ports is rebuilt over the adapter so all eight behave the same.

## Capabilities

### Modified Capabilities
- `harness-adapters`: freehand's tool surface, prompt, context file, meter, output cap, attachments and host options (supersedes the unarchived `harness-adapter-seam` "Freehand adapter", "Freehand over the host's client and toolkit", "Id-based prune" and "Meter and shell" requirements).

## Impact

SPEC.md §8D (freehand), §8D.1; all eight ports' freehand adapter and legacy client; conformance fixtures; docs site; CHANGELOG (BREAKING). Honest limits, repeated in the docs: FreeHand itself reports that it wins on frontier models and loses on weaker ones, so freehand stays opt-in and never default. Not done here: Windows (the bridge needs a POSIX shell and `mkfifo`), a real-model benchmark, FreeHand's undo snapshots, prompt-cache keepalive, trusted-folder gating of `AGENTS.md` (hosts own their instructions).

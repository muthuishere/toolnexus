## Why

Our `freehand` harness is meant to follow Microsoft's FreeHand (issue #262): a short runtime-only prompt, one shell tool, and a model that manages its own context. Since the 0.32.0 adapter rewrite it does the opposite by default. It ADDS `bash` and `history` next to every tool the host toolkit already has. With the default builtins that is 11 tools (`apply_patch, bash, edit, glob, grep, history, question, read, todowrite, webfetch, write`) plus one per MCP tool plus `skill`. FreeHand's measured gains come from the small tool surface, so the default delivers none of them. SPEC.md §8D still says "exactly `bash` and `history`", §8D.1 describes the adapter, and the two were never reconciled.

FreeHand's own answer for MCP and skills (its AGENTS.md and docs/usage.md) is that they stay available but are reached through the shell, never as model tools. MCP servers are called from bash through a CLI (`freehand mcp call files read_file '{...}'`). Skills are listed one line each and the model loads them when it needs them.

## What Changes

- **BREAKING (pre-1.0): the freehand model sees exactly two tools, `bash` and `history`, by default**, whatever the host toolkit holds (the one exception is relay tools, see design).
- Every other non-builtin host tool (MCP, custom/`defineTool`, native, HTTP, A2A, and `skill`) becomes callable **from bash** through a command the harness puts on the shell's `PATH`: `tn-tool list`, `tn-tool help NAME`, `tn-tool call NAME '<json>'`. These calls pass the host's BeforeTool/AfterTool hooks and permission rules, with the bash call as parent.
- Builtin tools other than bash (`read`, `write`, `edit`, `grep`, `glob`, `webfetch`, `apply_patch`, `todowrite`, `question`) are dropped: bash covers them.
- Skills are listed in the freehand prompt, one line each, and loaded with `tn-tool call skill '{"name":"NAME"}'`. The core skills catalog, which tells the model to use a `skill` tool, is not sent.
- The default prompt is the one-tool prompt, extended by a byte-pinned tools line and skills section.
- New option `KeepTools` (opt-in) restores the 0.32 behaviour: every host tool stays a model tool and `bash` and `history` are added. `HideOtherBuiltins` keeps its meaning under `KeepTools` and is deprecated.
- `history`, the prune batching, the meter, compaction-off and the trusted warning are unchanged.
- The stand-alone `FreehandClient` in the seven non-Go ports is rebuilt over the adapter, so all eight behave the same (closes the 0.32.0 parity gap for freehand).

## Capabilities

### New Capabilities

### Modified Capabilities
- `harness-adapters`: freehand's default tool surface, prompt and the bash tool bridge (the capability is defined by the unarchived `harness-adapter-seam` change; this change supersedes its "Freehand adapter" and "Freehand over the host's client and toolkit" requirements).

## Impact

SPEC.md §8D (freehand) and §8D.1, all eight ports' freehand adapter and legacy client, a shared conformance fixture, docs site harness pages and the `harnessbench` numbers, CHANGELOG (BREAKING). Go first, as a spike with a mock model; the other seven ports follow only if the spike holds up. Not done here: Windows (the bridge needs a POSIX shell and `mkfifo`), a real-model benchmark.

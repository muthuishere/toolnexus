## Context

`Usage` already carries cache tokens (golang/client.go ~470-600) and the llm event is emitted by `emitLLM` from per-turn usage deltas. Compaction, ConversationStore and PromptCache exist. Issue #261 is additive on top.

## Goals / Non-Goals

**Goals:** cache-aware metrics; verify-retry; resumable limit stops; cache-stable compaction; minimal preset; all eight ports.
**Non-Goals:** changing PromptTokens normalisation (kept provider-reported; breaking and unneeded); a new agent framework; Windows testing.

## Decisions

- **Do not normalise promptTokens.** Add fields, document semantics; consumers compute total = prompt + cacheRead + cacheWrite for anthropic.
- **verify** is a function/hook `(result) -> {ok, output}`; a shell-command convenience wraps it. It runs only when the model stops with no tool calls; retries count separately from maxTurns.
- **Resume** reuses ConversationStore keyed by id; the loop commits history per complete turn (call + all results), so a limit stop between turns is always consistent.
- **Cache-hit share** = cacheRead / (prompt + cacheRead + cacheWrite for anthropic; cacheRead / prompt for openai), reported on the llm event.
- **minimal** is a documented option bundle, not a new code path.

## Risks / Trade-offs

- Eight-port parity cost: phase by item, golang-first; unfinished ports tracked unchecked.
- Compaction at a stable boundary compacts less aggressively; accepted for cache hits.
- verify retries can loop costly; hard cap and budget still apply.

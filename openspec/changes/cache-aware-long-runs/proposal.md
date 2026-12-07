## Why

Issue #261 (found comparing toolnexus with Microsoft's FreeHand harness): the runtime already has the agent loop, ConversationStore, PromptCache, compaction and `Usage` with cache tokens, but consumers such as askx cannot surface cache-aware cost or run long autonomous jobs reliably.

- `MetricEvent` has no cache token fields, so budget/cost built from `OnMetric` overstates cost whenever the provider cache hits.
- There is no done-check, so "give it a spec and let it finish" must be rebuilt by every consumer.
- A `maxTurns` stop ends the run; it cannot be continued.
- Compaction edits the prompt prefix and silently defeats provider caches; the tradeoff is undocumented and unmeasured.
- There is no documented minimal preset for frontier-model users.

## What Changes

1. **Cache metrics** — "llm" and run-level `MetricEvent` gain `cacheReadTokens` / `cacheWriteTokens`; Prometheus gains matching `type` labels. `PromptTokens` semantics per provider are documented (anthropic excludes cache tokens, openai includes cached).
2. **Verify-and-retry** — optional `verify` option on the run loop: after the model stops, a caller-supplied check runs; on failure its output is fed back as the next user turn and the loop continues, up to `maxVerifyRetries`.
3. **Resume after limit stop** — an `incomplete`/`maxTurns` run persists through `ConversationStore`; re-running with the same conversation id continues, and the id is exposed on the result. A limit or budget stop never leaves a half-written tool turn in stored history.
4. **Cache-aware compaction** — compaction keeps the system + tools prefix untouched and compacts at a stable boundary; per-turn cache-hit share is reported; tradeoff documented.
5. **Minimal preset** — a documented `minimal` profile (short system prompt, shell tool only, no forced compaction). Opt-in; default unchanged.

Absent options are byte-identical to today. Additive only.

## Capabilities

### New Capabilities
- `run-verification`: done-check and retry loop.
- `run-resumption`: resumable limit stops with turn-atomic history.

### Modified Capabilities
- `client-request-shaping`: cache-aware compaction, per-turn cache-hit share, minimal preset.
- `observability`: cache token fields on MetricEvent and Prometheus.

## Impact

SPEC.md (§8 client loop, metrics), all eight ports, CHANGELOG, docs site. Delivery is phased: phase 1 (item 1) first and golang-first, then other ports; unfinished ports stay unchecked in tasks.md.

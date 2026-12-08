## Context
See #267. Shipped freehand/codemode (0.31.0) wrap their own tn.Client and overwrite Hooks/SystemPrompt; codemode uses node -e per call and calls Tools.Execute directly.

## Goals / Non-Goals
**Goals:** one Harness seam; embedded freehand/codemode; runtime protocol v1 with node+bun; ledger and reaper; creation-time failure.
**Non-Goals:** clicodemode runtime (needs sessions/cancel/attribution in its WASI protocol; tracked in its repo), SetHarness mid-session, AutoOffAfter fallback, Deno, sandboxing (node/bun are trusted), Windows runs.

## Decisions
- Two seams, Harness (model-facing) and CodeRuntime (execution). Rejected one fused style: it forces every engine swap to touch the harness.
- Embedded, no new packages. Rejected separate adapter packages: ~14 more registry releasables.
- Protocol modelled on clicodemode's codemode-wasi (ops.name, call/callResult, ids) so it drops in later; we define the extra messages first and they follow.
- One driver file, per-engine shim (node: vm; bun: native primitives). Spike decides evaluation strategy per engine and minimum versions.
- Driver written to <state>/driver-<sha256>.mjs and run by path (keeps stdin for the protocol).
- Ledger plus stdin-close: stdin EOF is the primary orphan defence; ledger is the backstop. Kill needs start-time match (pid reuse).
- InnerHooks opt-in to keep the original "no hook overhead" intent.

## Risks / Trade-offs
- Bun partial node:vm -> spike showed AsyncFunction + with(Proxy) passes identically on node 26.7 and bun 1.4.3, so no Bun-specific evaluator is needed yet; keep the option.
- Sync infinite loop cannot be interrupted in-process on either engine -> the host owns a watchdog that kills the child.
- Top-level persistence via source rewrite is approximate -> production driver needs a real scanner (Bun.Transpiler on bun).
- Node/bun unsandboxed -> trusted-mode warning stays.
- Pre-flight is names+syntax only on node/bun -> documented, no schema check.
- Long-lived child lifecycle -> ledger, sweeper, tests with a killed fake host.
- Windows unrun -> stated in CHANGELOG.

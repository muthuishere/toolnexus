## Why

Issue #267: the shipped `freehand` and `codemode` clients overwrite the host's hooks and system prompt, ignore turn cancellation, and (codemode) run inner tool calls outside hooks and permissions on an unsandboxed `node -e` per call with no session state. Fixing each style separately repeats the work for every future style. We want one seam so a harness style, built in or a host's own, composes with the host instead of replacing it.

## What Changes

**Delivery:** Go first on branch feat/harness-adapter-seam so Go hosts (askx, Karya; #267, #268) can consume it now via the branch; the other seven ports follow in a separate release (tracked, unchecked, in tasks.md). Parity rule is deliberately suspended for this interval.

- New `Harness` interface (Tools, Prompt, Hooks, Close) plus `ChainHooks`, a harness registry, `harnessApi` version and a `harnesstest` kit. Opt-in: no harness set means byte-identical behaviour.
- `freehand` and `codemode` become embedded adapters over that interface. The old per-style `NewClient` wrappers stay one release as deprecated aliases.
- Freehand chains the host's hooks and system prompt, and bash honours turn cancellation. `history(prune)` and its pruner are exported building blocks.
- New `CodeRuntime` interface and "runtime protocol v1" (JSON lines, modelled on clicodemode's WASI protocol): sessions, run/check/poll/cancel, call attribution, pause clock, version.
- Embedded runtimes `node` and `bun` share one dependency-free driver with a small shim per engine. Bun uses its native primitives, not `node:vm`. clicodemode becomes a further runtime later.
- Inner `ops.x()` calls route through BeforeTool/AfterTool and permissions when `InnerHooks` is set (default off).
- Client creation fails when the chosen runtime is missing or too old.
- Process ledger: every runtime child gets a file with pid and date; a sweeper reaps stale children, killing only after a start-time match.
- **BREAKING (pre-1.0):** the Node-subprocess codemode runtime is replaced; the old client name remains as a deprecated alias.

## Capabilities

### New Capabilities
- `harness-adapters`: the Harness seam, ChainHooks, registry, harnesstest, freehand and codemode adapters.
- `code-runtime-protocol`: the CodeRuntime interface, protocol v1, node and bun runtimes, creation-time checks.
- `process-ledger`: pid/date ledger, stale sweep, safe kill.

### Modified Capabilities

## Impact

All eight ports (parity), SPEC §8D, docs site harness pages, examples, CHANGELOG. No new registry packages. Not done here: the clicodemode runtime (needs its protocol work), `SetHarness` mid-session switching, the fallback policy (AutoOffAfter), Windows runs.

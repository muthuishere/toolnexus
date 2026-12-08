## 1. Spec
- [x] 1.1 SPEC.md §8D: Harness, ChainHooks, registry, runtime protocol v1, ledger format
- [x] 1.2 Spike (spikes/harness-adapter): shared driver on node and bun; record versions and findings (17/17 on node 26.7.0 and bun 1.4.3; FINDINGS.md)

## 2. Go reference
- [x] 2.1 Harness interface, ChainHooks, registry, harnessApi, harnesstest
- [x] 2.2 Freehand adapter (chain hooks/prompt, cancellable bash, exported history pruner)
- [x] 2.3 CodeRuntime host, node and bun adapters, shared driver, creation-time check (golang/coderuntime)
- [x] 2.4 Codemode adapter (REPL+Poll, InnerHooks, cancel, Close)
- [x] 2.5 Process ledger, listProcs, reapStale, CLI `toolnexus procs`
- [x] 2.6 Tests incl. killed-host orphan, pid reuse, protocol conformance cases (Go; run.mjs cases on node and bun)

## 3. Ports (DEFERRED: separate release after Go is consumed by hosts; parity debt is intentional)
- [ ] 3.1 js
- [ ] 3.2 python
- [ ] 3.3 java
- [ ] 3.4 csharp
- [ ] 3.5 elixir
- [ ] 3.6 clojure
- [ ] 3.7 rust
- [ ] 3.8 driver byte-identity check in CI; one conformance job for node+bun

## 4. Docs and release
- [ ] 4.1 Docs harness pages, examples per port, CHANGELOG (BREAKING note, gaps named)
- [ ] 4.2 Reply on #267; open clicodemode issue for protocol v1
- [ ] 4.3 Go consumable from the branch (go get ...@feat/harness-adapter-seam); no tag until the owner says
- [ ] 4.4 Other ports, then 0.32.0 for all

## 5. Issue #268 additions (Go)
- [x] 5.1 Freehand accepts host Client (HTTP or in-process) + Toolkit; prompt appended
- [x] 5.2 bash is a registered tool; permission gate, BeforeTool/AfterTool, cancellation
- [x] 5.3 history by call ids, batched prunes
- [x] 5.4 Meter line from llm metric event; configurable shell
- [x] 5.5 Tests per #268 acceptance; examples/harnessstyles updated

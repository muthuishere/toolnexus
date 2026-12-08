## 1. Spec
- [ ] 1.1 SPEC.md §8D: Harness, ChainHooks, registry, runtime protocol v1, ledger format
- [x] 1.2 Spike (spikes/harness-adapter): shared driver on node and bun; record versions and findings (17/17 on node 26.7.0 and bun 1.4.3; FINDINGS.md)

## 2. Go reference
- [ ] 2.1 Harness interface, ChainHooks, registry, harnessApi, harnesstest
- [ ] 2.2 Freehand adapter (chain hooks/prompt, cancellable bash, exported history pruner)
- [ ] 2.3 CodeRuntime host, node and bun adapters, shared driver, creation-time check
- [ ] 2.4 Codemode adapter (REPL+Poll, InnerHooks, cancel, Close)
- [ ] 2.5 Process ledger, listProcs, reapStale, CLI `toolnexus procs`
- [ ] 2.6 Tests incl. killed-host orphan, pid reuse, protocol conformance cases

## 3. Ports (parity: js python java csharp elixir clojure rust)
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
- [ ] 4.3 0.31.1 freehand patch, then 0.32.0 release

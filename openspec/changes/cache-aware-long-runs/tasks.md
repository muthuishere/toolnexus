## 1. Cache metrics (item 1) - DONE in all 8 ports
- [x] 1.1 SPEC.md §8D
- [x] 1.2 golang  - [x] 1.3 js  - [x] 1.4 python  - [x] 1.5 java  - [x] 1.6 csharp  - [x] 1.7 elixir  - [x] 1.8 clojure (event only: no Prometheus registry in this port)  - [x] 1.9 rust
- [x] 1.10 Tests: anthropic, openai, no-cache-data per port (+ streaming where noted in PR)

## 2. Harness styles (#262 freehand, #263 codemode) - DONE in all 8 ports
- [x] 2.1 SPEC.md §8D  - [x] 2.2 golang  - [x] 2.3 js  - [x] 2.4 python  - [x] 2.5 java  - [x] 2.6 csharp  - [x] 2.7 elixir  - [x] 2.8 clojure  - [x] 2.9 rust
- [x] 2.10 Real-model e2e (spikes/harness-styles/e2e): all three clients, deterministic check + jevx judge

## 3. Verify-and-retry (item 2) - OPEN
- [ ] 3.1 first-class option (works today via afterRound); notify host when afterRound cannot fire on the last allowed turn
## 4. Resume after limit stop (item 3) - OPEN
- [ ] 4.1 resume id + incomplete marker on RunResult; test killing a run between tool call and result
## 5. Cache-aware compaction (item 4) - OPEN
- [ ] 5.1 stable-boundary compaction + per-turn cache-hit share + docs
## 6. Close-out
- [x] 6.1 CHANGELOG Unreleased  - [ ] 6.2 docs-site pages  - [ ] 6.3 larger e2e (20 runs x models)  - [ ] 6.4 bump + release

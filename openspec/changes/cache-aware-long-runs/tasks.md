## 1. Cache metrics (item 1) - DONE in all 8 ports
- [x] 1.1 SPEC.md §8D
- [x] 1.2 golang  - [x] 1.3 js  - [x] 1.4 python  - [x] 1.5 java  - [x] 1.6 csharp  - [x] 1.7 elixir  - [x] 1.8 clojure (event only: no Prometheus registry in this port)  - [x] 1.9 rust
- [x] 1.10 Tests: anthropic, openai, no-cache-data per port (+ streaming where noted in PR)

## 2. Harness styles (#262 freehand, #263 codemode) - DONE in all 8 ports
- [x] 2.1 SPEC.md §8D  - [x] 2.2 golang  - [x] 2.3 js  - [x] 2.4 python  - [x] 2.5 java  - [x] 2.6 csharp  - [x] 2.7 elixir  - [x] 2.8 clojure  - [x] 2.9 rust
- [x] 2.10 Real-model e2e (spikes/harness-styles/e2e): all three clients, deterministic check + jevx judge

## 3. Verify-and-retry, resume, cache-hit share (items 2-4) - DONE in all 8 ports
- [x] 3.1 SPEC.md section 8E
- [x] 3.2 golang  - [x] 3.3 js  - [x] 3.4 python  - [x] 3.5 java  - [x] 3.6 csharp  - [x] 3.7 elixir  - [x] 3.8 clojure (no streaming loop)  - [x] 3.9 rust
- [x] 3.10 Item 5 (minimal preset): the freehand client is the preset; no separate code

## 4. Docs, examples, e2e
- [x] 4.1 docs-site Harness styles + Long runs pages; examples per port
- [x] 4.2 statistical e2e (spikes/harness-styles/e2e/RESULTS.md)

## 5. Release
- [ ] 5.1 bump + tag (owner-gated)

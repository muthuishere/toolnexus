## 1. Spec
- [x] 1.1 OpenSpec change: proposal, design, spec delta (harness-adapters)
- [x] 1.2 SPEC.md §8D freehand rewritten (minimal surface, tn-tool bridge, pinned prompt); §8D.1 points to it

## 2. Go spike and reference (mock model)
- [x] 2.1 Default tool surface: bash + history (+ relay); builtins dropped; KeepTools restores 0.32
- [x] 2.2 tn-tool bridge: FIFO transport, list/help/call, exit codes, 0700 dir, removed on Close
- [x] 2.3 Bridged calls through host permission rules + BeforeTool/AfterTool (ParentID), cancellation
- [x] 2.4 Pinned prompt: one-tool text, tools line, skills section; core skills catalog suppressed
- [x] 2.5 Tests with the mock LLM against the shared examples (skill via tn-tool, MCP via tn-tool, deny, cancel, empty toolkit, KeepTools)
- [x] 2.6 Request-size comparison vs 0.32 default (harnessbench or a spike program), recorded (`golang/examples/freehandspike`: 7964 vs 27659 request bytes over 3 turns, 2 vs 18 tools)
- [x] 2.7 freehandhistory example and expected output updated; legacy NewClient still works

## 3. Parity (only after the Go spike is accepted)
- [ ] 3.1 js
- [ ] 3.2 python
- [ ] 3.3 java
- [ ] 3.4 csharp
- [ ] 3.5 elixir
- [ ] 3.6 clojure
- [ ] 3.7 rust
- [ ] 3.8 Shared conformance fixture: tool list, prompt bytes, tn-tool list/help output for the examples toolkit
- [ ] 3.9 Legacy FreehandClient rebuilt over the adapter in the seven non-Go ports

## 4. Docs and changelog
- [ ] 4.1 Site freehand page, chooser/guide pages, harnessbench numbers
- [ ] 4.2 CHANGELOG Unreleased: BREAKING entry with gaps (Windows, Java process group)

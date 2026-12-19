## 1. Spec
- [x] 1.1 OpenSpec change: proposal, design (with the FreeHand faithfulness audit), spec delta (harness-adapters)
- [x] 1.2 SPEC.md section 8D freehand rewritten to follow FreeHand (one tool, transcript file, meter, output cap, context block, attachments, host adoption)

## 2. Go (spike v1 shipped: bridge, gating, Close, KeepTools, e2e suite; commits 657eb79 8ea632e c2db095 48edcb1)
- [x] 2.1 tn-tool bridge, gated calls, cancellation, Close, POSIX-only PATH prefix, panic safety (v1)
- [ ] 2.2 One model tool: drop `history` from the default surface (`KeepHistoryTool` opt-in); fixed prompt literal (no toolkit-dependent text)
- [ ] 2.3 bash: `timeout_s`, tail line `[exit RC, S.Ss]` / `[killed after Ts timeout]`, middle cut at `ToolOutputMaxChars`, full output file under `outputs/`
- [ ] 2.4 transcript.json: write after every turn, adopt edits (validate, keep current-turn tail), refuse with note, roll back on provider rejection, `OnTranscriptEdit`
- [ ] 2.5 Meter default on, note items, `NoMeter`, `OnMeter`, unknown cost omitted
- [ ] 2.6 First-message context block (environment, skills with paths, tools line, attachments); core catalog suppressed; `tn-tool list [PREFIX]`
- [ ] 2.7 Attachments: blobs, stored/input forms, image validation, host RunParts, style-unsupported kinds as notes, bridged tool parts saved
- [ ] 2.8 Host options: StateDir (durable, per conversation), ExcludeEnv, TranscriptPathInShell, host budgets win; resumed conversation
- [ ] 2.9 Style conversion of items for openai, anthropic, gemini; streaming still emits events
- [ ] 2.10 e2e suite updated to the new contract (one tool, transcript edit, meter, attachments, resume) with mutation check
- [ ] 2.11 Request-size comparison re-recorded; freehandhistory/freehandspike examples and expected outputs updated

## 3. Parity (only after the Go rework is accepted)
- [ ] 3.1 js
- [ ] 3.2 python
- [ ] 3.3 java
- [ ] 3.4 csharp
- [ ] 3.5 elixir
- [ ] 3.6 clojure
- [ ] 3.7 rust
- [ ] 3.8 Shared conformance fixture: tool list, prompt bytes, context block, tn-tool output, transcript edit cases, meter line, blob forms
- [ ] 3.9 Legacy FreehandClient rebuilt over the adapter in the seven non-Go ports

## 4. Docs and changelog
- [ ] 4.1 Site freehand page rewritten (one tool, transcript, meter, attachments, host adoption, frontier-model caveat), chooser/guide pages, harnessbench numbers
- [ ] 4.2 CHANGELOG Unreleased: BREAKING entry with gaps (Windows, Java process group, undo, cache keepalive)

## 1. Spec
- [x] 1.1 OpenSpec change: proposal, design (with the FreeHand faithfulness audit), spec delta (harness-adapters)
- [x] 1.2 SPEC.md section 8D freehand rewritten to follow FreeHand (one tool, transcript file, meter, output cap, context block, attachments, host adoption)

## 2. Go (spike v1 shipped: bridge, gating, Close, KeepTools, e2e suite; commits 657eb79 8ea632e c2db095 48edcb1)
- [x] 2.1 tn-tool bridge, gated calls, cancellation, Close, POSIX-only PATH prefix, panic safety (v1)
- [x] 2.2 One model tool: drop `history` from the default surface (`KeepHistoryTool` opt-in); fixed prompt literal (no toolkit-dependent text)
- [x] 2.3 bash: `timeout_s`, tail line `[exit RC, S.Ss]` / `[killed after Ts timeout]`, middle cut at `ToolOutputMaxChars`, full output file under `outputs/`
- [x] 2.4 transcript.json: write after every turn, adopt edits (validate, keep current-turn tail), refuse with note, roll back on provider rejection, `OnTranscriptEdit`
- [x] 2.5 Meter default on, note items, `NoMeter`, `OnMeter`, unknown cost omitted
- [x] 2.6 First-message context block (environment, skills with paths, tools line, attachments); core catalog suppressed; `tn-tool list [PREFIX]`
- [x] 2.7 Attachments: blobs, stored/input forms, image validation, host RunParts, style-unsupported kinds as notes, bridged tool parts saved
- [x] 2.8 Host options: StateDir (durable, per conversation), ExcludeEnv, TranscriptPathInShell, host budgets win; resumed conversation
- [x] 2.9 Style conversion of items for openai, anthropic, gemini; streaming still emits events (openai + anthropic; no port has a gemini client loop, Gemini is a schema adapter only per SPEC §0 item 7, so gemini conversion is N/A everywhere)
- [x] 2.10 e2e suite updated to the new contract (one tool, transcript edit, meter, attachments, resume) with mutation check
- [x] 2.11 Request-size comparison re-recorded; freehandhistory/freehandspike examples and expected outputs updated

- [x] 2.12 Seam additions the transcript needs (SPEC §8D.1): `LLMOverride.Send`, `ClientOverrides.OnRejected`/`RejectedEvent`, `AfterLLMEvent.Usage`, `RunInfoFrom`, optional `RunTools`, `RunEnder` (run context ends when the run returns) and `RunInfo.HostHooks` (bridged calls take the hooks of the client running each run, however the adapter is layered), `PartSupported`; `ModelTools` option (Karya plan mode); macOS bridge `Close` hang fixed (request FIFO opened non-blocking)

Go verification (2026-12-20): mutation check = 7 rule breaks (meter off, edit never adopted, history always offered, rollback note dropped, no output cap, tools-line wording, attachments inlined as base64), each caught by at least one test. Request bytes over the 3-turn freehandspike task: plain 26386, KeepTools 27823, freehand default 11431 (1 tool, system 1286 bytes).

## 3. Parity (only after the Go rework is accepted)
- [x] 3.1 js (1462 tests; no Gemini style, no relay source)
- [x] 3.2 python (1812 tests; state dir byte-identical to Go on a scripted run)
- [x] 3.3 java (1304 tests; no process group: descendants walked; signal exit 128+N)
- [x] 3.4 csharp (1532 tests; signal exit 137; output decoded as UTF-8)
- [x] 3.5 elixir (mix coveralls >= 95%; cancelled bridged call is killed, not answered [cancelled])
- [x] 3.6 clojure (921 tests, all five JVM/cljgo modes agree)
- [x] 3.7 rust (cargo fmt/clippy -D warnings/test/--no-default-features)
- [x] 3.8 Shared conformance fixture `conformance/freehand/` (267 cases from Go; every port loads it); `freehandOptions` parity group (24 options)
- [x] 3.9 Legacy FreehandClient rebuilt over the adapter in the seven non-Go ports

Parity verification (2026-12-20): every port passes all 267 fixture cases byte for byte and its CI command on macOS; Linux runs in Docker listed in the PR.

## 4. Docs and changelog
- [x] 4.1 Site freehand page rewritten (one tool, transcript, meter, attachments, host adoption, frontier-model caveat), chooser/guide pages, harnessbench numbers
- [x] 4.2 CHANGELOG Unreleased: BREAKING entry for all eight ports with the per-port gaps

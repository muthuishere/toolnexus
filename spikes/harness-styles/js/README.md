# harness-styles spikes: JavaScript/TypeScript port

Port of `../main.go` using only the public API of `js/` (imported from `js/dist/index.js`). Scripted OpenAI-shaped mock LLM on a local HTTP server: no network, key is `YOUR_KEY_HERE`. Toolkit is built with `builtins: false`. No port source, SPEC.md or other spike was edited.

Run: `cd js && npm run build` (if dist is stale), then `node spikes/harness-styles/js/spike.mjs freehand|codemode|verify` (from the repo root: `node spikes/harness-styles/js/spike.mjs <mode>`).

## Output (exact, as run)

### freehand
```
default  request bytes per turn: [337,9337,18336,27333] status done
freehand request bytes per turn: [523,9523,18522,1153,10161] status done
last-turn bytes default vs freehand: 27333 vs 10161
```
Turn 4 of the freehand run (the request right after the model called `history`) drops from 18522 to 1153 bytes. The 10161 on turn 5 is the fresh "echo ok" output (it sits in the last-2 window, so it is kept). PASS.

### codemode
```
tool result: sum 3,30
tool result: script 2 detached
tool result: script 2: sum 3,30
tools visible to model on turn 1: ["REPL","Poll"]
status done turns 4
```
PASS: Promise.all fan-out of two `tools.add` RPCs (stdio JSON lines to a node subprocess, executed via `toolkit.execute`), detach:true + Poll, and `add` is hidden from the model's tool list (verified from the request body the mock received).

### verify
```
verify-retry: status done turns 3 retries 2 text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2 : status incomplete turns 3 text 
resume run 3 : status done turns 1 text finished
```
PASS: afterRound with `final` injects a user message and continues (capped at 3 in the hook); maxTurns stop is reported loudly as `incomplete`/`limit: "maxTurns"`; the stored history has 0 dangling tool calls; run 3 finishes.

## Gaps via public API

None blocking. Observations:
- Tool-list override: `beforeLLM` returning `{tools}` works, so the model-visible schema can differ from the toolkit. The hidden `add` remains callable through `toolkit.execute` and, if the model calls it directly, through the loop (the filter only changes what the model is shown; it is not an enforcement boundary).
- `afterRound` does not fire on a final round when no turn remains (`turn+1 >= maxTurns`), so verify-retry cannot inject on the very last allowed turn. Same as the Go reference presumably; not probed there.
- The conversation id is `ask(prompt, { toolkit, id })`; the store is readable via `client.conversationStore().get(id)` (async in JS, sync-ish in Go). The history is the OpenAI-shaped transcript, which let the spike inspect tool_call_id pairing.
- The codemode REPL/Poll/RPC bridge is entirely spike code (nothing in the port supplies it); the port only needed `defineTool`, `toolkit.execute` and the `beforeLLM` tools override. A stdout-line RPC protocol (`@@` prefix) means a script that logs a line starting with `@@` would be misread: spike shortcut, not a port gap.
- Not run: the Anthropic style, streaming loop paths (`stream`/`ask` with on_text) and a real LLM; only the OpenAI non-streaming loop was exercised.

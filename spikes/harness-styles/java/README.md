# harness-styles spikes: Java port

Same three spikes as ../main.go (Go), written against the Java port's PUBLIC API only
(`io.github.muthuishere.toolnexus`: `Toolkit`, `LlmClient`, `NativeTool`, `Json`). No port source, SPEC.md or other spike was edited.
LLM = scripted OpenAI-shaped mock on a local `com.sun.net.httpserver` port (no network, key `YOUR_KEY_HERE`). Builtins disabled via `Toolkit.Options().builtins(false)`.

## Run

    cd java && ./gradlew compileJava --no-daemon     # once (needs network for the foojay plugin; --offline failed)
    cd ../spikes/harness-styles/java && ./run.sh freehand|codemode|verify

Files: `Spikes.java` (single-file source launcher), `run.sh` (builds the classpath from java/build + the gradle cache).
Env used: OpenJDK 26 launcher against classes compiled by the Java 21 toolchain, node v24.

## Exact output (all three ran)

### freehand
```
default  request bytes per turn: [337, 9337, 18336, 27333] status done
freehand request bytes per turn: [523, 9523, 18522, 1153, 10161] status done
```
After the model calls `history{prune:true}` (turn 3), the next request drops from the ~27.3 KB it would have been to 1153 bytes (old tool outputs replaced by a stub in `beforeLLM`). The freehand run takes one extra turn (the prune call itself). PASS.

### codemode
```
turn 0 model sees tools: [REPL, Poll, add] -> after hide: 2
turn 1 model sees tools: [REPL, Poll] -> after hide: 2
turn 2 model sees tools: [REPL, Poll] -> after hide: 2
turn 3 model sees tools: [REPL, Poll] -> after hide: 2
tool result: sum 3.0,30.0
tool result: script 2 detached
tool result: script 2: sum 3.0,30.0
status done turns 4
```
The model-facing schema is only REPL + Poll (the `beforeLLM` hook filtered `add`); the REPL's node subprocess still reached `add` through `toolkit.execute` (stdio JSON-lines RPC), with `Promise.all` fan-out and `detach:true` + `Poll` working. PASS.
Cosmetic: Java prints `3.0` where Go printed `3` (the spike's own double formatting, not the port).
Observation (not verified further): the per-turn log printed at turn 1+ already lacks `add`; the hook's own previous override may be visible in `ev.tools()` on later turns. It does not affect the result.

### verify
```
verify-retry: status done turns 3 retries 2 text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2 : status incomplete turns 3 text 
resume run 3 : status done turns 1 text finished
```
- verify-retry: `Hooks.afterRound` fired on the final round, `RoundInjection.of(...)` injected a user message, loop continued; capped at 3 (2 used). PASS.
- resume: `ask(prompt, toolkit, "job-1")` stopped at `maxTurns` (status incomplete, limit maxTurns). Stored history has 0 dangling tool calls (7 msgs, every tool_call answered). Run 3 finishes ("finished"). Run 2 hits maxTurns again (the mock needs 7 calls total, 3 turns per run), so completion takes three runs. PASS.

## Gaps via public API

None found. Everything needed exists publicly: `Hooks.beforeLLM` (messages + tools override), `Hooks.afterRound` (`isFinal`, `RoundInjection`), conversation ids via `ask(prompt, toolkit, id)`, a pluggable `ConversationStore` (`Options.store`, so the stored history is inspectable without a client accessor), `Toolkit.execute`, `NativeTool.of`.
Minor differences from Go, none blocking:
- Java has no `client.ConversationStore()` getter; the spike passes its own `InMemoryConversationStore` through `Options.store` and reads it back.
- Messages and tools are untyped `Map`/`List<Object>`, so the prune and tool-hide hooks are map surgery (same as Go).
- There is no first-class "tool list override that is applied once": the hide filter must run every turn in `beforeLLM`.
- The build needed network (`./gradlew --offline` failed resolving the foojay settings plugin).
- Windows and the real-LLM paths were not run.

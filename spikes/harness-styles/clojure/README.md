# Harness-styles spike: Clojure port

Same three spikes as `../main.go`, on the Clojure port's public API only
(`toolnexus.core/build`, `toolnexus.client/{create-client,run,ask}`, `toolnexus.tool/{tool,success}`).
Scripted OpenAI-shaped mock LLM on a local JDK `HttpServer` (no network, key `YOUR_KEY_HERE`).
Builtins disabled (`{:builtins false}`). No port source, SPEC.md or other spike was edited.

Run: `cd spikes/harness-styles/clojure && clojure -M spike.clj freehand|codemode|verify`
(Prints a harmless "Use of :paths external to the project" deprecation warning, because deps.edn points at `../../../clojure/src`.)

## Exact output (all three actually ran, JVM host; cljgo not run)

```
freehand:
default  request bytes per turn: [337 9337 18336 27333] status done
freehand request bytes per turn: [523 9523 18522 1153 10161] status done

codemode:
tool result: sum 3,30
tool result: script 2 detached
tool result: script 2: sum 3,30
model-visible tools: [Poll REPL]
status done turns 4

verify:
verify-retry: status done turns 3 retries 2 text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2 : status incomplete turns 3 err nil text 
resume run 3 : status done turns 1 err nil text finished
```

## Verdicts

1. **freehand: PASS.** A `:before-llm` hook rewrites old `tool` messages to a stub once the model has called `history`.
   Request size falls from 18522 to 1153 bytes on the turn after the prune, and the rewrite persists (the final request is
   10161 versus 27333 in the default run). Replacing `:messages` from `:before-llm` is public and persists for the run.
2. **codemode: PASS.** The model sees only `[Poll REPL]`: the hook's `:tools` replacement hides `add`.
   `REPL` spawns `node`, `tools.<name>(args)` is a stdio JSON-line RPC (`@@{...}`) answered by `core/execute`
   against the full toolkit, and `Promise.all` fans out (the spike services each RPC in its own `future`).
   `detach:true` returns "script 2 detached" and `Poll` returns its output.
3. **verify: PASS.** `:after-round` with `:final` true returns `{:inject [...]}`. Two injections gave 3 turns, "third attempt",
   and the cap of 3 was not hit. Resume: run 1 stopped at maxTurns (`:status "incomplete"`, `:limit "maxTurns"`) with 7 stored
   messages and 0 dangling tool calls. Run 2 hit maxTurns again. Run 3 finished ("finished"). The turn counter restarts per
   run, and the transcript carries over by conversation id.

## Gaps

No blocking gap. Every needed seam is public. Minor notes:
- There is no `ConversationStore()` accessor. I read stored history through the client's `:store` map
  (`((:store client) :get) id`), the documented `{:get :save ...}` contract. Passing your own store would be the cleaner route.
- The spike needs a JSON codec for the mock and the RPC. It uses `koine.json`, the port's own dependency, not a toolnexus API.
- `:after-round` on a final round fires only when a turn remains (`turn+1 < max-turns`). That is fine here, but a verify-retry
  on the very last allowed turn is silently skipped, with no signal to the host.
- Hook messages and tools are keyword maps (`:role`, `[:function :name]`), not the wire's string keys. This differs from the
  Go structs but is not a capability gap.
- Not run: cljgo host. Windows. Real LLM.

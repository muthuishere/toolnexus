# Harness-style spikes: Elixir port (issues #261, #262, #263)

Same three spikes as `../main.go`, using only the public Elixir API (`Toolnexus.create_toolkit!`, `Toolkit.register/execute`, `Client.create/run/ask/conversation_store`, `Client.InMemoryConversationStore.get`, hooks `before_llm` / `after_round`). No port source, SPEC or other spike was edited. Mock LLM = scripted OpenAI-shaped server on `:gen_tcp` (localhost, no network, key `YOUR_KEY_HERE`). Builtins disabled (`builtins: false`).

Run (from the repo; needs elixir and node):

    cd elixir && mix run ../spikes/harness-styles/elixir/spike.exs freehand|codemode|verify

## Exact output

freehand:

    default  request bytes per turn: [337, 9337, 18336, 27335, 36335, 45337, 54336] status done
    freehand request bytes per turn: [523, 9523, 18522, 27521, 1369, 10382, 10598] status done
    after-prune request (turn 5): default 36335 vs freehand 1369 bytes; last turn 54336 vs 10598

codemode:

    tools the model saw per request: [["REPL", "Poll"], ["REPL", "Poll"], ["REPL", "Poll"], ["REPL", "Poll"]]
    tool results: ["sum 3,30\n", "script 2 detached", "script 2: detached sum 300"]
    status done turns 4 text "done"

verify:

    == verify-retry (after_round hook, cap 3) ==
    llm requests 4 injections 3 status done turns 4 text "VERIFIED"
    == resume (max_turns 2, same conversation id) ==
    resume run 1: status incomplete turns 2 text ""
    stored msgs 5 dangling tool calls 0 []
    resume run 2: status incomplete turns 2 text ""
    resume run 3: status done turns 1 text "all done"

## Results

1. freehand: PASS. The `before_llm` hook rewrites old `tool` messages to a stub once the model has called `history`; the request after the prune drops 36335 -> 1369 bytes and stays about 5x smaller. (Freehand turn 1 is bigger, 523 vs 337, because it also ships the `history` tool schema.)
2. codemode: PASS. REPL runs JS in a node subprocess; `tools.add(...)` is a stdio JSON-line RPC to `Toolkit.execute`; `Promise.all` fan-out returned 3,30; `detach:true` returned immediately and `Poll` returned the detached output. `add` is registered in the toolkit but hidden from the model (requests carried only REPL and Poll).
3. verify/resume: PASS. `after_round` with `final: true` injected 3 corrective user messages (cap 3), the 4th reply passed. `max_turns: 2` gives status `incomplete`; the stored transcript has no dangling tool calls (every assistant tool_call has a tool result); run 2 is incomplete again, run 3 finishes `done`.

## Gaps (via public API)

- None blocking. Every needed seam exists: `before_llm` can return both `:messages` and `:tools` overrides (used for pruning and for hiding `add`), `after_round` exists with `final`/`text`/`messages` and `%{inject: [...]}`, `ask/4` takes a conversation id.
- Caveat: the tool-list override is per turn and hook-based. A hidden tool is still registered in the toolkit and still callable by name through `Toolkit.execute` (that is what the RPC relies on), but the model can still emit a call to `add` and the loop would run it, since tool lookup uses the full toolkit, not the filtered list. Not tested here.
- There is no first-class "freehand" or "codemode" option, and no built-in REPL or Poll; the spike hand-rolls them. The history-prune and stub logic live in user code.
- The `after_round` cap-3 counter is user state (no built-in verify-retry cap).
- Not run: Windows; real LLM; node subprocess sandboxing (the REPL runs arbitrary JS unsandboxed; fine for a spike).

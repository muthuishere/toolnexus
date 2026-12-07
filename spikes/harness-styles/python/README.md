# harness-styles spike: Python port

Same three spikes as `../main.go`, on the Python port's PUBLIC API only (`create_toolkit(builtins=False)`, `create_client`, `Tool`, `ToolResult`, `hooks` dict, `Client.ask(id=)`, `Client.conversation_store`). Scripted OpenAI-shaped mock LLM on a local `ThreadingHTTPServer` (no network, key is `YOUR_KEY_HERE`). No port source, SPEC or other spike was edited.

Run (Python 3.12 venv of the port, node 24 on PATH):

    cd spikes/harness-styles/python && ../../../python/.venv/bin/python spike.py all   # or freehand | codemode | verify

## Exact output (also saved in `out.txt`)

```
=== freehand
default  request bytes per turn: [364, 9385, 18405, 27423] status done
freehand request bytes per turn: [564, 9585, 18605, 1257, 10286] status done
=== codemode
tools visible to model: ['REPL', 'Poll']
tool result: sum 3,30
tool result: script 2 detached
tool result: script 2: sum 3,30
status done turns 4
=== verify
verify-retry: status done turns 3 retries 2 text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2 : status incomplete turns 3 err None text 
resume run 3 : status done turns 1 err None text finished
```

## Results

1. **freehand: PASS.** A `before_llm` hook returns `{"messages": ...}`; after the model calls `history` the old tool outputs become a stub. Request bytes: default grows 364 -> 27423; freehand drops to 1257 on the turn after prune (vs ~27k default), then 10286 with the new output.
2. **codemode: PASS.** Model sees only `['REPL', 'Poll']` (the `add` tool is removed from `ev["tools"]` in `before_llm`). REPL runs JS in a `node -e` subprocess; `tools.add(...)` is a JSON-line RPC (`@@{...}` out, `{"id","result"}` in) to `toolkit.execute`. `Promise.all` fan-out works (RPCs handled as concurrent asyncio tasks). `detach:true` returns "script 2 detached"; `Poll` awaits it and returns the output. `add` is still callable by the REPL because it stays registered in the toolkit; only the schema sent to the model is filtered.
3. **verify: PASS.** `after_round` returning `{"inject": [...]}` on a final round continues the loop: 2 retries, finishes at turn 3 ("third attempt"), cap of 3 enforced in the hook. Resume: run 1 with `max_turns=3` ends `status=incomplete limit=maxTurns`; stored history = 7 messages, **0 dangling tool calls** (every tool call has its tool result); run 2 is again incomplete (3 more noop turns); run 3 finishes (`done`, text "finished"). Caveat: the mock script advances globally across runs, so "run 3 finishes" shows the stored conversation is resumable, not that a real model would converge.

## Gaps (via public API only)

- **No gap blocked any spike.** Everything worked with hooks + registered tools + `ask(id=)`.
- Mild friction, not blockers:
  - **Tool-list override works only through `before_llm`** (returns `tools`). There is no first-class "hidden from model, callable by toolkit" flag on `Tool`; the spike filters by substring on the serialized schema, which is a hack. A `hidden`/`model_visible=False` field or name allowlist option on the client would be cleaner.
  - **Tool schemas in `before_llm` are provider-shaped dicts** (OpenAI `{"type":"function","function":{"name":...}}`; Anthropic style differs), so a style-agnostic filter must inspect both shapes.
  - **`after_round` injection is a user message only**; it cannot carry a different role, nor trigger a different action (e.g. rewrite the last assistant message). Enough for verify-retry.
  - **`conversation_store` is a property** (not a method); `get/save` are async. Stored transcript is the full wire transcript, so dangling-call checks are possible by the caller; the library does not itself repair a transcript cut mid tool-call (not exercised here: a maxTurns stop ends after tool results, so none occurred).
  - No `Tool` helper for a raw Tool with an input_schema except the `Tool(...)` dataclass (`define_tool` infers schema from a function); the spike builds `Tool(...)` directly with `source="custom"`.
- Not run: Windows, streaming path (`stream`) for any of the three hooks, non-OpenAI style (anthropic) tool-filter shape.

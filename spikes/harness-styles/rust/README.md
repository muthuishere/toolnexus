# harness-styles spike: Rust port

Same three spikes as `../main.go` (Go), on the Rust port's PUBLIC API only
(`toolnexus::{create_toolkit, define_tool, client::{create_client, Hooks, ...}}`).
No port source, SPEC.md or other spike was edited. Issues #261, #262, #263.

- Mock LLM: hand-rolled scripted OpenAI-shaped HTTP server on loopback (tokio TcpListener). No network, key is `YOUR_KEY_HERE`.
- Toolkit: `builtins: Some(BuiltinsConfig::off())`, tools via `extra_tools`.
- Needs `node` on PATH (codemode).

Run: `cargo run -q -- freehand | codemode | verify` (cargo 1.99.0, built OK, no warnings blocking).

## Output (exact, as run)

```
$ cargo run -q -- freehand
default  request bytes per turn: [337, 9335, 18332, 27327] status done
freehand request bytes per turn: [523, 9521, 18518, 1147, 10153] status done

$ cargo run -q -- codemode
tool result: sum 3,30
tool result: script 2 detached
tool result: script 2: sum 3,30
tools visible to model: ["REPL", "Poll"]
status done turns 4

$ cargo run -q -- verify
verify-retry: status done turns 3 retries 2 err None text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2 : status incomplete turns 3 err None text 
resume run 3 : status done turns 1 err None text finished
```

## Results

1. freehand: PASS. After the model calls `history`, a `before_llm` hook returns `LlmOverride{messages}` with old tool outputs stubbed; request bytes fall 18518 -> 1147 on the next turn (default grows to 27327). Tool-result messages are OpenAI-shaped `{role:"tool",content}`, so the rewrite is trivial.
2. codemode: PASS. Model sees only REPL + Poll (`add` removed by `before_llm` `LlmOverride{tools}`), yet `tools.add(...)` from node works through `Toolkit::execute`. `Promise.all` fan-out gave `3,30`; `detach:true` returned immediately, `Poll` returned the detached output.
3. verify: PASS. `after_round` with `final==true` + `RoundInjection{inject}` continued the loop twice (3 turns, cap 3 enforced in the hook, final text "third attempt"). Resume: `ask(prompt, tk, "job-1")` stopped at maxTurns (status `incomplete`, limit `maxTurns`); stored history has 7 messages and 0 dangling tool calls (every tool call has its tool result); run 2 hit maxTurns again, run 3 finished ("finished").

## Gaps / notes (honest)

- No hard gap found for any of the three; everything used existing public API. Not run: Windows, real LLMs, streaming variants (`ask_stream`/`stream`), Anthropic/Gemini styles.
- Tool-list hiding is only possible per-request through `before_llm` (`LlmOverride.tools`); there is no static `ClientOptions` option to hide a tool from the model while keeping it callable via the toolkit (the hook runs every turn and filters by substring of the serialized schema). The hidden tool is still executable by the model if it guesses the name (not tested).
- `before_llm` hook errors are `String`, and hooks need `Box::pin(async move {...})` boilerplate; `LlmOverride` replaces whole message/tool vectors (no patch API).
- `define_tool` closures get no handle to the owning `Toolkit`; the REPL tool needed an `Arc<OnceLock<Arc<Toolkit>>>` set after construction to call `execute`.
- `Toolkit::execute` takes a `ToolContext` (used `ToolContext::default()`); an RPC call made from inside a script bypasses client `before_tool`/`after_tool` hooks and metrics (hooks only see the REPL call). Same shape as the Go spike; unconfirmed whether that is wanted.
- Resume after maxTurns leaves no dangling tool calls (the loop finishes the round's tool results before stopping), so no repair step was needed.
- `Poll` here waits for all detached scripts (like the Go spike); it is not a non-blocking poll with timeout.
- Build note: Cargo.toml carries an empty `[workspace]` so the spike is independent; `target/` and `Cargo.lock` are gitignored.

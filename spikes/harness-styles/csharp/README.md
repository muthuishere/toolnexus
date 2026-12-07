# harness-styles spike: C# port

Same three spikes as `../main.go`, written against the C# port's PUBLIC API only (`LlmClient`, `LlmClient.Hooks`, `Toolkit`, `NativeTool`, `IConversationStore`). No port source, SPEC.md or other spike was touched. The LLM is a scripted OpenAI-shaped mock on a local `HttpListener` (no network, key is `YOUR_KEY_HERE`). Builtins are disabled (`Toolkit.Options { Builtins = false }`).

Run: `cd spikes/harness-styles/csharp && dotnet run -- freehand|codemode|verify` (.NET 10, node on PATH for codemode).

## Output (exact, run 2026-12-07)

```
freehand:
default  request bytes per turn: [337 9337 18336 27333] status done
freehand request bytes per turn: [523 9523 18522 1153 10161] status done

codemode:
tool result: sum 3,30
tool result: script 2 detached
tool result: script 2: sum 3,30
tools visible to model: Poll,REPL
status done turns 4

verify:
verify-retry: status done turns 3 retries 2 text third attempt
resume run1: status incomplete limit maxTurns turns 3
stored msgs 7 dangling tool calls 0
resume run 2: status incomplete turns 3 text 
resume run 3: status done turns 1 text finished
```

## Results

1. **freehand: PASS.** After the model calls `history{prune:true}`, the `LlmClient.Hooks.BeforeLLM` hook rewrites old `tool` messages to `[pruned by model]`; the request drops 18522 -> 1153 bytes (the next turn grows again only by the new bash output). Default style grows linearly to 27333.
2. **codemode: PASS.** `REPL` spawns `node -e`, where `tools.<name>(args)` is a Proxy that prints `@@{id,name,args}` JSON lines; the host answers each via `Toolkit.ExecuteAsync` on stdin. `Promise.all` fan-out returned `sum 3,30`; `detach:true` returned immediately and `Poll` returned the output. `add` is removed from the model's schema through `LLMOverride.Tools` (visible tools: Poll, REPL), yet stays callable from the REPL through the toolkit.
3. **verify: PASS.**
   - verify-retry: `Hooks.AfterRound` returning `RoundInjection.Of(...)` on `Final` rounds, capped at 3, gave 3 turns, 2 retries, final text "third attempt".
   - resume: `maxTurns` stop gives status `incomplete`, limit `maxTurns`. The stored transcript for `job-1` has 7 messages and 0 dangling tool calls (every tool call has its result). Run 2 hit the limit again (3 more turns); run 3 finished ("finished").

## Gaps (via public API)

No blocking gap found. Everything needed exists: `BeforeLLM` with message and tool-list override, `AfterRound` with inject, `AskAsync(prompt, toolkit, id)`, `ConversationStore().GetAsync`.

Minor notes, not blockers:
- Hooks are synchronous (`Func<..., LLMOverride?>`, no Task, no CancellationToken), unlike Go's ctx-taking hooks. Async work in a hook must block.
- Messages and tool schemas are untyped (`List<object?>`, `Dictionary<string, object?>`); the tool-name filter in codemode is a JSON substring match on the OpenAI-shaped schema. A hook receiving a typed tool name would be cleaner. With Anthropic style the schema shape differs, so this filter is style-specific (not run).
- Native tool args arrive as `JsonElement` for numbers when they come from the model, and as whatever the caller passes through `ExecuteAsync`; the spike normalises both (`Norm`/`Num`).
- "Resume" works only because the same client and in-memory store live in one process; cross-process resume would need `FileConversationStore` (not run).
- Run 2 of resume making no progress (another full 3 turns, empty text) is the mock script's length (6 noop calls), not a port defect.
- Not run: Anthropic-style requests, streaming path, Windows (no Windows testing per repo policy).

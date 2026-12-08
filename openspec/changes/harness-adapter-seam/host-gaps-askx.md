# Host gaps from askx (accepted into scope, Go first)

A1. Harness gets ClientOverrides() (compaction off, stop-recovery off, suggested MaxTurns); the client merges them; host budgets (MaxTurns, MaxTokensBudget, MaxCost) always win. Never overwrite ClientOptions.
A2. Freehand's bash replaces the builtin bash and inherits its permission rules; option HideOtherBuiltins (true FreeHand = one tool) keeps MCP tools and skills.
A3. PromptMode append|prepend|replace (default append; replace only on explicit opt-in).
A4. Meter takes a host Cost func(usage) and prints n/a (not 0%) when cache-token or price fields are missing.
A5. Scenario: in-process streaming client under freehand still emits text deltas and tool events; prune and meter do not break streaming.
A6. Typed creation-time error when the configured shell is missing (like the runtime check).
A7. Registry listing (names + harnessApi) for doctor output; no harness == today's default loop.
A8. history calls and stubbed results carry call ids in AfterTool so hosts can audit what the model dropped.

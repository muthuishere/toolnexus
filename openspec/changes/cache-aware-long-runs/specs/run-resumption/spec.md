## ADDED Requirements

### Requirement: Resumable limit stop
A run that stops with status "incomplete" (maxTurns or budget) SHALL persist its history through ConversationStore and expose the conversation id on the result. Re-running with that id SHALL continue from the stored history. A limit stop SHALL never leave an assistant tool call without its tool result in stored history.

#### Scenario: Resume after maxTurns
- **WHEN** a run stops at maxTurns and is re-run with the same id
- **THEN** it continues from the stored history instead of restarting

#### Scenario: Atomic tool turn
- **WHEN** the limit is hit after the model requested tool calls
- **THEN** stored history contains either the full tool turn (call and results) or none of it

## ADDED Requirements

### Requirement: Harness interface
A harness SHALL be an object with Tools(base), Prompt(base), Hooks() and Close(). A client with no harness set MUST behave byte-identically to today.

#### Scenario: no harness
- **WHEN** a client is created without a harness
- **THEN** its tools, prompt and hooks equal the pre-change behaviour

#### Scenario: harness projects tools and prompt
- **WHEN** a client is created with a harness
- **THEN** the model sees Tools(base) and Prompt(base)

### Requirement: Hook chaining
`ChainHooks(a, b, ...)` SHALL compose BeforeLLM, BeforeTool, AfterTool and AfterRound in argument order. A harness SHALL never overwrite the host's hooks or system prompt.

#### Scenario: host hooks survive
- **WHEN** a host sets Hooks and a harness also has Hooks
- **THEN** both run, host first, and neither is dropped

### Requirement: Harness registry and API version
A harness SHALL register by name; an unknown name SHALL fail at client creation naming the missing harness. Core SHALL expose an integer harnessApi and refuse an adapter built for another value.

#### Scenario: unknown harness
- **WHEN** harness "nope" is requested
- **THEN** client creation fails with an error naming "nope"

### Requirement: Freehand adapter
Freehand SHALL be an embedded harness exposing bash and history(prune). Its bash tool MUST stop when the turn context is cancelled. It prints the one-time trusted-mode warning unless acknowledged and is never default.

#### Scenario: cancellation
- **WHEN** the turn is cancelled during a running bash command
- **THEN** the command is killed and the run ends

### Requirement: Codemode adapter
Codemode SHALL be an embedded harness exposing REPL and Poll over a CodeRuntime. With InnerHooks set, each inner ops call MUST pass BeforeTool/AfterTool and permission gating with the parent call id; with it unset they do not.

#### Scenario: inner hooks on
- **WHEN** InnerHooks is true and a script calls ops.read()
- **THEN** BeforeTool and AfterTool fire for read with the REPL call as parent

### Requirement: Harness test kit
Core SHALL ship harnesstest cases any adapter runs against itself: hooks chain, cancellation reaches tools, Close is idempotent.

#### Scenario: kit run
- **WHEN** an adapter runs harnesstest
- **THEN** it passes only if the three properties hold

### Requirement: Freehand over the host's client and toolkit
The freehand adapter SHALL accept the host's existing client (HTTP or in-process) and toolkit, and add bash and history to that toolkit; MCP tools and skills in the host toolkit MUST remain callable. The system prompt SHALL be appended to the host's, never replace it.

#### Scenario: host tools reachable
- **WHEN** freehand wraps a host toolkit that has an MCP tool and a skill
- **THEN** the model can call bash, history, the MCP tool and the skill

#### Scenario: in-process client
- **WHEN** freehand wraps a client created for in-process use
- **THEN** a fake request yields a tool call and a final answer through the same loop

### Requirement: Policy-gated bash
bash SHALL be a normal registered tool so permission rules, BeforeTool, AfterTool and turn cancellation apply to it. AcknowledgeTrusted only silences the warning; it MUST NOT bypass the gate unless the host opts out explicitly.

#### Scenario: deny rule
- **WHEN** a deny rule matches a bash command
- **THEN** the command does not run and BeforeTool saw the call

### Requirement: Id-based prune
history SHALL accept call ids to stub chosen tool results and leave the rest intact. Prunes MUST be batched so the prompt prefix changes at most once per configured number of turns.

#### Scenario: selective stub
- **WHEN** history is called with ids [call_12]
- **THEN** only that result becomes a stub

### Requirement: Meter and shell
Freehand SHALL optionally inject one line per turn with context used, cache-hit share and cost, built from the llm metric event. The shell command SHALL be configurable (default bash -lc; a Windows shell may be set, unverified on Windows).

#### Scenario: meter line
- **WHEN** Meter is on
- **THEN** each turn's request carries one meter line derived from the previous turn's usage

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

## ADDED Requirements

### Requirement: CodeRuntime interface
A CodeRuntime SHALL open a session over a set of operations (name, schema, handler) and offer run, check, poll, cancel and close. Runtimes SHALL be selected by name: node, bun, auto (node then bun).

#### Scenario: select runtime
- **WHEN** runtime "bun" is configured and bun is installed
- **THEN** scripts execute under bun

### Requirement: Creation-time availability check
Creating a client with a code runtime SHALL resolve the engine and its version immediately and fail with a typed error naming the cause when it is missing or below the minimum.

#### Scenario: missing engine
- **WHEN** runtime "bun" is configured and bun is not on PATH
- **THEN** client creation fails before any script runs

### Requirement: Runtime protocol v1
Host and engine SHALL exchange JSON lines: create, session.open, run, check, poll, cancel, version, capabilities; engine to host: result, log, call, and host replies callResult. A call MUST carry the run id and session id and MAY carry waiting=true to pause the time limit. version MUST report protocol 1.

#### Scenario: attributed call
- **WHEN** a script calls ops.x()
- **THEN** the call message names the run and session that made it

#### Scenario: persistent session
- **WHEN** one run declares const a = 1 and the next reads a
- **THEN** the second run sees 1

### Requirement: Cancellation
Cancelling a run MUST stop that run without ending the session; cancelling the turn context MUST cancel its runs.

#### Scenario: cancel one run
- **WHEN** a detached run is cancelled by handle
- **THEN** it stops and the session accepts the next run

### Requirement: Pre-flight check
check SHALL report syntax errors and unknown ops names as file:line:col with a did-you-mean hint, and run nothing.

#### Scenario: unknown op
- **WHEN** a script references ops.raed
- **THEN** check reports it with a suggestion and no operation runs

### Requirement: Shared driver
node and bun SHALL run one embedded dependency-free driver; every port embeds byte-identical bytes, verified by a hash check.

#### Scenario: drift
- **WHEN** a port's embedded driver differs from the reference
- **THEN** CI fails

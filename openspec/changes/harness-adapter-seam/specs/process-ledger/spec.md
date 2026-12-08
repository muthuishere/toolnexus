## ADDED Requirements

### Requirement: Ledger entry per child
Before a runtime child runs its first script the host SHALL write a JSON file in the toolnexus state directory with pid, startedAt (UTC RFC 3339), procStart, hostPid, hostStartedAt, runtime, runtimeVersion, sessionId and lastSeenAt. The file MUST be written atomically and removed on clean close.

#### Scenario: lifecycle
- **WHEN** a session opens and then closes cleanly
- **THEN** the entry exists in between and is gone after

### Requirement: Child exits with its host
The driver SHALL exit when its stdin closes.

#### Scenario: host killed
- **WHEN** the host is killed with SIGKILL
- **THEN** the child exits

### Requirement: Stale sweep
Each port SHALL provide listProcs and reapStale(olderThan, dryRun). Candidates are entries whose host is dead or older than olderThan, never the current host's. Before killing, the sweeper MUST verify the live process's start time equals procStart; on mismatch it removes the entry and kills nothing. Kill is SIGTERM then SIGKILL after a grace period. Client creation SHALL run a quiet sweep.

#### Scenario: reused pid
- **WHEN** an entry's pid now belongs to a different process
- **THEN** nothing is killed and the entry is removed

#### Scenario: orphan
- **WHEN** a host died leaving its child running
- **THEN** reapStale finds and kills it

### Requirement: Identifiable processes
Each child SHALL carry an argv tag and TOOLNEXUS_PROC in its environment.

#### Scenario: ps
- **WHEN** a user lists processes
- **THEN** toolnexus children are recognisable by the tag

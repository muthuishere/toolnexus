## ADDED Requirements

### Requirement: Verify-and-retry
When a `verify` check is configured, the loop SHALL run it after the model stops without tool calls. On failure it SHALL append the failure output as a user turn and continue, at most `maxVerifyRetries` times (default 3); on success or cap exhaustion the run ends and the result records the verify outcome. With no `verify`, behaviour is unchanged.

#### Scenario: Check fails then passes
- **WHEN** the check fails once then passes
- **THEN** the failure output is sent as the next user turn and the run ends successfully

#### Scenario: Cap reached
- **WHEN** the check keeps failing
- **THEN** the run stops after maxVerifyRetries retries with a verify-failed status

#### Scenario: No check configured
- **WHEN** `verify` is absent
- **THEN** the run is byte-identical to before

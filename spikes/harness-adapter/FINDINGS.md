# Spike: shared code-runtime driver on node and bun

Run: `node spike.mjs node` and `node spike.mjs bun` (host is node; engine is the child). Tested: node 26.7.0, bun 1.4.3 (macOS arm64).

Result: 17/17 cases pass on both engines, identical.

Cases: version/protocol 1; persistent scope across runs (const/let/function/destructuring); async ops through call/callResult with run+session on every call; Promise.all, dotted and bracket op names; check (unknown op with did-you-mean, syntax error); run refuses unknown ops before anything executes; cancel (not catchable, session survives); timeout (session survives); child exits on stdin close; child exits when the host is SIGKILLed.

## Findings
1. One driver, no per-engine shim needed so far. AsyncFunction + with(Proxy) works on node and bun; node:vm was not needed, so no Bun-specific evaluation path is required yet.
2. A synchronous infinite loop cannot be interrupted in-process on either engine: the driver never replies. The host MUST own a watchdog that kills the child (ledger entry removed, session lost). Specified as a requirement.
3. Top-level persistence is done by a line-based source rewrite (const/let/var/function to scope assignment, ASI guard, last-expression value). It is regex-based and approximate: multi-line top-level declarations and exotic syntax can misbehave. The production driver should use a real tokenizer/parser (Bun.Transpiler on bun; a small scanner shared by both). Parity risk is on this part, not on the engines.
4. check is names plus syntax only; line/col for syntax errors is not extracted yet (engine error messages differ and carry no stable position).
5. EOF handling: both engines exit on stdin end/close, and the child died when its host was SIGKILLed within 1.2 s.
6. Not covered here: pause clock, poll/detach, Windows, minimum engine versions (only the two tested versions are known), memory limits.

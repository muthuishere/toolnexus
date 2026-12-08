## 8D. Runtime protocol v1 (code runtime)

A **code runtime** executes a model-written script against a set of host operations and keeps variables between scripts. node and bun run one shared, dependency-free driver (`conformance/code-runtime/driver.mjs`) that every port embeds byte-identically; CI hashes it. Behaviour is pinned by `conformance/code-runtime/cases/*.json`, replayed by `conformance/code-runtime/run.mjs <node|bun>`. Protocol version: **1**. node and bun are trusted-mode engines, not sandboxes.

### Transport

UTF-8 JSON, one message per line, on the child's stdin (host to engine) and stdout (engine to host). stderr is free text. The engine **exits when stdin closes** (the primary orphan defence). Host to engine requests: `{"id":<n|string>,"method":M,"params":{...}}`. The engine answers each with `{"id":...,"ok":true,"result":...}` or `{"id":...,"ok":false,"error":"..."}`. Engine-initiated messages carry no `id` of a request: `{"log":"text","run":R}` and `{"call":{...}}`. Host replies to a call with `{"callResult":{"id":C,"ok":true,"result":...}}` (or `"ok":false,"error":"..."`).

### Methods

| method | params | result |
|---|---|---|
| `version` | | `{protocol:1, driver, engine:"node"|"bun", engineVersion}` |
| `capabilities` | | `{protocol, methods[], features[], limits[], timeouts[]}`; features today: detach, poll, pause-clock, vars, reset, check, limits |
| `create` | `operations:[{name, schema?, waiting?}]`, `limits?` | `{operations:n}`; replaces the operation set |
| `session.open` / `session.close` | `session` | `{}` / `{closed}`; close cancels the session's runs |
| `session.vars` | `session` | `{vars:[{name,type,preview}]}` sorted by name; type is number, string, boolean, array, object, null, function or class; preview is at most 80 chars |
| `session.reset` | `session` | `{cleared:n}`; cancels runs and empties the scope |
| `run` | `session, run, src, input?, timeout_ms?, detach_ms?, limits?` | see below |
| `poll` | `handle, wait_ms?` | `{status, done, value?, error?, events:[...]}`; events are the log lines since the previous poll; `wait_ms` long-polls until done |
| `cancel` | `run` | `{cancelled:bool}` (false when unknown or already finished) |
| `check` | `src` | `{diagnostics:[{kind,line,col,message,hint?}]}`; runs nothing |

A `run` id is chosen by the host, must be unique among running runs, and doubles as the poll handle. Final run reply: `{id,status,ok,result|error,events}` with `status` one of done, error, cancelled, timeout, limit (plus `cancelled`, `timeout` or `limit` booleans or names). A syntax error or unknown operation fails the run before anything executes: `{ok:false,error:"check failed",diagnostics:[...]}`. If `detach_ms` is set and the run is still going after that many ms, the engine answers `{id,ok:true,detached:true,handle}` and the run continues; its outcome is read with `poll`. Finished runs stay pollable (last 256). Results must be JSON; `undefined` is `null`.

### Scripts and sessions

A script is an async function body. `ops.<name>(args)` (also `ops.a.b(args)`, `ops["a.b"](args)`, `call("a.b", args)`) calls a host operation and returns a promise; `print(...)` emits a log line; `input` is the run's input. Standard globals and timers are available. Top-level `const`/`let`/`var`, `function` and `class` declarations (including destructuring and multi-line forms) persist in the session scope and are visible to later runs; re-declaring is allowed. The value of the **last top-level statement, when it is an expression**, is the run's result (`return x` also works). Rules that are part of the contract: statements are found by a real scanner (strings, nested template literals, comments, regex literals, brackets), not by line; a newline ends a statement unless the previous token is an operator or the next begins with an operator, `.`, `,`, `?`, `:`, `else`, `catch`, `finally`; a line starting with `(`, `[` or a template literal begins a new statement (ASI guard). An `ops`/`call`/`print` call made by a function defined in an earlier run is attributed to the run that is executing it.

### Calls

`{"call":{"id":C,"run":R,"session":S,"name":"read","args":{...},"waiting"?:true}}`. Every call names the run and session that made it. `waiting` is true when the operation was declared `waiting:true` in `create`, or the script passed `{waiting:true}` as the second argument; while any waiting call of a run is outstanding that run's `timeout_ms` clock is **paused**, and it resumes with the remaining time when the last one returns. A failed `callResult` rejects the script's promise with that message (catchable).

### Stops

Cancel, timeout and limit stops are **uncatchable**: the engine never settles that run's pending promises and any later ops call from it never returns, so no `catch` or `finally` runs again; the session and its variables survive. Limits: `max_calls` (calls per run) and `max_events` (log lines per run), from `create.limits` or `run.limits`; exceeding one stops the run with `status:"limit"`. A **synchronous** infinite loop cannot be interrupted inside node or bun: the engine stays silent, so the host MUST keep its own watchdog and kill the child (session state is lost).

### check

Reports, without running anything, syntax errors and references to unknown operations (`ops.x`, `ops["x"]`, `call("x")`) as `line`/`col` (1-based) with `message`, and a `hint` (nearest operation by edit distance, at most 2) for unknown names. Lexer errors (unterminated string, template or comment, unbalanced bracket) are exact; other syntax errors are located at the start of the offending statement. `message` text differs between engines and is not part of the contract. Only names and syntax are checked, not argument schemas.

### Engines

Verified minimums: node 22.23.2 and 24.18.0, bun 1.3.14 (node 18 is the intended floor and not yet run). Hosts resolve the engine and version at client creation and fail with a typed error naming the cause when it is missing or too old. The driver is written to a state directory as `driver-<sha256>.mjs` and run by path so stdin stays the protocol channel.

# Code runtime conformance (protocol v1)

One dependency-free driver, `driver.mjs`, runs unchanged under node and bun and speaks the
code-runtime protocol v1 (JSON lines on stdin/stdout; see `SPEC-8D-runtime.md`). Every port
embeds these exact bytes and hashes them; `cases/*.json` are the language-neutral behaviour
contract, replayed against a chosen engine by `run.mjs`.

```sh
node conformance/code-runtime/run.mjs node      # engine = node
node conformance/code-runtime/run.mjs bun       # engine = bun (host stays node; or run it with bun)
node conformance/code-runtime/run.mjs node --case pause      # only cases whose name/file matches
node conformance/code-runtime/run.mjs node --driver ./other.mjs   # mutation checks, or a candidate driver
```

It prints `PASS`/`FAIL` per case and exits non-zero on any failure. Each case starts a fresh driver.

## Case format

```json
{ "name": "...", "ops": [{"name":"read"}, {"name":"ask","waiting":true}],
  "stubs": {"read": {"format":"content:{path}"}, "slow": {"delay_ms":1500,"result":"late"}},
  "sessions": ["s1"], "setup": true, "steps": [ ... ] }
```

Unless `"setup": false`, the runner first sends `create` (with `ops`, optional `limits`) and
`session.open` for each session. Host-call stubs answer every engine `call`:
`result`, `error`, `echo` (reply with the args; the default), `format` (`{key}` filled from args),
`delay_ms`.

Steps, played in order:

| step | meaning |
|---|---|
| `{"req":{"method","params"},"expect":{...}}` | send a request and match the reply (`timeout_ms` to wait longer) |
| `... "async":"label"` / `{"await":"label","expect":{...}}` | send now, collect the reply later |
| `... "expect_no_reply":true,"timeout_ms":N` | the driver must stay silent (synchronous loop case) |
| `{"sleep_ms":N}` | wait |
| `{"expect_calls_include":[..]}`, `expect_calls_exclude`, `expect_calls` | match the engine-to-host `call` messages seen so far |
| `{"expect_logs":[..]}`, `expect_logs_include`, `expect_logs_exclude` | match `log` lines seen so far |
| `{"stdin_close":true,"exit_within_ms":N}` | close stdin; the driver must exit |

`expect` is a subset match: an object matches when every listed key matches, arrays match
element-wise with equal length. Operators: `{"$any":1}`, `{"$absent":1}`, `{"$type":"string"}`,
`{"$re":"regex"}`. A case with `"kind":"orphan"` starts a host that spawns the driver, SIGKILLs the
host and requires the child to be gone (needs `orphan.mjs`).

## Verified engines

node 22.23.2 and 24.18.0, bun 1.3.14, macOS arm64: 42/42 on each. node 18 and 20 were NOT run (not
installed here); the driver uses only ES2022 syntax, `node:async_hooks` and Unicode property
escapes, which node 18 supports, so >= 18 is the claim to confirm in CI. Windows is unrun.

## Mutation check

A runner that cannot fail proves nothing. Breaking the driver on purpose must turn cases red:
catching a stopped run (cases 11 and 13), disabling the pause clock (25, 27), dropping nested
`${}` scanning (20), removing the ASI guard (32). Re-run with `--driver` to see them.

## Known limits (by design, in the spec)

- A synchronous infinite loop cannot be interrupted in either engine; the host owns a watchdog that kills the child.
- `typeof undeclaredName` throws ReferenceError (the session scope answers every identifier).
- `const`/`let` are mutable and re-declarable (REPL semantics); the last statement's value is returned only when it is an expression.
- `check` locates a syntax error at its statement (lexer errors are exact), not at the exact token.
- node and bun are not sandboxes.

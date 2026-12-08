# AGENTS.md

Guidance for any coding agent working in this repo (Claude Code, Codex, opencode, devin and others). `CLAUDE.md` has the product background and the release runbook; this file is the working guide for changing code and writing tests. Where they overlap, `SPEC.md` wins over both.

## Ground rules

- **Spec first, eight ports.** Behavior is defined in `SPEC.md` (and an OpenSpec change under `openspec/changes/`) before code. A behavior change lands in all eight ports (js, python, golang, java, csharp, elixir, clojure, rust) or the gap is written down as unchecked tasks and a GitHub issue. Never let parity drift silently.
- **Match the port.** Idiomatic code in each language, same behavior. Do not transliterate.
- **Touch only what the task needs.** Note unrelated problems as issues.
- **CHANGELOG.md** gets an entry under `## Unreleased` in the same PR for anything a user could notice. Say what is NOT done and where it is tracked.
- **Never release, tag or publish** unless the owner asked in this conversation. Never add `Co-authored-by:`. Conventional commits (`feat(go): ...`, `test(js): ...`, `docs: ...`).
- **Secrets are use-only.** Never write a real key into code, tests, examples, docs or output. Use `YOUR_KEY_HERE`-style fakes.

## Test commands (run the narrowest useful suite, per port, from its directory)

| Port | Command |
|---|---|
| js | `npm install && npm run build && npm test` |
| python | `pip install -e ".[test]" && python -m pytest -q` |
| golang | `go build ./... && go vet ./... && go test -race ./...` |
| java | `./gradlew test --no-daemon` |
| csharp | `dotnet build && dotnet test` |
| elixir | `mix deps.get && mix test`; coverage gate: `mix coveralls` (minimum 95%, CI measured 94.9% once when local said 95.0%, so keep a margin of at least 0.5 point) |
| clojure | `clojure -M -m toolnexus.test-main` (JVM, about 3 minutes); CI also runs cljgo via `clojure/all-modes-check.sh` |
| rust | `cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test && cargo test --no-default-features` |

CI runs all of these plus "Docs examples (eight ports)" (13 to 50 minutes; a slow job is not necessarily hung). Wait for every job before merging. Logs of a failed job are only available after the whole run completes (`gh run view <id> --job <job> --log-failed`, or `gh api repos/<owner>/<repo>/actions/jobs/<job>/logs` for a finished job).

## How to write tests

1. **Hermetic.** No network, no live model, no real credentials. Use fake models, stub HTTP servers and temp directories. Point any state directory at a temp path (`TOOLNEXUS_STATE_DIR`) so a test never touches the real process ledger.
2. **Shared fixtures are authoritative.** Behavior is checked against `examples/` (`mcp.json`, `skills/hello-world/`). Do not fork per-language copies. Where a contract is language-neutral, add a case file instead of a per-port assertion: the code runtime has `conformance/code-runtime/cases/*.json`, replayed by `conformance/code-runtime/run.mjs <node|bun>`, and every port replays them 42/42 on node and bun. Add a case there when you change the runtime protocol.
3. **The shared driver is byte-identical.** `conformance/code-runtime/driver.mjs` is embedded in every port. Change it in one place, copy it everywhere, and keep the sha256 test passing. Never edit a port's copy alone.
4. **Test the behavior a user sees**: with no harness set a client is byte-identical to a plain client (assert request bodies); a missing runtime or shell fails at client creation with a typed error; cancel and timeout stops are uncatchable; host hooks run first and host budgets win.
5. **A test that cannot fail is not a test.** Mutate the code or the driver once (for example disable the clock pause) and confirm a case goes red. Five fixtures in this repo were vacuous and found only by mutation.
6. **Tests that need node or bun** must skip cleanly when the engine is missing, and CI only guarantees node. Do not assume bun.
7. **Live tests** live behind the golang `live` build tag (`go test -tags live -run TestLive ./...`, needs `OPENROUTER_API_KEY`) and never run in normal CI.

## Portability traps that already failed CI

- **Linux vs macOS tools.** `ps` truncates long command lines when piped on Linux: use `ps -ww`. Do not use `/bin/echo`, `true` or other coreutils as a "broken program" fixture: GNU versions print a version for `--version` and parse as a real engine. Write your own tiny script in a temp dir instead.
- **Docs examples are compiled and run.** A new public field on an options struct breaks every documented literal that builds it (Rust `ClientOptions { ... }` broke this way). Update the snippet under `site/tests/snippets/<lang>/` and the matching docs page together, and run the docs example check.
- **cljgo is stricter than the JVM.** No destructuring in macro parameter lists: take one binding argument and destructure inside. Run `clojure/all-modes-check.sh` before pushing Clojure changes.
- **Docs and install coordinates.** After a version bump run `.claude/skills/release/scripts/check-release-readiness.sh <version>`; it checks the docs install lines too.
- **Windows is not tested** in normal work (owner decision); say "unrun" rather than claiming it works.

## Examples and docs

- Every example in a README or docs page must be run, and its real output recorded. No unsupported claims; a number needs a source and a method.
- Public terms: *harness* (pluggable style seam), *Freehand* (bash plus history), *CodeMode* (`REPL` and `Poll`, scripts use `ops.x` and `print`; the legacy stand-alone client used `tools.x` and `log`), *code runtime* (node or bun child, protocol v1), *process ledger*. Vendor names belong in examples only, not in public API.
- Benchmarks are a separate measured task: commit the program, raw results and versions, and state what was not measured.

## Working with agents and worktrees

- Use `klark worktree create` for a separate worktree; spawned agents work inside that path only.
- Give each agent a brief with its directory, the commands to run, and "do not commit, tag or push" unless told otherwise. Read each agent's report for gaps; do not trust a green summary without checking the suite output.
- Large files may be returned as compressed previews by tooling. Never write back text you read through a preview; edit with a script or a patch instead.

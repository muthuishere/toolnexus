# Harness styles benchmark (standard tools vs freehand vs codemode)

A measured, hermetic comparison. A scripted mock model drives each style through the same tasks; the benchmark records
every request the client sends. Nothing here uses a network or a real model.

- Code: `golang/examples/harnessbench/main.go` (the scripted trajectories are in that file, verbatim)
- Raw data: `results.json` (per request: body bytes, system prompt chars, tool-definition bytes, tools sent, tokens)
- Request bodies: `bodies.tar.gz` (the exact JSON the client sent, 196 requests)
- Rendered: `results.md`, and the site page `site/src/content/docs/harness-styles/benchmark.mdx`, both produced by `render.mjs`
- Tokens: `tokens.py`, tiktoken `o200k_base` over the saved bodies

## Versions and environment

Recorded in `results.json` (go, os, arch, node, bun, tokenizer). toolnexus Go module unreleased, after 0.32.0, branch
`freehand-rework` (the reworked freehand: one tool, editable transcript, meter). The numbers are for the Go port only. Code runtime used by codemode: node (auto picks node first).

## Scenarios

- **S1 prefix:** the first request only, for five toolkits (default builtins only; 10 and 30 custom tools with builtins off; the same with builtins on), under standard, freehand (default: one `bash` tool, other tools reached through `tn-tool`), and codemode.
- **S2 fan-out:** fetch 5, 20 or 50 independent tickets and count them by status. Standard in one turn (all calls batched), standard one call per turn, freehand `KeepTools` (the 0.32 surface) with the batched plan, freehand default as one `bash` loop over `tn-tool call` (`freehand-bash-loop`), codemode with one `Promise.all` script.
- **S3 chain:** follow 8 dependent `next:` pointers through 6,308-byte files. Standard `read`; freehand default `bash cat` with no context edit (`freehand-no-prune`); `freehand-edit-once` and `freehand-edit-rolling`, where the model edits `transcript.json` once at turn 5 or every turn; the prune variants, which now run with `KeepHistoryTool` (one prune of four results at turn 5 with `PruneEveryTurns` 1 and the default 4, and a rolling prune); codemode as one loop script and as one REPL per file.

## Method

1. A mock OpenAI-compatible server (`httptest`) replies from a per-variant script, so turn counts are scripted.
2. Each style is the real adapter over the real client: `CreateClient`, `freehand.Attach`, `codemode.New` plus `WithHarness`. Host prompt: one fixed sentence. Tool call ids are fixed (`call_<request>_<index>`).
3. The server stores each raw request body and measures: body bytes, system prompt chars, tool-definition bytes, message bytes, tools sent.
4. A variant counts only if the run ended `done` with the correct answer (`verified` in results.json). Every variant did.
5. Tokens are counted offline on the saved bodies with tiktoken (version and encoding in results.json). It is a proxy: a provider's tokenizer differs.
6. Determinism: the freehand meter line carries elapsed time, so a byte or two can differ between two runs. Totals can move by a few bytes; the ordering of the variants does not.

## Reproduce

```bash
cd golang
go run ./examples/harnessbench -out ../docs/benchmarks/harness-styles    # needs node or bun on PATH; writes results.json and bodies/
cd ../docs/benchmarks/harness-styles
uv run --with tiktoken python tokens.py                                  # adds token counts to results.json
node render.mjs                                                          # rewrites results.md and the site page
tar czf bodies.tar.gz bodies && rm -rf bodies                            # as committed
```

`tokens.py` reads `bodies/`: extract `bodies.tar.gz` first when re-counting committed data.

## What the numbers show

First request: freehand sends one tool, so it is about 2.2 to 2.4 KB (575 to 618 tokens) whatever the toolkit; standard grows to 18.5 KB with 30 custom tools and the builtins. Fan-out: freehand is worse than standard for a small fan-out (+89% bytes at 5 tickets, +8% at 20) and better only at 50 (-13%); codemode is flat at about 3.7 KB. Chain: a freehand run that edits `transcript.json` every turn sends 98,960 B against 288,021 B for standard (-66%); codemode in one script sends 6,246 B. The edits are scripted, so this is an upper bound on what a model achieves.

## What is not measured

Real model behaviour (batching, script correctness, whether and how correctly it edits `transcript.json`, which ids it drops, how many turns it spends on `tn-tool list` and `help`), provider tokens and billing, latency and cost, prompt-cache
effects of pruning, other language ports (the other seven are being brought to the new freehand), bun (installed, not used), Windows. Findings and caveats are on the site page.

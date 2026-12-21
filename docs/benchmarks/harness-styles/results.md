# Harness styles benchmark: results

Generated from results.json by render.mjs. Method and caveats: README.md.

## Environment

- toolnexus Go module: unreleased, after 0.32.0 (branch freehand-rework)
- go1.27.4 on darwin/arm64
- code runtime used by codemode: node v24.18.0 (bun 1.4.5 was installed and not used)
- tokenizer: tiktoken 0.14.0, encoding o200k_base, applied to the raw JSON request body

## S1 First-request size (no tool is called)

Total request body, bytes / tokens.

| toolkit | standard | freehand (default, one tool) | codemode |
|---|---|---|---|
| default builtins only (10 tools) | 5,439 B / 1,172 tok | 2,221 B / 575 tok | 2,738 B / 653 tok |
| 10 custom tools, builtins off | 4,543 B / 1,025 tok | 2,380 B / 617 tok | 2,619 B / 661 tok |
| 30 custom tools, builtins off | 13,243 B / 2,985 tok | 2,382 B / 618 tok | 4,999 B / 1,341 tok |
| 10 custom + 10 builtins | 9,789 B / 2,152 tok | 2,382 B / 618 tok | 3,928 B / 993 tok |
| 30 custom + 10 builtins | 18,489 B / 4,112 tok | 2,382 B / 618 tok | 6,308 B / 1,673 tok |

Breakdown of the same first request:

| toolkit | style | system prompt (chars) | tool definitions (B) | tools sent |
|---|---|---|---|---|
| default builtins only (10 tools) | standard | 68 | 5,247 | 10 |
| default builtins only (10 tools) | freehand | 1,286 | 545 | 1 |
| default builtins only (10 tools) | codemode | 1,868 | 708 | 2 |
| 30 custom tools, builtins off | standard | 68 | 13,051 | 30 |
| 30 custom tools, builtins off | freehand | 1,287 | 545 | 1 |
| 30 custom tools, builtins off | codemode | 4,111 | 708 | 2 |

## S2 Fan-out

**S2 Fan-out: fetch 5 independent tickets and count them by status**

| variant | what it does | requests | total bytes | total tokens | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | plain client, all calls in one turn | 2 | 3,804 | 960 | 3,294 | yes |
| standard-sequential | plain client, one call per turn | 6 | 11,991 | 3,023 | 3,490 | yes |
| freehand-keeptools-parallel | freehand with KeepTools (the 0.32 surface), all calls in one turn | 2 | 5,912 | 1,404 | 4,348 | yes |
| freehand-bash-loop | freehand default: one bash command loops over tn-tool call | 2 | 7,189 | 1,856 | 4,742 | yes |
| codemode | codemode: one script with Promise.all | 2 | 3,706 | 905 | 2,131 | yes |

**S2 Fan-out: fetch 20 independent tickets and count them by status**

| variant | what it does | requests | total bytes | total tokens | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | plain client, all calls in one turn | 2 | 12,041 | 3,078 | 11,531 | yes |
| standard-sequential | plain client, one call per turn | 21 | 136,021 | 34,709 | 12,462 | yes |
| freehand-keeptools-parallel | freehand with KeepTools (the 0.32 surface), all calls in one turn | 2 | 14,149 | 3,522 | 12,585 | yes |
| freehand-bash-loop | freehand default: one bash command loops over tn-tool call | 2 | 13,065 | 3,254 | 10,618 | yes |
| codemode | codemode: one script with Promise.all | 2 | 3,707 | 905 | 2,132 | yes |

**S2 Fan-out: fetch 50 independent tickets and count them by status**

| variant | what it does | requests | total bytes | total tokens | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | plain client, all calls in one turn | 2 | 28,541 | 7,314 | 28,031 | yes |
| standard-sequential | plain client, one call per turn | 51 | 788,362 | 201,491 | 30,432 | yes |
| freehand-keeptools-parallel | freehand with KeepTools (the 0.32 surface), all calls in one turn | 2 | 30,649 | 7,758 | 29,085 | yes |
| freehand-bash-loop | freehand default: one bash command loops over tn-tool call | 2 | 24,823 | 6,048 | 22,377 | yes |
| codemode | codemode: one script with Promise.all | 2 | 3,711 | 905 | 2,136 | yes |

## S3 Dependent chain

S3 Dependent chain: follow 8 'next:' pointers through ~6308-byte files, then report the final code

| variant | what it does | requests | total bytes | total tokens | largest request (B) | largest request (tok) | correct |
|---|---|---|---|---|---|---|---|
| standard-read | plain client, builtin read | 9 | 288,021 | 110,586 | 58,449 | 23,374 | yes |
| freehand-no-prune | freehand default, bash cat, never edits the context | 9 | 259,266 | 105,618 | 55,346 | 22,874 | yes |
| freehand-edit-once | freehand default, edits transcript.json once (turn 5) to drop the 4 chunks read | 9 | 159,773 | 63,121 | 30,474 | 12,251 | yes |
| freehand-edit-rolling | freehand default, edits transcript.json every turn to drop chunks already read | 9 | 98,960 | 36,122 | 15,271 | 5,500 | yes |
| freehand-prune-once-every1 | KeepHistoryTool, drops 4 results at turn 5, PruneEveryTurns=1 | 9 | 163,436 | 63,761 | 30,656 | 12,251 | yes |
| freehand-prune-once-default | KeepHistoryTool, drops 4 results at turn 5, default PruneEveryTurns (4) | 9 | 163,436 | 63,761 | 30,656 | 12,251 | yes |
| freehand-prune-rolling | KeepHistoryTool, drops every older result each turn, PruneEveryTurns=1 | 9 | 135,252 | 51,447 | 19,058 | 7,227 | yes |
| codemode-loop | codemode, one script follows the whole chain | 2 | 6,246 | 1,545 | 3,383 | 861 | yes |
| codemode-stepwise | codemode, one REPL call per file, one printed line each | 9 | 41,064 | 11,123 | 6,260 | 1,787 | yes |

Request body bytes at each turn:

| turn | standard-read | freehand-no-prune | freehand-edit-once | freehand-edit-rolling | freehand-prune-once-every1 | freehand-prune-once-default | freehand-prune-rolling | codemode-loop | codemode-stepwise |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 5,564 | 2,277 | 2,276 | 2,277 | 2,863 | 2,863 | 2,863 | 2,863 | 2,863 |
| 2 | 12,176 | 8,912 | 8,911 | 8,912 | 9,498 | 9,498 | 9,498 | 3,383 | 3,288 |
| 3 | 18,787 | 15,546 | 15,545 | 9,817 | 16,132 | 16,132 | 16,132 | - | 3,713 |
| 4 | 25,391 | 22,173 | 22,172 | 10,716 | 22,759 | 22,759 | 16,578 | - | 4,138 |
| 5 | 31,997 | 28,802 | 28,801 | 11,626 | 29,388 | 29,388 | 17,040 | - | 4,563 |
| 6 | 38,608 | 35,436 | 10,564 | 12,539 | 10,746 | 10,746 | 17,527 | - | 4,988 |
| 7 | 45,219 | 42,070 | 17,198 | 13,447 | 17,380 | 17,380 | 18,025 | - | 5,413 |
| 8 | 51,830 | 48,704 | 23,832 | 14,355 | 24,014 | 24,014 | 18,531 | - | 5,838 |
| 9 | 58,449 | 55,346 | 30,474 | 15,271 | 30,656 | 30,656 | 19,058 | - | 6,260 |

## What the numbers say

- **First request (S1): freehand is the smallest and does not grow with the toolkit.** With the ten default builtins, the first request is 5,439 B for standard, 2,221 B for freehand and 2,738 B for codemode. With 30 custom tools and the builtins on, standard is 18,489 B, codemode 6,308 B and freehand 2,382 B (618 tok): it sends one tool, a fixed prompt and a short tools line, however many tools the host has. The price is not in this number: the model must run `tn-tool list` and `tn-tool help` before it can call a tool it has not seen. Those extra turns are not counted here, because the scripted model already knows the names.
- **Fan-out (S2): freehand is worse for a small fan-out.** For 5 tickets, standard in one turn sends 3,804 B and freehand 7,189 B (+89.0%). At 20 it is 12,041 B against 13,065 B (+8.5%). Only at 50 does it come out ahead: 28,541 B against 24,823 B (-13.0%). The cause is the fixed freehand system prompt (about 1.3 KB, against 68 B for standard), which is sent in both requests; the loop output and the meter note then add to the second request. A model that does not batch is far worse on standard: 51 requests and 788,362 B at N=50.
- **Fan-out: codemode wins.** One script with `Promise.all` is 3,706 B at N=5 and 3,711 B at N=50. It stays flat because the model sees one printed line, not N results. That is -87.0% against standard in one turn at N=50.
- **Dependent chain (S3): freehand helps only when the model edits its context.** A freehand run that never edits the context sends 259,266 B, -10.0% against standard read (288,021 B): a small gain. One edit of `transcript.json` at turn 5 (drop the four chunks read) brings it to 159,773 B (-44.5% against standard). Editing every turn brings it to 98,960 B (-65.6%) and 36,122 tokens against 110,586. The largest request falls from 58,449 B to 15,271 B.
- **Editing the file beats the history tool in this run.** With `KeepHistoryTool` and a drop every turn the total is 135,252 B, against 98,960 B for the rolling file edit. A dropped result leaves a stub; an edit can remove the whole item. The history tool is the safer opt-in for weaker models, at a higher request size.
- **Dependent chain: codemode is still far ahead.** One script that follows the whole chain is 2 requests and 6,246 B (-97.8% against standard, -93.7% against the rolling freehand edit). One REPL call per file is 9 requests and 41,064 B (-85.7%). The condition is a script that is right on the first try.
- **What this adds up to.** Freehand is a small first request and a way to keep a long run small if the model manages its own context. It is not the cheapest way to do many independent calls (codemode is) and it is a loss on a small fan-out. All edits in S3 are scripted: the benchmark does not show that a model makes them correctly.

## What is not measured

- Real models. Every trajectory is a script written in `golang/examples/harnessbench/main.go`. The number of turns, whether independent calls are batched, whether a model edits `transcript.json` correctly, which ids it drops, and whether a model writes a correct script are all outside this benchmark.
- Tool discovery. The scripted freehand model already knows the tool names. A real model spends turns on `tn-tool list` and `tn-tool help`.
- Provider tokens. Token columns use tiktoken o200k_base on the raw request JSON, a proxy for comparing styles with each other. A provider counts differently and bills cached input differently.
- Latency and cost. The mock answers instantly. Startup of the node child, script run time and provider latency are not in these numbers. The meter line carries the elapsed time, so a byte or two can differ between two runs.
- Prompt caching. Editing the context rewrites earlier messages, which changes the cached prefix on providers that cache. Not measured.
- Quality of the answer on a real task. The only check here is that the scripted run reached the correct answer (the "correct" column).
- Other ports. Go only. The other seven ports are being brought to the new freehand and have not been benchmarked.
- bun. Installed (1.4.5) but the runs used node.

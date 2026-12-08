# Harness styles benchmark: results

Generated from results.json by render.mjs. Method and caveats: README.md.

## Environment

- toolnexus Go module at 0.32.0 (branch docs/0.32-guide-benchmarks, base commit ee7d3fe1)
- go1.27.4 on darwin/arm64
- code runtime used by codemode: node v24.18.0 (bun 1.4.5 was installed and not used)
- tokenizer: tiktoken 0.14.0, encoding o200k_base, applied to the raw JSON request body

## S1 First-request size (no tool is called)

Total request body, bytes / tokens.

| toolkit | standard | freehand (default) | freehand (HideOtherBuiltins) | codemode |
|---|---|---|---|---|
| default builtins only (10 tools) | 5,439 B / 1,172 tok | 5,918 B / 1,275 tok | 1,266 B / 274 tok | 2,738 B / 653 tok |
| 10 custom tools, builtins off | 4,543 B / 1,025 tok | 5,597 B / 1,247 tok | 5,616 B / 1,254 tok | 2,619 B / 661 tok |
| 30 custom tools, builtins off | 13,243 B / 2,985 tok | 14,297 B / 3,207 tok | 14,316 B / 3,214 tok | 4,999 B / 1,341 tok |
| 10 custom + 10 builtins | 9,789 B / 2,152 tok | 10,268 B / 2,255 tok | 5,616 B / 1,254 tok | 3,928 B / 993 tok |
| 30 custom + 10 builtins | 18,489 B / 4,112 tok | 18,968 B / 4,215 tok | 14,316 B / 3,214 tok | 6,308 B / 1,673 tok |

Breakdown of the same first request:

| toolkit | style | system prompt (chars) | tool definitions (B) | tools sent |
|---|---|---|---|---|
| default builtins only (10 tools) | standard | 68 | 5,247 | 10 |
| default builtins only (10 tools) | freehand | 397 | 5,395 | 11 |
| default builtins only (10 tools) | freehand-hide | 416 | 724 | 2 |
| default builtins only (10 tools) | codemode | 1,868 | 708 | 2 |
| 30 custom tools, builtins off | standard | 68 | 13,051 | 30 |
| 30 custom tools, builtins off | freehand | 397 | 13,774 | 32 |
| 30 custom tools, builtins off | freehand-hide | 416 | 13,774 | 32 |
| 30 custom tools, builtins off | codemode | 4,111 | 708 | 2 |

## S2 Fan-out

**S2 Fan-out: fetch 5 independent tickets and count them by status**

| variant | requests | total bytes | total tokens | largest request (B) | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | 2 | 3,804 | 960 | 3,294 | 3,294 | yes |
| standard-sequential | 6 | 11,991 | 3,023 | 3,490 | 3,490 | yes |
| freehand-parallel | 2 | 5,912 | 1,404 | 4,348 | 4,348 | yes |
| codemode | 2 | 3,706 | 905 | 2,131 | 2,131 | yes |

**S2 Fan-out: fetch 20 independent tickets and count them by status**

| variant | requests | total bytes | total tokens | largest request (B) | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | 2 | 12,041 | 3,078 | 11,531 | 11,531 | yes |
| standard-sequential | 21 | 136,021 | 34,709 | 12,462 | 12,462 | yes |
| freehand-parallel | 2 | 14,149 | 3,522 | 12,585 | 12,585 | yes |
| codemode | 2 | 3,707 | 905 | 2,132 | 2,132 | yes |

**S2 Fan-out: fetch 50 independent tickets and count them by status**

| variant | requests | total bytes | total tokens | largest request (B) | last request (B) | correct |
|---|---|---|---|---|---|---|
| standard-parallel | 2 | 28,541 | 7,314 | 28,031 | 28,031 | yes |
| standard-sequential | 51 | 788,362 | 201,491 | 30,432 | 30,432 | yes |
| freehand-parallel | 2 | 30,649 | 7,758 | 29,085 | 29,085 | yes |
| codemode | 2 | 3,711 | 905 | 2,136 | 2,136 | yes |

## S3 Dependent chain

S3 Dependent chain: follow 8 'next:' pointers through ~6308-byte files, then report the final code

| variant | requests | total bytes | total tokens | largest request (B) | largest request (tok) | correct |
|---|---|---|---|---|---|---|
| standard-read | 9 | 288,021 | 110,586 | 58,449 | 23,374 | yes |
| freehand-no-prune | 9 | 292,584 | 111,549 | 58,984 | 23,485 | yes |
| freehand-prune-once-every1 | 9 | 191,736 | 68,741 | 33,772 | 12,783 | yes |
| freehand-prune-once-default | 9 | 191,736 | 68,741 | 33,772 | 12,783 | yes |
| freehand-prune-rolling | 9 | 163,632 | 56,487 | 22,206 | 7,783 | yes |
| codemode-loop | 2 | 6,246 | 1,545 | 3,383 | 861 | yes |
| codemode-stepwise | 9 | 41,064 | 11,123 | 6,260 | 1,787 | yes |

Request body bytes at each turn:

| turn | standard-read | freehand-no-prune | freehand-prune-once-every1 | freehand-prune-once-default | freehand-prune-rolling | codemode-loop | codemode-stepwise |
|---|---|---|---|---|---|---|---|
| 1 | 5,564 | 6,043 | 6,043 | 6,043 | 6,043 | 2,863 | 2,863 |
| 2 | 12,176 | 12,662 | 12,662 | 12,662 | 12,662 | 3,383 | 3,288 |
| 3 | 18,787 | 19,280 | 19,280 | 19,280 | 19,280 | - | 3,713 |
| 4 | 25,391 | 25,891 | 25,891 | 25,891 | 19,726 | - | 4,138 |
| 5 | 31,997 | 32,504 | 32,504 | 32,504 | 20,188 | - | 4,563 |
| 6 | 38,608 | 39,122 | 13,910 | 13,910 | 20,675 | - | 4,988 |
| 7 | 45,219 | 45,740 | 20,528 | 20,528 | 21,173 | - | 5,413 |
| 8 | 51,830 | 52,358 | 27,146 | 27,146 | 21,679 | - | 5,838 |
| 9 | 58,449 | 58,984 | 33,772 | 33,772 | 22,206 | - | 6,260 |

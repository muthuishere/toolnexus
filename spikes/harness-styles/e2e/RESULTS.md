Original: /Users/muthuishere/ctxoptimize/artifacts/7f009e3072397134.txt
Read specific lines: ctx-optimize read-lines /Users/muthuishere/ctxoptimize/artifacts/7f009e3072397134.txt --from 34 --to 35
1 | # Harness styles: statistical e2e results
2 | 
3 | 270 runs, token-estimated cost USD 2.76 (list price, cached tokens billed in full, so an upper bound). Pass = deterministic check on the files the run produced AND status done. Interval = Wilson 95%. Raw data: `RESULTS.json`; per-run records are in `out/*.jsonl`.
4 | 
5 | ## Per model x task x style
6 | 
7 | | model | task | style | n | pass | rate [Wilson 95%] | turns | tool calls | prompt tok | compl tok | cache-read tok | cost USD/run | USD/pass | s/run | incomplete | err |
8 | |---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
9 | | anthropic/claude-haiku-4.5 | errors | codemode | 10 | 10 | 100% [72-100] | 2.4 | 1.4 | 2558 | 549 | 0 | 0.0053 | 0.0053 | 4 | 0 | 0 |
10 | | anthropic/claude-haiku-4.5 | errors | freehand | 10 | 10 | 100% [72-100] | 4.2 | 3.2 | 5333 | 688 | 0 | 0.0088 | 0.0088 | 7 | 0 | 0 |
11 | | anthropic/claude-haiku-4.5 | errors | normal | 10 | 10 | 100% [72-100] | 4.2 | 6.8 | 9893 | 606 | 0 | 0.0129 | 0.0129 | 6 | 0 | 0 |
12 | | anthropic/claude-haiku-4.5 | parallel | codemode | 10 | 10 | 100% [72-100] | 2.0 | 1.0 | 2159 | 548 | 0 | 0.0049 | 0.0049 | 4 | 0 | 0 |
13 | | anthropic/claude-haiku-4.5 | parallel | freehand | 10 | 10 | 100% [72-100] | 4.4 | 3.4 | 5921 | 604 | 0 | 0.0089 | 0.0089 | 6 | 0 | 0 |
14 | | anthropic/claude-haiku-4.5 | parallel | normal | 10 | 10 | 100% [72-100] | 3.5 | 7.5 | 16096 | 627 | 0 | 0.0192 | 0.0192 | 6 | 0 | 0 |
15 | | anthropic/claude-haiku-4.5 | refactor | codemode | 10 | 8 | 80% [49-94] | 14.3 | 13.4 | 51985 | 4364 | 0 | 0.0738 | 0.0923 | 55 | 0 | 0 |
16 | | anthropic/claude-haiku-4.5 | refactor | freehand | 10 | 10 | 100% [72-100] | 14.0 | 13.1 | 43438 | 2156 | 0 | 0.0542 | 0.0542 | 21 | 0 | 0 |
17 | | anthropic/claude-haiku-4.5 | refactor | normal | 10 | 10 | 100% [72-100] | 8.9 | 24.8 | 40187 | 2556 | 0 | 0.0530 | 0.0530 | 17 | 0 | 0 |
18 | | openai/gpt-4.1-mini | errors | codemode | 10 | 4 | 40% [17-69] | 2.6 | 2.0 | 1230 | 410 | 102 | 0.0011 | 0.0029 | 9 | 0 | 0 |
19 | | openai/gpt-4.1-mini | errors | freehand | 10 | 10 | 100% [72-100] | 4.0 | 3.0 | 1382 | 209 | 0 | 0.0009 | 0.0009 | 7 | 0 | 0 |
20 | | openai/gpt-4.1-mini | errors | normal | 10 | 6 | 60% [31-83] | 4.1 | 7.1 | 4698 | 296 | 1190 | 0.0024 | 0.0039 | 8 | 0 | 0 |
21 | | openai/gpt-4.1-mini | parallel | codemode | 10 | 2 | 20% [6-51] | 3.1 | 3.3 | 2046 | 528 | 563 | 0.0017 | 0.0083 | 11 | 0 | 0 |
22 | | openai/gpt-4.1-mini | parallel | freehand | 10 | 9 | 90% [60-98] | 4.6 | 6.2 | 4640 | 362 | 1523 | 0.0024 | 0.0027 | 10 | 0 | 0 |
23 | | openai/gpt-4.1-mini | parallel | normal | 10 | 6 | 60% [31-83] | 3.0 | 7.0 | 9542 | 325 | 3904 | 0.0043 | 0.0072 | 9 | 0 | 0 |
24 | | openai/gpt-4.1-mini | refactor | codemode | 10 | 7 | 70% [40-89] | 3.1 | 2.6 | 2696 | 1003 | 870 | 0.0027 | 0.0038 | 20 | 0 | 0 |
25 | | openai/gpt-4.1-mini | refactor | freehand | 10 | 1 | 10% [2-40] | 6.1 | 8.0 | 3588 | 426 | 410 | 0.0021 | 0.0212 | 11 | 0 | 0 |
26 | | openai/gpt-4.1-mini | refactor | normal | 10 | 0 | 0% [0-28] | 3.8 | 11.2 | 5058 | 477 | 2086 | 0.0028 | - | 11 | 0 | 0 |
27 | | openai/gpt-4o-mini | errors | codemode | 10 | 5 | 50% [24-76] | 4.7 | 3.7 | 2856 | 560 | 384 | 0.0008 | 0.0015 | 11 | 0 | 0 |
28 | | openai/gpt-4o-mini | errors | freehand | 10 | 10 | 100% [72-100] | 5.1 | 8.5 | 2160 | 341 | 0 | 0.0005 | 0.0005 | 8 | 0 | 0 |
29 | | openai/gpt-4o-mini | errors | normal | 10 | 3 | 30% [11-60] | 4.4 | 10.5 | 4564 | 399 | 1357 | 0.0009 | 0.0031 | 9 | 0 | 0 |
30 | | openai/gpt-4o-mini | parallel | codemode | 10 | 3 | 30% [11-60] | 6.9 | 9.5 | 9051 | 1264 | 6336 | 0.0021 | 0.0071 | 21 | 1 | 0 |
31 | | openai/gpt-4o-mini | parallel | freehand | 10 | 2 | 20% [6-51] | 9.8 | 10.1 | 12452 | 731 | 7821 | 0.0023 | 0.0115 | 17 | 2 | 0 |
32 | | openai/gpt-4o-mini | parallel | normal | 10 | 4 | 40% [17-69] | 6.7 | 25.6 | 14416 | 789 | 10304 | 0.0026 | 0.0066 | 18 | 1 | 0 |
33 | | openai/gpt-4o-mini | refactor | codemode | 10 | 0 | 0% [0-28] | 5.1 | 4.2 | 6832 | 1429 | 5056 | 0.0019 | - | 21 | 0 | 0 |
...
36 | 
37 | ## Per model x style (all tasks pooled)
38 | 
39 | | model | task | style | n | pass | rate [Wilson 95%] | turns | tool calls | prompt tok | compl tok | cache-read tok | cost USD/run | USD/pass | s/run | incomplete | err |
40 | |---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
41 | | anthropic/claude-haiku-4.5 | all | codemode | 30 | 28 | 93% [79-98] | 6.2 | 5.3 | 18901 | 1820 | 0 | 0.0280 | 0.0300 | 21 | 0 | 0 |
42 | | anthropic/claude-haiku-4.5 | all | freehand | 30 | 30 | 100% [89-100] | 7.5 | 6.6 | 18231 | 1149 | 0 | 0.0240 | 0.0240 | 11 | 0 | 0 |
43 | | anthropic/claude-haiku-4.5 | all | normal | 30 | 30 | 100% [89-100] | 5.5 | 13.0 | 22058 | 1263 | 0 | 0.0284 | 0.0284 | 9 | 0 | 0 |
...
48 | | openai/gpt-4o-mini | all | freehand | 30 | 12 | 40% [25-58] | 9.2 | 14.4 | 10023 | 646 | 5884 | 0.0019 | 0.0047 | 16 | 5 | 0 |
49 | | openai/gpt-4o-mini | all | normal | 30 | 7 | 23% [12-41] | 4.7 | 14.3 | 7428 | 507 | 4275 | 0.0014 | 0.0061 | 11 | 1 | 0 |
50 | 
51 | ## Failure reasons (count by note)
52 | 
53 | | model | task | style | note | count |
54 | |---|---|---|---|---|
55 | | anthropic/claude-haiku-4.5 | refactor | codemode | 23 fetch_user left | 1 |
56 | | anthropic/claude-haiku-4.5 | refactor | codemode | collateral damage cache 7/7 pre 0/4 | 1 |
57 | | openai/gpt-4.1-mini | errors | codemode | answer does not name svc1.log | 1 |
58 | | openai/gpt-4.1-mini | errors | codemode | answer does not name svc3.log | 2 |
59 | | openai/gpt-4.1-mini | errors | codemode | answer does not name svc4.log | 2 |
60 | | openai/gpt-4.1-mini | errors | codemode | summary.json missing | 1 |
61 | | openai/gpt-4.1-mini | errors | normal | svc1.log: got 2 want 0 | 1 |
62 | | openai/gpt-4.1-mini | errors | normal | svc1.log: got 3 want 5 | 1 |
63 | | openai/gpt-4.1-mini | errors | normal | svc1.log: got 3 want 7 | 1 |
64 | | openai/gpt-4.1-mini | errors | normal | svc2.log: got 3 want 2 | 1 |
65 | | openai/gpt-4.1-mini | parallel | codemode | answer lacks sum 20749 | 1 |
66 | | openai/gpt-4.1-mini | parallel | codemode | answer lacks sum 24541 | 1 |
67 | | openai/gpt-4.1-mini | parallel | codemode | answer lacks sum 25612 | 1 |
68 | | openai/gpt-4.1-mini | parallel | codemode | answer lacks sum 36116 | 1 |
...
71 | | openai/gpt-4.1-mini | parallel | codemode | ports.json missing | 2 |
72 | | openai/gpt-4.1-mini | parallel | freehand | answer lacks sum 20749 | 1 |
73 | | openai/gpt-4.1-mini | parallel | normal | answer lacks sum 20749 | 1 |
74 | | openai/gpt-4.1-mini | parallel | normal | answer lacks sum 25612 | 1 |
75 | | openai/gpt-4.1-mini | parallel | normal | answer lacks sum 36559 | 1 |
...
78 | | openai/gpt-4.1-mini | refactor | codemode | collateral damage cache 11/12 pre 2/2 | 1 |
...
80 | | openai/gpt-4.1-mini | refactor | freehand | 14 fetch_user left | 1 |
...
87 | | openai/gpt-4.1-mini | refactor | normal | 1 fetch_user left | 1 |
...
91 | | openai/gpt-4.1-mini | refactor | normal | collateral damage cache 0/11 pre 0/5 | 1 |
92 | | openai/gpt-4.1-mini | refactor | normal | collateral damage cache 0/7 pre 0/4 | 1 |
93 | | openai/gpt-4.1-mini | refactor | normal | collateral damage cache 2/11 pre 2/5 | 1 |
94 | | openai/gpt-4o-mini | errors | codemode | answer does not name svc1.log | 1 |
95 | | openai/gpt-4o-mini | errors | codemode | answer does not name svc3.log | 2 |
96 | | openai/gpt-4o-mini | errors | codemode | answer does not name svc4.log | 1 |
97 | | openai/gpt-4o-mini | errors | codemode | summary.json missing | 1 |
98 | | openai/gpt-4o-mini | errors | normal | status pending ; svc4.log: got 4 want 3 | 1 |
99 | | openai/gpt-4o-mini | errors | normal | svc0.log: got 0 want 5 | 1 |
100 | | openai/gpt-4o-mini | errors | normal | svc0.log: got 2 want 3 | 2 |
101 | | openai/gpt-4o-mini | errors | normal | svc1.log: got 0 want 7 | 1 |
102 | | openai/gpt-4o-mini | errors | normal | svc1.log: got 4 want 5 | 2 |
103 | | openai/gpt-4o-mini | parallel | codemode | answer lacks sum 37486 | 1 |
104 | | openai/gpt-4o-mini | parallel | codemode | answer lacks sum 39400 | 1 |
105 | | openai/gpt-4o-mini | parallel | codemode | node1.cfg: got 4365 want 7360 | 1 |
106 | | openai/gpt-4o-mini | parallel | codemode | node1.cfg: got 8607 want 3445 | 1 |
...
109 | | openai/gpt-4o-mini | parallel | codemode | status incomplete maxTurns; answer lacks sum 19937 | 1 |
110 | | openai/gpt-4o-mini | parallel | freehand | answer lacks sum 24541 | 1 |
...
114 | | openai/gpt-4o-mini | parallel | freehand | ports.json not JSON of ints | 2 |
115 | | openai/gpt-4o-mini | parallel | freehand | status incomplete maxTurns; ports.json not JSON of ints | 2 |
116 | | openai/gpt-4o-mini | parallel | normal | answer lacks sum 19937 | 1 |
...
120 | | openai/gpt-4o-mini | parallel | normal | node5.cfg: got 398 want 6069 | 1 |
121 | | openai/gpt-4o-mini | parallel | normal | status incomplete maxTurns; ports.json missing | 1 |
...
128 | | openai/gpt-4o-mini | refactor | codemode | collateral damage cache 0/11 pre 0/5 | 1 |
...
130 | | openai/gpt-4o-mini | refactor | freehand | collateral damage cache 0/11 pre 0/9 | 1 |
...
136 | | openai/gpt-4o-mini | refactor | freehand | status incomplete maxTurns; 13 fetch_user left | 1 |
137 | | openai/gpt-4o-mini | refactor | freehand | status incomplete maxTurns; load_user count 14 want 18 | 1 |
...
145 | | openai/gpt-4o-mini | refactor | normal | collateral damage cache 2/12 pre 0/5 | 1 |
146 | 
147 | <!-- NARRATIVE (hand-written, preserved by the report) -->

## How to read this, and where each style loses

Method. Per run a fresh temp dir is built from a seed (the same seed gives the same fixture for every style and model, so runs are paired), the client gets the task prompt, and a deterministic checker inspects the files left behind (plus the final message where the task asks a question). Status must be `done`; hitting the 20-turn cap counts as a failure. Three models on OpenRouter: openai/gpt-4o-mini, openai/gpt-4.1-mini, anthropic/claude-haiku-4.5 (the "stronger cheap" one; gpt-4.1-mini was added as the middle step). n = 10 per cell, so every interval is wide: only gaps whose Wilson intervals do not overlap are claims; everything else is a trend.

Tasks. `errors` count ERROR lines in 5 logs, write summary.json, name the max file. `refactor` rename `fetch_user` to `load_user` across 6 files in a tree without touching `fetch_user_cache` / `prefetch_user`, files must compile. `parallel` read `listen_port` from 6 config files (decoy commented line and `admin_port` in each), write ports.json, report the sum.

What the data supports.
- Model strength dominates style. Haiku scored 100% / 100% / 93% (normal / freehand / codemode, 30 runs each); gpt-4.1-mini 40% / 67% / 43%; gpt-4o-mini 23% / 40% / 27%. Haiku vs the two mini models is the only large, clearly separated effect.
- Freehand (one `bash` tool) was the best or tied-best style in 7 of 9 model x task cells and the cheapest per passing run on both gpt models (USD/pass 0.0027 vs 0.0079 normal for gpt-4.1-mini). Clear wins: errors on gpt-4o-mini 100% [72-100] vs normal 30% [11-60]; parallel on gpt-4.1-mini 90% [60-98] vs codemode 20% [6-51]. The mechanism is visible in the transcripts: with a shell the model uses `grep -c` / `sed` and gets exact counts, where the builtin-tools style makes weak models read files and count by eye (normal on errors: wrong counts such as "svc1.log: got 3 want 5").
- The normal style has the largest prompt cost on the strong model (haiku: 22k prompt tokens per run vs 18k freehand and 19k codemode, and about 13 tool calls vs 6.6 / 5.3) for the same accuracy. On `parallel` haiku normal costs USD 0.019/run vs 0.0089 freehand and 0.0049 codemode, at 100% each.

Where freehand loses.
- gpt-4o-mini on `parallel`: 20% [6-51], worse than normal (40%) and with 2 of 10 runs hitting the turn cap; across all tasks 5 of 30 freehand runs were incomplete for this model (it loops on shell commands).
- `refactor` on the mini models: global `sed -i 's/fetch_user/load_user/g'` is the natural shell move and it clobbers `fetch_user_cache` and `prefetch_user`; gpt-4.1-mini 1/10, gpt-4o-mini 0/10. A shell gives the model more power to be confidently wrong. Haiku used targeted edits and passed 10/10.
- Freehand turns the run into trusted code execution (see `TESTPLAN.md`); none of the accuracy numbers above include that risk.

Where codemode loses.
- Weak models write a script, never print the result, then answer from imagination. Typical failure on `errors` / `parallel`: the final message says "the counts have been written" without naming the file, or reports a sum that is not the sum (gpt-4.1-mini parallel: 20%, errors: 40%; gpt-4o-mini errors 50%, parallel 30%, refactor 0%). The task needs a second turn to read the script output, and cheap models skip it. Codemode "wins" on turns (2.9 vs 4.9 for gpt-4.1-mini) only because it stops early.
- Haiku on `refactor` was the costliest cell in the whole matrix: codemode 80% [49-94] at USD 0.074/run and 55 s/run (14 turns, 4.4k completion tokens) vs normal 100% at 0.053 and 17 s. When the work is many small edits, writing code to do them is not cheaper than doing them.
- Codemode is the slowest style on wall clock for every model (haiku 21 s/run vs 9-11 s; gpt-4.1-mini 14 s vs 9 s) in this implementation (Node start-up plus a JSON-RPC round trip per tool call), although it is also the cheapest per run where it succeeds (haiku errors and parallel: 1-1.4 tool calls, 4 s).
- Its inner tool calls bypass hooks and permission gating (documented trusted-mode warning); nothing here measures that.

Where normal loses. On gpt-4o-mini it scored 23% overall and won only `parallel` (40% vs 30% codemode, 20% freehand; intervals overlap), and on gpt-4.1-mini `refactor` it was 0/10 (collateral rename of the two look-alike identifiers). It also hit the 20-turn cap with 80+ tool calls in a smoke run on `errors` for gpt-4o-mini (reading files line by line).

LLM judge (jevx judge, hosted, 40 sampled runs, up to one passing and one failing per cell; `out/judge.json`). The judge sees the request, the final message and up to 8 action lines, not the files. It agreed with the deterministic check on 26 of 40 samples (65%). It accepted (accept + accept-with-changes >= 0.5) 13 of the 17 sampled failures, because a confident "all done, files updated" message looks correct without file access; mean accept probability 0.83 on passing runs vs 0.63 on failing runs, mean satisfaction score 2.58 vs 1.89 (0-4). It rejected one passing run. Conclusion: for these tasks the judge ranks quality weakly and cannot replace the file checks; it would need the output artefacts as context. Per style mean accept: normal 0.78, freehand 0.75, codemode 0.72, which is not a meaningful difference at this sample size.

Caveats and honest accounting.
- Spend. Counted runs total about USD 2.76 (token estimate at list price, cached tokens billed in full; upper bound). The first `refactor` pass was discarded (about USD 1.66) because my checker counted compiled `__pycache__/*.pyc` files, which embed identifiers, as source and falsely failed haiku runs that ran `py_compile`; it was fixed (only .py/.md are scanned) and all 90 refactor runs were redone. Real spend is therefore about USD 4.4 (plus the judge calls on the hosted jevx key, not metered here), above the USD 3 budget. The in-process guard only counted the final ledger, so it did not trip. The numbers shown are from the corrected checker for all three tasks; the old refactor records are kept in `out/old-refactor/` for transparency.
- Built against a snapshot of git HEAD (e0af480e), not the working tree: `golang/client.go` had uncommitted edits referencing missing verify code and did not compile. No port source was touched.
- The stronger model was chosen for price, not for being the strongest available. n=10 per cell. Haiku went through OpenRouter's OpenAI-compatible endpoint, which reports no cache tokens (cache-read 0 for it); OpenAI-family numbers include cached tokens inside the prompt count.
- The checker is strict by design (exact JSON, exact sum, no collateral renames). Some failures are the model being slightly off, not broken; the failure-reasons table above shows which.
- Tasks are small and each tool result is short, so the context-pruning claims of freehand were not stressed here. Fixtures were generated from the same seeds for every style, but model sampling is not seeded, so a rerun will move numbers within the intervals.
- Reproduce: `cd spikes/harness-styles && go build -o e2e/e2e.bin ./e2e`, then for each model/task `E2E_MODEL=<m> E2E_TASKS=<errors|refactor|parallel> E2E_N=10 E2E_OUT=e2e/out/<m>-<t>.jsonl E2E_LEDGER=e2e/out/ledger E2E_BUDGET=3 sec run OPENROUTER_API_KEY -- ./e2e/e2e.bin`, then `./e2e/e2e.bin report 'e2e/out/*.jsonl'` (regenerates the tables above, keeps this text).

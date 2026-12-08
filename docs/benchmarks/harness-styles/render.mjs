// Renders results.md (this directory) and the site benchmark page from results.json,
// so no number on either is typed by hand. Run: node render.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const here = path.dirname(fileURLToPath(import.meta.url));
const R = JSON.parse(fs.readFileSync(path.join(here, 'results.json'), 'utf8'));
const site = path.resolve(here, '../../../site/src/content/docs/harness-styles/benchmark.mdx');
const n = (x) => x.toLocaleString('en-US');
const pct = (a, b) => (((a - b) / b) * 100).toFixed(1);
const sc = (id) => R.scenarios.find((s) => s.id === id);
const vr = (s, id) => sc(s).variants.find((v) => v.id === id);
const cell = (v) => n(v.totalBytes) + ' B / ' + n(v.totalTokens) + ' tok';

// S1
const cfgs = ['builtins-only', '10-custom', '30-custom', '10-custom+builtins', '30-custom+builtins'];
const cfgLabel = { 'builtins-only': 'default builtins only (10 tools)', '10-custom': '10 custom tools, builtins off', '30-custom': '30 custom tools, builtins off',
  '10-custom+builtins': '10 custom + 10 builtins', '30-custom+builtins': '30 custom + 10 builtins' };
const styles = ['standard', 'freehand', 'freehand-hide', 'codemode'];
let s1 = '| toolkit | standard | freehand (default) | freehand (HideOtherBuiltins) | codemode |\n|---|---|---|---|---|\n';
for (const c of cfgs) s1 += '| ' + cfgLabel[c] + ' | ' + styles.map((st) => { const v = vr('prefix', c + '/' + st); return n(v.totalBytes) + ' B / ' + n(v.totalTokens) + ' tok'; }).join(' | ') + ' |\n';
let s1b = '| toolkit | style | system prompt (chars) | tool definitions (B) | tools sent |\n|---|---|---|---|---|\n';
for (const c of ['builtins-only', '30-custom']) for (const st of styles) { const r = vr('prefix', c + '/' + st).requests[0]; s1b += '| ' + cfgLabel[c] + ' | ' + st + ' | ' + n(r.systemBytes) + ' | ' + n(r.toolsBytes) + ' | ' + r.numTools + ' |\n'; }

// S2
let s2 = '';
for (const k of [5, 20, 50]) {
  const s = sc('fanout-' + k);
  s2 += '\n**' + s.title + '**\n\n| variant | requests | total bytes | total tokens | largest request (B) | last request (B) | correct |\n|---|---|---|---|---|---|---|\n';
  for (const v of s.variants) s2 += '| ' + v.id + ' | ' + v.numRequests + ' | ' + n(v.totalBytes) + ' | ' + n(v.totalTokens) + ' | ' + n(v.maxBytes) + ' | ' + n(v.lastBytes) + ' | ' + (v.verified ? 'yes' : 'NO') + ' |\n';
}
// S3
const ch = sc('chain');
let s3 = '| variant | requests | total bytes | total tokens | largest request (B) | largest request (tok) | correct |\n|---|---|---|---|---|---|---|\n';
for (const v of ch.variants) s3 += '| ' + v.id + ' | ' + v.numRequests + ' | ' + n(v.totalBytes) + ' | ' + n(v.totalTokens) + ' | ' + n(v.maxBytes) + ' | ' + n(v.maxTokens) + ' | ' + (v.verified ? 'yes' : 'NO') + ' |\n';
let s3series = '| turn | ' + ch.variants.map((v) => v.id).join(' | ') + ' |\n|---|' + ch.variants.map(() => '---').join('|') + '|\n';
for (let t = 1; t <= 9; t++) s3series += '| ' + t + ' | ' + ch.variants.map((v) => (v.requests[t - 1] ? n(v.requests[t - 1].bodyBytes) : '-')).join(' | ') + ' |\n';

const env = '- toolnexus Go module at 0.32.0 (branch ' + 'docs/0.32-guide-benchmarks' + ', base commit ee7d3fe1)\n- ' + R.go + ' on ' + R.os + '/' + R.arch + '\n- code runtime used by codemode: node ' + R.node + ' (bun ' + R.bun + ' was installed and not used)\n- tokenizer: ' + R.tokenizer.name + ' ' + R.tokenizer.version + ', encoding ' + R.tokenizer.encoding + ', applied to the ' + R.tokenizer.of;

// derived findings
const p30s = vr('prefix', '30-custom/standard').totalBytes, p30c = vr('prefix', '30-custom/codemode').totalBytes;
const pbs = vr('prefix', 'builtins-only/standard').totalBytes, pbc = vr('prefix', 'builtins-only/codemode').totalBytes, pbf = vr('prefix', 'builtins-only/freehand').totalBytes, pbh = vr('prefix', 'builtins-only/freehand-hide').totalBytes;
const f5s = vr('fanout-5', 'standard-parallel'), f5c = vr('fanout-5', 'codemode');
const f50s = vr('fanout-50', 'standard-parallel'), f50c = vr('fanout-50', 'codemode'), f50q = vr('fanout-50', 'standard-sequential'), f50f = vr('fanout-50', 'freehand-parallel');
const cs = vr('chain', 'standard-read'), cn = vr('chain', 'freehand-no-prune'), c1 = vr('chain', 'freehand-prune-once-every1'), cr = vr('chain', 'freehand-prune-rolling'), cl = vr('chain', 'codemode-loop'), cw = vr('chain', 'codemode-stepwise');

const findings = [
  '**Fixed prefix (S1).** With the ten default builtins and nothing else, the first request is ' + n(pbs) + ' B for standard, ' + n(pbf) + ' B for freehand (it adds ' + n(pbf - pbs) + ' B: a prompt paragraph plus the ' + `history` + ' tool), ' + n(pbh) + ' B for freehand with ' + `HideOtherBuiltins` + ' (one tool plus history), and ' + n(pbc) + ' B for codemode. With 30 custom tools and builtins off, standard is ' + n(p30s) + ' B and codemode ' + n(p30c) + ' B (' + pct(p30c, p30s) + '%). Codemode lists each tool as one line in the prompt (name and parameter names), so the saving is real and so is what it drops: parameter types and descriptions are not in that line.',
  '**Freehand does not shrink the prefix unless you hide builtins.** Default freehand is larger than standard in every row of S1 (it adds bash and history). Only ' + `HideOtherBuiltins` + ' removes tools, and only builtins: with 10 or 30 custom tools and builtins off it has nothing to hide, and its own prompt is the longer one (a few bytes more than default freehand in those rows).',
  '**Fan-out (S2): codemode is flat, standard grows with N.** For 5 tickets, standard in one turn sends ' + n(f5s.totalBytes) + ' B in total and codemode ' + n(f5c.totalBytes) + ' B: no meaningful gap. For 50 tickets standard in one turn sends ' + n(f50s.totalBytes) + ' B (last request ' + n(f50s.lastBytes) + ' B) and codemode ' + n(f50c.totalBytes) + ' B (last request ' + n(f50c.lastBytes) + ' B), because only the script and its one-line aggregate enter the transcript. Both take 2 requests. The same task one call per turn is ' + f50q.numRequests + ' requests and ' + n(f50q.totalBytes) + ' B: that is what a model that does not batch costs. Whether real models batch is not measured here.',
  '**Freehand adds a constant on top of standard for tool-only work** (' + n(f50f.totalBytes - f50s.totalBytes) + ' B over 2 requests at N=50, the extra tool definitions and prompt sent twice). Its value is elsewhere.',
  '**Dependent chain (S3): pruning is what freehand buys.** Freehand that never calls history sends ' + n(cn.totalBytes) + ' B in ' + cn.numRequests + ' requests, ' + pct(cn.totalBytes, cs.totalBytes) + '% more than standard read (' + n(cs.totalBytes) + ' B). Dropping the first four results on turn 5 cuts the total to ' + n(c1.totalBytes) + ' B (' + pct(c1.totalBytes, cn.totalBytes) + '% vs no pruning) and the largest request from ' + n(cn.maxBytes) + ' B to ' + n(c1.maxBytes) + ' B. Dropping every older result each turn gives ' + n(cr.totalBytes) + ' B (' + pct(cr.totalBytes, cn.totalBytes) + '%), largest request ' + n(cr.maxBytes) + ' B. The default ' + `PruneEveryTurns` + ' of 4 and 1 gave identical numbers in the once-at-turn-5 plan, because the drop was queued after the fourth call and applied on the next.',
  '**Dependent chain: codemode removes the intermediate output from the transcript.** One script that follows the whole chain is ' + cl.numRequests + ' requests and ' + n(cl.totalBytes) + ' B (' + pct(cl.totalBytes, cs.totalBytes) + '% vs standard). If the model instead writes one REPL call per file and prints one line each, it is ' + cw.numRequests + ' requests and ' + n(cw.totalBytes) + ' B (' + pct(cw.totalBytes, cs.totalBytes) + '%): still far below standard, because the file bodies never leave the script.',
];

const notMeasured = [
  'Real models. Every trajectory is a script written in ' + `golang/examples/harnessbench/main.go` + '. The number of turns, whether independent calls are batched, which ids a model passes to ' + `history` + ', and whether a model writes a correct script are all outside this benchmark.',
  'Provider tokens. Token columns use tiktoken ' + R.tokenizer.encoding + ' on the raw request JSON, a proxy for comparing styles with each other. A provider counts differently and bills cached input differently.',
  'Latency and cost. The mock answers instantly. Startup of the node child, script run time and provider latency are not in these numbers.',
  'Prompt caching. Pruning rewrites earlier messages, which changes the cached prefix on providers that cache. Not measured.',
  'Quality of the answer on a real task. The only check here is that the scripted run reached the correct answer (the "correct" column).',
  'Other ports. Go only. The seam, adapters and runtime exist in the other seven ports per the 0.32.0 changelog, but this benchmark was not run on them.',
  'bun. Installed (' + R.bun + ') but the runs used node.',
];

const results = '# Harness styles benchmark: results\n\nGenerated from results.json by render.mjs. Method and caveats: README.md.\n\n## Environment\n\n' + env + '\n\n## S1 First-request size (no tool is called)\n\nTotal request body, bytes / tokens.\n\n' + s1 + '\nBreakdown of the same first request:\n\n' + s1b + '\n## S2 Fan-out\n' + s2 + '\n## S3 Dependent chain\n\n' + ch.title + '\n\n' + s3 + '\nRequest body bytes at each turn:\n\n' + s3series;
fs.writeFileSync(path.join(here, 'results.md'), results);

const page = '---\ntitle: "Harness styles: measured request size, turns and tokens"\ndescription: "A mock-model benchmark of standard tools, freehand and codemode: first-request size, a fan-out, and a dependent chain, with method, versions and raw numbers."\n---\n\n' +
'This page is **measured**, not estimated, and it is narrow on purpose. A scripted mock model drives each style through the same three tasks, and the benchmark records every request the client sends. It tells you what each style does to **request size, number of turns and tokens**. It does not tell you how a real model behaves. Read [What is not measured](#what-is-not-measured) before you quote a number.\n\n' +
'Raw data, the request bodies, the method and the code are committed: ' + `docs/benchmarks/harness-styles/` + ' (' + `results.json` + ', ' + `results.md` + ', ' + `README.md` + ', ' + `bodies.tar.gz` + ') and ' + `golang/examples/harnessbench` + '. For when to pick which style, see the [decision guide](/toolnexus/harness-styles/guide/).\n\n' +
'## Environment\n\n' + env + '\n\n## Method in five lines\n\n1. A mock OpenAI-compatible server stands in for the model. Its replies come from a script per variant (a "scripted trajectory"), so the turn counts are what the script does.\n2. Each style is the real adapter: standard is the plain client, freehand is ' + `freehand.Attach` + ', codemode is ' + `codemode.New` + ' with ' + `client.WithHarness` + '. The host prompt is one fixed sentence.\n3. The server records the raw body of every request: size in bytes, split into system prompt, tool definitions and messages.\n4. Tokens are counted offline with tiktoken on the saved bodies.\n5. A run counts only if it reached the correct answer. All variants did. Running the benchmark twice produced byte-identical output.\n\n' +
'## S1 First-request size\n\nNo tool is called; one request, then a final answer. This is the fixed cost every turn of a run pays before any work happens.\n\n' + s1 + '\n' + s1b + '\n' +
'## S2 Fan-out: independent lookups\n\nThe task is to fetch N support tickets (each result about 400 bytes of JSON) and count them by status. Standard in one turn means the scripted model issues all N calls in a single assistant turn; one per turn is the case where it does not batch. The codemode variant is one script: ' + `Promise.all` + ' over ' + `ops.get_ticket` + ', then ' + `print` + ' of the counts.\n' + s2 + '\n' +
'## S3 Dependent chain with large intermediate output\n\n' + ch.title + '. Each step depends on the previous result, so the calls cannot be batched. Freehand reads with ' + `bash cat` + ' and standard uses the builtin ' + `read` + '.\n\n' + s3 + '\nRequest body bytes at each turn:\n\n' + s3series + '\nIn the prune variants the ' + `history` + ' call is issued in the same assistant turn as the next ' + `bash` + ' call, so it costs no extra request here. A model that calls it alone pays one more turn; that is not measured.\n\n' +
'## What the numbers say\n\n' + findings.map((f) => '- ' + f).join('\n') + '\n\n## What is not measured\n\n' + notMeasured.map((f) => '- ' + f).join('\n') + '\n\n## Reproduce\n\n' + '```bash\ncd golang\ngo run ./examples/harnessbench -out ../docs/benchmarks/harness-styles   # needs node or bun on PATH\ncd ../docs/benchmarks/harness-styles\nuv run --with tiktoken python tokens.py                                 # adds token counts\nnode render.mjs                                                         # rewrites results.md and this page\n```\n';
fs.writeFileSync(site, page);
console.log('rendered', Object.keys(R.scenarios).length, 'scenarios');

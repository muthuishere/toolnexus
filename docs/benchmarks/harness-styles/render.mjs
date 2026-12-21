// Renders results.md (this directory) and the site benchmark page from results.json,
// so no number on either is typed by hand. Run: node render.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const here = path.dirname(fileURLToPath(import.meta.url));
const R = JSON.parse(fs.readFileSync(path.join(here, 'results.json'), 'utf8'));
const site = path.resolve(here, '../../../site/src/content/docs/harness-styles/benchmark.mdx');
const md = (s) => s.replaceAll('§', String.fromCharCode(96));
const n = (x) => x.toLocaleString('en-US');
const pct = (a, b) => (((a - b) / b) * 100).toFixed(1);
const sc = (id) => R.scenarios.find((s) => s.id === id);
const vr = (s, id) => sc(s).variants.find((v) => v.id === id);
const cell = (v) => n(v.totalBytes) + ' B / ' + n(v.totalTokens) + ' tok';

// S1
const cfgs = ['builtins-only', '10-custom', '30-custom', '10-custom+builtins', '30-custom+builtins'];
const cfgLabel = { 'builtins-only': 'default builtins only (10 tools)', '10-custom': '10 custom tools, builtins off', '30-custom': '30 custom tools, builtins off',
  '10-custom+builtins': '10 custom + 10 builtins', '30-custom+builtins': '30 custom + 10 builtins' };
const styles = ['standard', 'freehand', 'codemode'];
let s1 = '| toolkit | standard | freehand (default, one tool) | codemode |\n|---|---|---|---|\n';
for (const c of cfgs) s1 += '| ' + cfgLabel[c] + ' | ' + styles.map((st) => cell(vr('prefix', c + '/' + st))).join(' | ') + ' |\n';
let s1b = '| toolkit | style | system prompt (chars) | tool definitions (B) | tools sent |\n|---|---|---|---|---|\n';
for (const c of ['builtins-only', '30-custom']) for (const st of styles) { const r = vr('prefix', c + '/' + st).requests[0]; s1b += '| ' + cfgLabel[c] + ' | ' + st + ' | ' + n(r.systemBytes) + ' | ' + n(r.toolsBytes) + ' | ' + r.numTools + ' |\n'; }

// S2
const fdesc = {
  'standard-parallel': 'plain client, all calls in one turn',
  'standard-sequential': 'plain client, one call per turn',
  'freehand-keeptools-parallel': 'freehand with KeepTools (the 0.32 surface), all calls in one turn',
  'freehand-bash-loop': 'freehand default: one bash command loops over tn-tool call',
  codemode: 'codemode: one script with Promise.all',
};
let s2 = '';
for (const k of [5, 20, 50]) {
  const s = sc('fanout-' + k);
  s2 += '\n**' + s.title + '**\n\n| variant | what it does | requests | total bytes | total tokens | last request (B) | correct |\n|---|---|---|---|---|---|---|\n';
  for (const v of s.variants) s2 += '| ' + v.id + ' | ' + (fdesc[v.id] || '') + ' | ' + v.numRequests + ' | ' + n(v.totalBytes) + ' | ' + n(v.totalTokens) + ' | ' + n(v.lastBytes) + ' | ' + (v.verified ? 'yes' : 'NO') + ' |\n';
}

// S3
const cdesc = {
  'standard-read': 'plain client, builtin read',
  'freehand-no-prune': 'freehand default, bash cat, never edits the context',
  'freehand-edit-once': 'freehand default, edits transcript.json once (turn 5) to drop the 4 chunks read',
  'freehand-edit-rolling': 'freehand default, edits transcript.json every turn to drop chunks already read',
  'freehand-prune-once-every1': 'KeepHistoryTool, drops 4 results at turn 5, PruneEveryTurns=1',
  'freehand-prune-once-default': 'KeepHistoryTool, drops 4 results at turn 5, default PruneEveryTurns (4)',
  'freehand-prune-rolling': 'KeepHistoryTool, drops every older result each turn, PruneEveryTurns=1',
  'codemode-loop': 'codemode, one script follows the whole chain',
  'codemode-stepwise': 'codemode, one REPL call per file, one printed line each',
};
const ch = sc('chain');
let s3 = '| variant | what it does | requests | total bytes | total tokens | largest request (B) | largest request (tok) | correct |\n|---|---|---|---|---|---|---|---|\n';
for (const v of ch.variants) s3 += '| ' + v.id + ' | ' + (cdesc[v.id] || '') + ' | ' + v.numRequests + ' | ' + n(v.totalBytes) + ' | ' + n(v.totalTokens) + ' | ' + n(v.maxBytes) + ' | ' + n(v.maxTokens) + ' | ' + (v.verified ? 'yes' : 'NO') + ' |\n';
let s3series = '| turn | ' + ch.variants.map((v) => v.id).join(' | ') + ' |\n|---|' + ch.variants.map(() => '---').join('|') + '|\n';
for (let t = 1; t <= 9; t++) s3series += '| ' + t + ' | ' + ch.variants.map((v) => (v.requests[t - 1] ? n(v.requests[t - 1].bodyBytes) : '-')).join(' | ') + ' |\n';

const env = '- toolnexus Go module: unreleased, after 0.32.0 (branch freehand-rework)\n- ' + R.go + ' on ' + R.os + '/' + R.arch + '\n- code runtime used by codemode: node ' + R.node + ' (bun ' + R.bun + ' was installed and not used)\n- tokenizer: ' + R.tokenizer.name + ' ' + R.tokenizer.version + ', encoding ' + R.tokenizer.encoding + ', applied to the ' + R.tokenizer.of;

// derived findings
const P = (c, st) => vr('prefix', c + '/' + st);
const f5 = { s: vr('fanout-5', 'standard-parallel'), f: vr('fanout-5', 'freehand-bash-loop'), c: vr('fanout-5', 'codemode') };
const f20 = { s: vr('fanout-20', 'standard-parallel'), f: vr('fanout-20', 'freehand-bash-loop'), c: vr('fanout-20', 'codemode') };
const f50 = { s: vr('fanout-50', 'standard-parallel'), f: vr('fanout-50', 'freehand-bash-loop'), c: vr('fanout-50', 'codemode'), q: vr('fanout-50', 'standard-sequential') };
const cs = vr('chain', 'standard-read'), cn = vr('chain', 'freehand-no-prune'), ce1 = vr('chain', 'freehand-edit-once'), cer = vr('chain', 'freehand-edit-rolling'), cpr = vr('chain', 'freehand-prune-rolling'), cl = vr('chain', 'codemode-loop'), cw = vr('chain', 'codemode-stepwise');

const findings = [
  '**First request (S1): freehand is the smallest and does not grow with the toolkit.** With the ten default builtins, the first request is ' + n(P('builtins-only', 'standard').totalBytes) + ' B for standard, ' + n(P('builtins-only', 'freehand').totalBytes) + ' B for freehand and ' + n(P('builtins-only', 'codemode').totalBytes) + ' B for codemode. With 30 custom tools and the builtins on, standard is ' + n(P('30-custom+builtins', 'standard').totalBytes) + ' B, codemode ' + n(P('30-custom+builtins', 'codemode').totalBytes) + ' B and freehand ' + n(P('30-custom+builtins', 'freehand').totalBytes) + ' B (' + n(P('30-custom+builtins', 'freehand').totalTokens) + ' tok): it sends one tool, a fixed prompt and a short tools line, however many tools the host has. The price is not in this number: the model must run §tn-tool list§ and §tn-tool help§ before it can call a tool it has not seen. Those extra turns are not counted here, because the scripted model already knows the names.',
  '**Fan-out (S2): freehand is worse for a small fan-out.** For 5 tickets, standard in one turn sends ' + n(f5.s.totalBytes) + ' B and freehand ' + n(f5.f.totalBytes) + ' B (+' + pct(f5.f.totalBytes, f5.s.totalBytes) + '%). At 20 it is ' + n(f20.s.totalBytes) + ' B against ' + n(f20.f.totalBytes) + ' B (+' + pct(f20.f.totalBytes, f20.s.totalBytes) + '%). Only at 50 does it come out ahead: ' + n(f50.s.totalBytes) + ' B against ' + n(f50.f.totalBytes) + ' B (' + pct(f50.f.totalBytes, f50.s.totalBytes) + '%). The cause is the fixed freehand system prompt (about 1.3 KB, against 68 B for standard), which is sent in both requests; the loop output and the meter note then add to the second request. A model that does not batch is far worse on standard: ' + n(f50.q.numRequests) + ' requests and ' + n(f50.q.totalBytes) + ' B at N=50.',
  '**Fan-out: codemode wins.** One script with §Promise.all§ is ' + n(f5.c.totalBytes) + ' B at N=5 and ' + n(f50.c.totalBytes) + ' B at N=50. It stays flat because the model sees one printed line, not N results. That is ' + pct(f50.c.totalBytes, f50.s.totalBytes) + '% against standard in one turn at N=50.',
  '**Dependent chain (S3): freehand helps only when the model edits its context.** A freehand run that never edits the context sends ' + n(cn.totalBytes) + ' B, ' + pct(cn.totalBytes, cs.totalBytes) + '% against standard read (' + n(cs.totalBytes) + ' B): a small gain. One edit of §transcript.json§ at turn 5 (drop the four chunks read) brings it to ' + n(ce1.totalBytes) + ' B (' + pct(ce1.totalBytes, cs.totalBytes) + '% against standard). Editing every turn brings it to ' + n(cer.totalBytes) + ' B (' + pct(cer.totalBytes, cs.totalBytes) + '%) and ' + n(cer.totalTokens) + ' tokens against ' + n(cs.totalTokens) + '. The largest request falls from ' + n(cs.maxBytes) + ' B to ' + n(cer.maxBytes) + ' B.',
  '**Editing the file beats the history tool in this run.** With §KeepHistoryTool§ and a drop every turn the total is ' + n(cpr.totalBytes) + ' B, against ' + n(cer.totalBytes) + ' B for the rolling file edit. A dropped result leaves a stub; an edit can remove the whole item. The history tool is the safer opt-in for weaker models, at a higher request size.',
  '**Dependent chain: codemode is still far ahead.** One script that follows the whole chain is ' + cl.numRequests + ' requests and ' + n(cl.totalBytes) + ' B (' + pct(cl.totalBytes, cs.totalBytes) + '% against standard, ' + pct(cl.totalBytes, cer.totalBytes) + '% against the rolling freehand edit). One REPL call per file is ' + cw.numRequests + ' requests and ' + n(cw.totalBytes) + ' B (' + pct(cw.totalBytes, cs.totalBytes) + '%). The condition is a script that is right on the first try.',
  '**What this adds up to.** Freehand is a small first request and a way to keep a long run small if the model manages its own context. It is not the cheapest way to do many independent calls (codemode is) and it is a loss on a small fan-out. All edits in S3 are scripted: the benchmark does not show that a model makes them correctly.',
];
const notMeasured = [
  'Real models. Every trajectory is a script written in §golang/examples/harnessbench/main.go§. The number of turns, whether independent calls are batched, whether a model edits §transcript.json§ correctly, which ids it drops, and whether a model writes a correct script are all outside this benchmark.',
  'Tool discovery. The scripted freehand model already knows the tool names. A real model spends turns on §tn-tool list§ and §tn-tool help§.',
  'Provider tokens. Token columns use tiktoken ' + R.tokenizer.encoding + ' on the raw request JSON, a proxy for comparing styles with each other. A provider counts differently and bills cached input differently.',
  'Latency and cost. The mock answers instantly. Startup of the node child, script run time and provider latency are not in these numbers. The meter line carries the elapsed time, so a byte or two can differ between two runs.',
  'Prompt caching. Editing the context rewrites earlier messages, which changes the cached prefix on providers that cache. Not measured.',
  'Quality of the answer on a real task. The only check here is that the scripted run reached the correct answer (the "correct" column).',
  'Other ports. Go only. The other seven ports are being brought to the new freehand and have not been benchmarked.',
  'bun. Installed (' + R.bun + ') but the runs used node.',
];

const reproduce = '§§§bash\ncd golang\ngo run ./examples/harnessbench -out ../docs/benchmarks/harness-styles   # needs node or bun on PATH\ncd ../docs/benchmarks/harness-styles\nuv run --with tiktoken python tokens.py                   # adds token counts to results.json\nnode render.mjs                                           # rewrites results.md and the site page\ntar czf bodies.tar.gz bodies && rm -rf bodies             # as committed\n§§§\n';

const results = md('# Harness styles benchmark: results\n\nGenerated from results.json by render.mjs. Method and caveats: README.md.\n\n## Environment\n\n' + env + '\n\n## S1 First-request size (no tool is called)\n\nTotal request body, bytes / tokens.\n\n' + s1 + '\nBreakdown of the same first request:\n\n' + s1b + '\n## S2 Fan-out\n' + s2 + '\n## S3 Dependent chain\n\n' + ch.title + '\n\n' + s3 + '\nRequest body bytes at each turn:\n\n' + s3series + '\n## What the numbers say\n\n' + findings.map((f) => '- ' + f).join('\n') + '\n\n## What is not measured\n\n' + notMeasured.map((f) => '- ' + f).join('\n') + '\n');
fs.writeFileSync(path.join(here, 'results.md'), results);

const page = md('---\ntitle: "Harness styles: measured request size, turns and tokens"\ndescription: "A mock-model benchmark of standard tools, freehand and codemode: first-request size, a fan-out, and a dependent chain, with method, versions and raw numbers."\n---\n\n' +
'This page is **measured**, not estimated, and it is narrow on purpose. A scripted mock model drives each style through the same three tasks, and the benchmark records every request the client sends. It tells you what each style does to **request size, number of turns and tokens**. It does not tell you how a real model behaves. Read [What is not measured](#what-is-not-measured) before you quote a number.\n\n' +
'The freehand numbers are for the reworked freehand (one §bash§ tool, an editable §transcript.json§, a meter), which is in the Go port only so far. Raw data, the request bodies, the method and the code are committed: §docs/benchmarks/harness-styles/§ (§results.json§, §results.md§, §README.md§, §bodies.tar.gz§) and §golang/examples/harnessbench§. For when to pick which style, see the [decision guide](/toolnexus/harness-styles/guide/).\n\n' +
'## Environment\n\n' + env + '\n\n## Method in five lines\n\n1. A mock OpenAI-compatible server stands in for the model. Its replies come from a script per variant (a "scripted trajectory"), so the turn counts are what the script does.\n2. Each style is the real adapter: standard is the plain client, freehand is §freehand.Attach§, codemode is §codemode.New§ with §client.WithHarness§. The host prompt is one fixed sentence.\n3. The server stores every raw request body and measures body bytes, system prompt chars, tool-definition bytes and tools sent.\n4. A variant counts only if the run ended §done§ with the correct answer. Every variant did.\n5. Tokens are counted offline on the saved bodies. Two runs can differ by a byte or two, because the freehand meter line carries elapsed time.\n\n' +
'## S1 First-request size\n\nNo tool is called; one request, then a final answer. This is the fixed cost every turn of a run pays before any work happens.\n\n' + s1 + '\n' + s1b + '\n' +
'## S2 Fan-out: independent lookups\n\nThe task is to fetch N support tickets (each result about 400 bytes of JSON) and count them by status. Standard in one turn means the scripted model issues all N calls in a single assistant turn; one per turn is the case where it does not batch. The freehand default variant is one §bash§ command that loops over §tn-tool call§. The KeepTools variant is the 0.32 surface with the same plan as standard. The codemode variant is one script with §Promise.all§ over §ops.get_ticket§.\n' + s2 + '\n' +
'## S3 Dependent chain with large intermediate output\n\n' + ch.title + '. Each step depends on the previous result, so the calls cannot be batched. Freehand reads with §bash cat§ and standard uses the builtin §read§. In the edit variants the scripted model rewrites §transcript.json§ with a shell command, and the harness adopts the edit. In the prune variants it uses the history tool (§KeepHistoryTool§).\n\n' + s3 + '\nRequest body bytes at each turn:\n\n' + s3series + '\n' +
'## What the numbers say\n\n' + findings.map((f) => '- ' + f).join('\n') + '\n\n## What is not measured\n\n' + notMeasured.map((f) => '- ' + f).join('\n') + '\n\n## Reproduce\n\n' + reproduce);
fs.writeFileSync(site, page);
console.log('rendered', R.scenarios.length, 'scenarios');

# Seven examples, two hosts, one source tree

```sh
./clj/run.sh      # all seven on Clojure (JVM)
./cljgo/run.sh    # all seven on cljgo — AOT binary AND interpreted
```

Both scripts fail loudly if any example does not finish. Each example prints `OK`
as its last line and every run is judged on that marker, not on the exit status:
a program that printed most of its report and then died would otherwise exit 0
and look identical to one that finished.

## The two projects

| | `clj/` | `cljgo/` |
|---|---|---|
| project file | `deps.edn` | `build.cljgo` |
| run it | `clojure -M -m examples.skills` | `cljgo run src/run_skills.cljc` |
| build it | — | `cljgo build` → `ex-skills` |
| source | `src` → `../src` | `src` → `../src` |

**Both `src` are symlinks to the same directory.** Two project files, one source
tree — forking the examples per host would quietly destroy the only claim this
port makes. If you want proof that a given example is genuinely the same bytes on
both hosts, that symlink is the proof.

`cljgo run` evaluates top-level forms and does **not** call `-main`, which is why
each example has a two-line `src/run_<name>.cljc` entry. Point `cljgo run` at the
namespace file instead and it prints the dependency banner, exits 0, and proves
nothing — a trap worth knowing about before you write your own.

## The seven

| # | example | what it shows |
|---|---------|---------------|
| 1 | `toolnexus.demo` | **MCP + skills + native, side by side.** Starts a real MCP server as a child process, discovers its tools, loads a real skill off disk, and calls one tool from each source. Not a mock. |
| 2 | `examples.native-and-http` | **Your own function and a REST endpoint as tools** (§0.8 / §0.9) — and both emitting the same provider schema. The "API" is a local koine server, so it is hermetic. |
| 3 | `examples.skills` | **Progressive disclosure** (§3): a folder of `SKILL.md` files becomes ONE `skill` tool; the catalog goes in the prompt, the instructions load on demand. Asserts the byte-exact output every port shares. |
| 4 | `examples.persona-memory` | **A persona that remembers** (§7E): the directory is the agent, and the `memory` tool edits its own notes on disk — including the frozen-snapshot rule that a write loads *next* session. |
| 5 | `examples.compaction` | **Keeping a long run under budget** (§7F): the `:before-llm` compactor, with the system prompt preserved and a tool-pair never split across the summary boundary. |
| 6 | `examples.multimodal` | **Sending an image, and a tool returning one** (§1B / §8A). The only example that talks to a real model — and the only one whose claim cannot be checked by reading the model's answer, so it is checked by prompt-token delta instead. |
| 7 | `examples.judge` | **A typed judgment, not an action** (§8B): pre-declared questions answered with no free text. Picks its backend from the environment — `TYPESAFE_API_KEY`, else `OPENROUTER_API_KEY`, else the offline `static` replay — so it runs uncredentialed and still prints the same shape. |
| 8 | `examples.prompt-cache` | **Prompt cache + tool tiers** (0.22.0): Anthropic cache breakpoints on the stable prefix, only core tool schemas sent, `tool_search` loading a deferred tool and `call_tool` unwrapped before the permission hook — the tools array never changes. |
| 9 | `examples.media` | **Media clients** (§7G, the E1 example): `create-media` over the clients present — `grok` / `codex` CLIs on `PATH`, `ELEVENLABS_API_KEY`, then paid `OPENAI_API_KEY` / `FAL_API_KEY` / `A2E_API_KEY` — makes an image, ElevenLabs speech (`MEDIA_VOICE`) and a `generate_image` tool call, printing client / verb / path-or-URL / mime / size / usage. Grok video with `MEDIA_VIDEO=1`, paid video/talk with `MEDIA_PAID=1`. Run from `examples/clj`: `clojure -M -m examples.media`. Non-zero exit on a failed step; no client at all prints a hint and `OK`. |
| 10 | `examples.harness-styles` | **Opt-in harness styles** (§8D): freehand (`bash` + `history`) and codemode (`REPL` + `Poll` over a toolkit with a native `add`), each against an in-process mock model. Needs `node` on PATH; JVM only (not in the cljgo build). |

Examples 4 and 5 exercise the two subsystems this port has that are newest; 1–3
are the ones to read first if you have never used the library.

## What these do NOT need

No API key, no network beyond loopback, and no live model — with ONE named
exception. Example 1 needs `npx` because it launches a real MCP server; that is a
genuine dependency of talking MCP, not a shortcut being taken.

**Example 6 is the exception, and it is opt-in by environment.** With no
`OPENROUTER_API_KEY` it still runs and still proves the part shapes and both
provider block shapes offline, then prints `OK`. With the key set it makes six
cheap live calls (tiny models, `max_tokens` 40, an 82-byte fixture) — because
the thing it exists to prove, that an attached image actually ARRIVED, is not
provable against a mock. It is proven by the **prompt-token delta** between the
identical request without and with the image, never by the model's answer: a
model asked to name colours will name colours it never received, which is
exactly how a dropped image hides. The key is read from the environment and
never printed.

`TN_EXAMPLES` points at the repo's shared fixtures (`examples/mcp.json`,
`examples/skills/`) and defaults correctly from either project directory. The
fixtures are the same ones all seven ports run against.

## An eighth, NOT run by `run.sh` — `examples.acp-demo`

`src/examples/acp_demo.cljc` puts an ACP (Agent Client Protocol) agent CLI —
`devin acp` or `opencode acp` — behind the unified client as its model
(issue #96, ADR 0031), reusing one warm session across a couple of turns and
printing each turn's elapsed time. It needs that CLI installed and
authenticated on the machine, so unlike the seven above it is **not
hermetic** and is deliberately left out of `clj/run.sh` / `cljgo/run.sh` —
run it by hand:

```sh
clojure -M -m examples.acp-demo                                          # clj, default: devin acp
ACP_AGENT_CMD=opencode ACP_AGENT_ARGS=acp clojure -M -m examples.acp-demo # clj, opencode acp
cljgo run src/run_acp_demo.cljc                                          # cljgo, same env vars
```

`clojure/src/toolnexus/acp_test.cljc` has the hermetic, fake-server-backed
coverage of `toolnexus.acp` itself.

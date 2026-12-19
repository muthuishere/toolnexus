## Context

The freehand adapter (`golang/harness/freehand`, and one per port) implements `tn.Harness`. `Tools(base)` today maps the host toolkit, swaps in its own `bash` and adds `history`. The core client appends `tk.SkillsPrompt()` (the §0.10 catalog that names the `skill` tool) to the system prompt. Codemode already routes inner calls through host hooks (`InnerHooks`, `viaHooks`), which is the pattern the bridge reuses.

## Goals / Non-Goals

- Goal: the model's tool list is `bash`, `history`. Request size and prompt prefix stay small and stable as the host adds MCP servers.
- Goal: nothing the host configured is lost. MCP tools, custom tools and skills stay usable, and host gates still apply to every call.
- Goal: byte-identical prompt and `tn-tool` output across the eight ports.
- Non-goal: Windows. The bridge needs a POSIX shell. Non-goal: a sandbox (freehand stays trusted mode).

## Decisions

### Tool surface
`Tools(base)` returns a toolkit whose model-visible tools are exactly `bash` then `history`, plus any `relay` tools of base. Relay tools are declarations the HOST executes, so they cannot run inside a shell. Every other tool of base is classified:
- `builtin` other than `bash`: dropped.
- `bash` (builtin): replaced by freehand's `bash`, keeping its hints (unchanged rule).
- everything else (`mcp`, `custom`, `native`, `http`, `a2a`, `skill`, `media`): **bridged**. Not offered to the model, callable through `tn-tool`.

With `KeepTools: true` the 0.32 mapping is used unchanged (and `HideOtherBuiltins` applies).

### The bridge command `tn-tool`
A POSIX `sh` script written to a per-adapter directory (mode 0700, created lazily on the first `Tools` call with a non-empty bridged set, removed by `Close`). Freehand's `bash` prepends that directory to `PATH` and sets `TOOLNEXUS_BRIDGE=<dir>` for each command.

Transport: named pipes, no network listener. Every bridged call:
1. the script creates a reply FIFO `<dir>/r.<pid>.<n>`;
2. it writes ONE line `<reply-fifo-path>\t<base64(json request)>\n` to the request FIFO `<dir>/req`. A line shorter than PIPE_BUF (4096 bytes) is written atomically; a larger request is first written to a file `<dir>/q.<pid>.<n>` and the line carries `@<path>` in place of the base64;
3. the host's reader goroutine/thread decodes it, runs the call, and writes the reply to the reply FIFO: first line `ok` or `err` or `exit <code>`, then the output bytes;
4. the script prints the output and exits 0 (ok), 1 (tool error) or the given code.

Request JSON: `{"op":"list"|"help"|"call","name":"...","args":{...},"parent":"<bash call id>"}`. The parent id is passed to the shell as `TOOLNEXUS_CALL_ID`. The script needs only `sh`, `mkfifo`, `cat`, `rm` and `base64`, all in POSIX/coreutils; no curl, no python.

Rejected: a loopback HTTP endpoint. It is reachable by every local user and process on the port unless a token is added, and it needs `curl` or similar in the shell. Rejected: re-exec of the host binary. A library user's program is not a CLI.

### `tn-tool` output (byte-pinned)
- `tn-tool list`: one line per bridged tool, sorted by name (code point order): `NAME - DESC` where DESC is the first line of the description, trimmed, cut to 120 code points with a trailing `…` when longer. Nothing else.
- `tn-tool help NAME`: line 1 `NAME`, line 2 the full description, line 3 the input schema as compact JSON with keys sorted.
- `tn-tool call NAME ['<json>']`: the tool's `Output` verbatim, exit 0; when `IsError` is true, the same output and exit 1. Args default to `{}`.
- Usage errors go to stderr with exit 2: `tn-tool: unknown tool NAME`, `tn-tool: invalid JSON arguments: <reason>`, `tn-tool: usage: tn-tool list | help NAME | call NAME [JSON]`.
- A call denied by a BeforeTool or permission gate prints the gate's result output and exits 1.

### Hooks and permissions for bridged calls
A bridged call is run exactly as the client loop runs a model tool call: permission rules first, then BeforeTool (may deny, answer or rewrite args), execute, then AfterTool. Its id is `<parent>.<n>` (n counts per adapter from 1) and `ParentID` is the bash call id. The hooks are the host client's. `Attach(host, opts)` takes them from the host; `Options.Hooks` overrides; a bare `New` with no hooks runs calls directly, and the trusted warning then names it ("calls made through tn-tool do not pass hooks: use Attach or set Hooks"). Cancelling the bash call cancels an in-flight bridged call.

### Prompt (byte-pinned)
`P = ONE_TOOL`, then if bridged is non-empty `"\n\n" + TOOLS_LINE`, then if at least one described skill exists `"\n\n" + SKILLS`.

ONE_TOOL:
`You have one tool, bash, for a shell-like environment: run commands, write scripts, inspect and edit files. Each call is a fresh process, so keep state in files; set timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.`

TOOLS_LINE (N = number of bridged tools):
`N more tools are callable from bash: run tn-tool list to see them, tn-tool help NAME for one's input, and tn-tool call NAME '<json>' to call one.`

SKILLS (described skills only, sorted by name in code point order, same filter and order as §0.10):
```
Skills (load one with tn-tool call skill '{"name":"NAME"}' before following it):
- NAME: DESCRIPTION
```
P joins the host prompt per `PromptMode` (append by default). Under the default mode the core skills catalog (§0.10) MUST NOT be sent. `Options.Prompt` replaces ONE_TOOL only; the tools line and skills section are still added.

### Settled after the Go spike review
- Request JSON also carries `"run"`, a per-bash-call random token (`TOOLNEXUS_RUN`); the host trusts it, not `"parent"`, to find the run's toolkit, context and parent.
- Newlines: every `list`/`help` line and every stderr error line ends with `\n`. DESC cut: first 120 code points + `…`.
- Hook errors are non-fatal through the bridge (`tn-tool: hook error: <msg>`, exit 1); suspensions are not supported through the bridge (AfterTool skipped, `tn-tool: NAME needs host input and cannot run from bash`, exit 1); non-text Parts are dropped; no `tool` metric; `callId` = `<parent>.<n>`.
- Close cancels in-flight bridged calls; a line that arrives after Close gets an error reply.
- The bridge dir is made absolute and clean; the PATH prefix is added only for POSIX shells.
- Inline request lines are capped at 512 bytes (macOS PIPE_BUF); longer requests go through the file fallback.
- Bridge cannot start => KeepTools surface and prompt for that run, one warning.
- The "tn-tool calls do not pass hooks" notice is printed even when acknowledgeTrusted is set: it reports a missing gate, not trusted mode.

## Risks / Trade-offs

- A model that does not read the prompt will not find MCP tools. Mitigation: the tools line names the count and the exact commands. `KeepTools` remains for hosts that want native tool calls.
- Shell quoting of JSON is the model's job. FreeHand accepts the same cost.
- FIFOs: Linux and macOS only, Windows unrun (as bash is today).
- Java cannot kill a process group (existing gap); a cancelled `tn-tool` there may leave its `sh` until the reply arrives.

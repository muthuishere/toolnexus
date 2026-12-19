## ADDED Requirements

### Requirement: Freehand minimal tool surface
By default the freehand adapter SHALL offer the model exactly two tools, `bash` then `history`, plus any relay tools of the host toolkit. Builtin tools other than `bash` SHALL be dropped. Every other host tool (MCP, custom, native, HTTP, A2A, media, skill) SHALL NOT be offered to the model and SHALL be callable through the `tn-tool` bridge. With `KeepTools` set, the 0.32 mapping SHALL apply unchanged: every host tool stays a model tool, `bash` replaces the builtin bash and `history` is added.

#### Scenario: default tool list
- **WHEN** freehand wraps the shared examples toolkit (default builtins, the hello-world skill and an MCP tool)
- **THEN** the request's tool list is exactly `bash`, `history`

#### Scenario: empty toolkit
- **WHEN** freehand runs over an empty toolkit
- **THEN** the tool list is `bash`, `history` and the prompt has no tools line and no skills section

#### Scenario: keep tools
- **WHEN** `KeepTools` is true
- **THEN** every host tool is offered next to `bash` and `history`, as in 0.32

### Requirement: Freehand tool bridge
Freehand's `bash` SHALL put a `tn-tool` command on the shell's `PATH` whenever bridged tools exist. `tn-tool list` SHALL print one `NAME - DESC` line per bridged tool sorted by code point, `tn-tool help NAME` SHALL print the name, the description and the compact sorted-key input schema, and `tn-tool call NAME '<json>'` SHALL print the tool's output and exit 0, or exit 1 when the result is an error. Usage errors SHALL print to stderr and exit 2. The bridge MUST NOT open a network listener and MUST NOT need any program beyond a POSIX shell, `mkfifo`, `cat`, `rm` and `base64`. Its directory SHALL be private to the user (0700) and removed on Close.

#### Scenario: call an MCP tool from bash
- **WHEN** the model runs `tn-tool call files_read_file '{"path":"todo.md"}'` in bash
- **THEN** the bash result is that tool's output and the exit code is 0

#### Scenario: unknown tool
- **WHEN** the model runs `tn-tool call nope`
- **THEN** stderr reads `tn-tool: unknown tool nope` and the exit code is 2

#### Scenario: close removes the bridge
- **WHEN** the adapter is closed
- **THEN** the bridge directory no longer exists

### Requirement: Bridged calls are gated like model calls
A call made through `tn-tool` SHALL pass the host's permission rules, BeforeTool and AfterTool exactly as a model tool call does, with id `<parent>.<n>` and `ParentID` set to the bash call id. A gate's deny SHALL make `tn-tool` print the gate's output and exit 1 without running the tool. Cancelling the bash call SHALL cancel an in-flight bridged call. `Attach` SHALL use the host client's hooks; `Options.Hooks` SHALL override them.

#### Scenario: deny rule on a bridged call
- **WHEN** a BeforeTool hook denies `files_read_file` and the model calls it through `tn-tool`
- **THEN** the tool does not run, BeforeTool saw ParentID equal to the bash call id, and `tn-tool` exits 1

### Requirement: Freehand prompt with tools line and skills
The default freehand prompt SHALL be the pinned one-tool text, followed by the pinned tools line (with the number of bridged tools) when bridged tools exist, followed by the pinned skills section (one `- NAME: DESCRIPTION` line per described skill, sorted by code point) when skills exist. Under the default mode the core skills catalog SHALL NOT be sent. The prompt SHALL be byte-identical across ports for the same toolkit.

#### Scenario: skills listed and loaded through bash
- **WHEN** freehand wraps the shared examples toolkit with the hello-world skill
- **THEN** the system prompt contains `- hello-world: ` with its description, does not contain the core skills catalog, and `tn-tool call skill '{"name":"hello-world"}'` prints the same bytes the `skill` tool returns

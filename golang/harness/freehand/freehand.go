// Package freehand is an OPT-IN harness style modelled on Microsoft's FreeHand
// (MIT, https://github.com/microsoft/FreeHand): the model gets a shell, its own
// context and a meter, and decides everything else (SPEC §8D freehand).
//
// It is a tn.Harness adapter: it runs over the HOST's client (HTTP or in-process)
// and the HOST's toolkit, appends to the host's system prompt, chains after the
// host's hooks, and registers bash as a normal toolkit tool so permission rules,
// BeforeTool/AfterTool and turn cancellation apply to it.
//
// By default the model sees exactly one tool, bash (plus any relay tools). Every
// other host tool (MCP, custom, native, HTTP, A2A, media, skill) stays callable
// from bash through the tn-tool command (tn-tool list [PREFIX] | help NAME | call
// NAME '<json>'), gated by the host's hooks like a model call. The model's context
// is the file <stateDir>/transcript.json: the harness writes it after every turn,
// and when the model edits it with bash, the edited version is what is sent next.
// The host's conversation store keeps the unedited messages. KeepTools restores
// the 0.32 surface.
//
//	c, err := freehand.Attach(hostClient, freehand.Options{AcknowledgeTrusted: true})
//	defer c.Close()                      // removes the tn-tool bridge and temp state
//	c.Run(ctx, "...", hostToolkit)       // MCP tools and skills reachable via tn-tool
package freehand

import (
	"context"
	"fmt"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"

	tn "github.com/muthuishere/toolnexus/golang"
)

// TranscriptPlaceholder is the only placeholder of SystemPrompt.
const TranscriptPlaceholder = "{transcript_path}"

// The four paragraphs of the pinned freehand system prompt (SPEC §8D).
const (
	promptP1 = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can."
	promptP2 = "Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later."
	promptP3 = "Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn."
	promptP4 = "After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where."
)

// SystemPrompt is the pinned freehand system prompt (SPEC §8D, byte-pinned). It
// never varies with the toolkit; {transcript_path} is replaced per run.
const SystemPrompt = promptP1 + "\n\n" + promptP2 + "\n\n" + promptP3 + "\n\n" + promptP4

// HistorySentence is added after the third paragraph with KeepHistoryTool.
const HistorySentence = "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results."

// SystemPromptWithHistory is SystemPrompt with HistorySentence (KeepHistoryTool).
const SystemPromptWithHistory = promptP1 + "\n\n" + promptP2 + "\n\n" + promptP3 + "\n\n" + HistorySentence + "\n\n" + promptP4

// Prompt is the KeepTools prompt when HideOtherBuiltins makes bash the model's
// only built-in tool (the 0.32 text, unchanged).
const Prompt = `You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.`

// AdapterPrompt is the KeepTools prompt: it adds bash and history to whatever else
// the host provides, so it does not claim bash is the only tool (the 0.32 text).
const AdapterPrompt = `You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.`

// PromptMode says how the freehand prompt joins the host's system prompt.
type PromptMode string

const (
	// PromptAppend (default) puts the freehand prompt after the host's.
	PromptAppend PromptMode = "append"
	// PromptPrepend puts it before the host's.
	PromptPrepend PromptMode = "prepend"
	// PromptReplace discards the host's prompt. Only on explicit opt-in.
	PromptReplace PromptMode = "replace"
)

// Defaults (SPEC §8D).
const (
	DefaultTimeoutS           = 120
	DefaultToolOutputMaxChars = 40000
	DefaultImageMaxBytes      = 20 << 20
)

// MeterUsage is one model call's usage as the meter sees it. Turn and Line are
// set on the value OnMeter receives.
type MeterUsage struct {
	Model            string
	ContextTokens    int
	PromptTokens     int
	CompletionTokens int
	CacheReadTokens  int
	CacheWriteTokens int
	CacheHitShare    float64
	// Turn is the model call's number in the conversation (from 1).
	Turn int
	// Line is the meter note appended after the turn ("" with NoMeter).
	Line string
}

// MeterOptions configures the KeepTools (0.32) meter line.
//
// Deprecated: the default surface always meters; use Options.Cost for prices.
type MeterOptions struct {
	// Cost prices one call. Return ok=false when the price is unknown.
	Cost func(MeterUsage) (usd float64, ok bool)
}

// TranscriptEdit reports what happened to a model edit of transcript.json.
type TranscriptEdit struct {
	// Turn is the number of model calls made so far in the conversation.
	Turn int
	// When is "before-call" (checked before a model call) or "after-round"
	// (checked when a round's tool results are in).
	When string
	// ItemsBefore/BytesBefore describe the transcript the harness last wrote;
	// ItemsAfter/BytesAfter the edited file (refused: the file as found).
	ItemsBefore, ItemsAfter int
	BytesBefore, BytesAfter int
	// Result is "adopted", "refused" or "rolled back".
	Result string
	// Reason says why a file was refused.
	Reason string
}

// Options configures the adapter.
type Options struct {
	// Client is used only by the deprecated NewClient (the stand-alone client
	// config); the adapter ignores it, the host brings its own client.
	Client tn.ClientOptions
	// Dir is the working directory of bash ("" = the process's).
	Dir string
	// Shell is the command prefix the bash tool runs ("-c"-style); default
	// ["bash","-lc"]. It may run commands elsewhere (["docker","exec","-i","c",
	// "bash","-lc"]); then set TranscriptPathInShell.
	Shell []string
	// AcknowledgeTrusted silences the one-time trusted-mode warning. It does NOT
	// bypass any gate: bash is a normal tool and every host rule still applies. It
	// does not silence the separate notice New prints (once per process) when no
	// Hooks is set, that tn-tool calls pass no hooks.
	AcknowledgeTrusted bool
	// Prompt replaces the pinned SystemPrompt (it may use {transcript_path});
	// PromptMode places it (default append).
	Prompt     string
	PromptMode PromptMode
	// KeepTools restores the 0.32 surface: every host tool stays a model tool, bash
	// replaces the builtin bash, history is added, no tn-tool bridge, no transcript
	// file, and the core skills catalog is sent as without a harness.
	KeepTools bool
	// KeepHistoryTool adds the history tool (drop=[call ids] stubs results) to the
	// one-tool surface, and its sentence to the prompt. For weaker models and
	// hosts built on 0.32.
	KeepHistoryTool bool
	// ModelTools names host tools (builtin or not) that stay model tools beside
	// bash on the default surface: offered to the model as they are, not bridged,
	// not counted in the tools line. A name the toolkit lacks is ignored; "bash"
	// and "history" are ignored. KeepTools ignores it (every tool stays).
	ModelTools []string
	// HideOtherBuiltins drops the toolkit's other built-in tools under KeepTools.
	//
	// Deprecated: the default surface already drops them; only KeepTools reads it.
	HideOtherBuiltins bool
	// Hooks gate calls made through tn-tool (BeforeTool, then the tool, then
	// AfterTool; ids <bash call id>.<n>, ParentID the bash call id). The client the
	// adapter is layered on (Attach, ClientOptions.Harness, WithHarness) hands over
	// its hooks; a non-nil Hooks overrides them. With neither, tn-tool calls run
	// directly.
	Hooks *tn.Hooks
	// PruneEveryTurns batches history drops (KeepTools, KeepHistoryTool): applied at
	// most once per this many model calls (0 = 4; 1 = next call).
	PruneEveryTurns int
	// OnPrune is told which ids were actually stubbed when a batch applies.
	OnPrune func(PruneEvent)
	// Meter configures the KeepTools (0.32) meter line.
	//
	// Deprecated: use Cost; the default surface always meters (NoMeter turns it off).
	Meter *MeterOptions
	// KeepHostCompaction leaves StopRecovery on (and, under KeepTools, the host's
	// CompactOnOverflow). By default freehand turns stop recovery off; the host's
	// reactive overflow compaction (CompactOnOverflow) stays as the last resort.
	// The Go client has no threshold compaction, so there is nothing else for
	// KeepHostCompaction to keep.
	KeepHostCompaction bool
	// MaxTurns is suggested when the host set none; a host MaxTurns always wins.
	MaxTurns int

	// StateDir holds transcript.json, blobs/ and outputs/. Empty: a private
	// directory under the OS temp dir per run (per conversation id when known),
	// removed on Close. Set: used as given (a subdirectory per conversation id when
	// known), kept on Close, and a resumed conversation continues from it.
	StateDir string
	// DefaultTimeoutS is bash's timeout when the model sets none (0 = 120).
	DefaultTimeoutS int
	// ToolOutputMaxChars cuts longer bash output in the middle (0 = 40000; a
	// negative value = no cap). The full output is always kept under outputs/.
	ToolOutputMaxChars int
	// ImageMaxBytes caps an image the model adds by path (0 = 20 MiB).
	ImageMaxBytes int64
	// NoMeter turns the meter note off.
	NoMeter bool
	// Cost prices one model call; ok=false means unknown (the cost segment is then
	// omitted, never shown as zero).
	Cost func(MeterUsage) (usd float64, ok bool)
	// ContextWindow is the model's window in tokens, for the meter (0 = unknown).
	ContextWindow int
	// OnMeter receives each model call's usage and meter line.
	OnMeter func(MeterUsage)
	// OnTranscriptEdit is told of every adopted, refused or rolled-back edit.
	OnTranscriptEdit func(TranscriptEdit)
	// ExcludeEnv removes environment variables matching these glob patterns
	// (path.Match on the name, e.g. "*KEY*") from bash's environment.
	ExcludeEnv []string
	// TranscriptPathInShell is the transcript path the prompt names, when Shell
	// runs somewhere that sees the state directory under another path.
	TranscriptPathInShell string
}

// ShellMissingError is returned by New when the configured shell is not installed.
type ShellMissingError struct {
	Shell string
	Err   error
}

func (e *ShellMissingError) Error() string {
	return fmt.Sprintf("toolnexus/freehand: shell %q not found: %v", e.Shell, e.Err)
}
func (e *ShellMissingError) Unwrap() error { return e.Err }

var warned sync.Once

// Adapter is the freehand tn.Harness.
type Adapter struct {
	o       Options
	shell   []string
	history *History
	hooks   *tn.Hooks
	meter   *meter // KeepTools only

	mu        sync.Mutex
	bridge    *bridge
	bridgeErr error        // set once the bridge failed to start
	hostHooks *tn.Hooks    // the host client's (UseHostHooks)
	seq       atomic.Int64 // numbers bridged calls (<parent>.<n>), per adapter
	fallback  sync.Once    // one warning when the bridge cannot start
	stateWarn sync.Once    // one warning when a state directory cannot be made
	runs      map[string]*runState
	busy      map[string]int // state dirs in use by live runs
	tempRoot  string
}

// Compile-time checks.
var (
	_ tn.Harness  = (*Adapter)(nil)
	_ tn.RunTools = (*Adapter)(nil)
)

func init() {
	_ = tn.RegisterHarness("freehand", tn.HarnessAPI, func(cfg any) (tn.Harness, error) {
		switch v := cfg.(type) {
		case nil:
			return New(Options{})
		case Options:
			return New(v)
		case *Options:
			return New(*v)
		}
		return nil, fmt.Errorf("toolnexus/freehand: config must be freehand.Options, got %T", cfg)
	})
}

// New builds the adapter. It fails with *ShellMissingError when the shell is absent.
// Calls made through tn-tool pass Options.Hooks; use Attach to gate them with the
// host client's hooks.
func New(o Options) (*Adapter, error) {
	a, err := newAdapter(o)
	if err != nil {
		return nil, err
	}
	a.warn()
	if !o.KeepTools && o.Hooks == nil {
		hooksWarned.Do(func() { fmt.Fprintln(warnOut, HooksNotice) })
	}
	return a, nil
}

// HooksNotice is printed to stderr once per process by New when Options.Hooks is
// nil (Attach does not print it), whatever AcknowledgeTrusted says. The hooks of
// the client the adapter is later layered on still apply (UseHostHooks).
const HooksNotice = "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated"

var (
	warnOut     io.Writer = os.Stderr
	hooksWarned sync.Once
)

func (a *Adapter) warn() {
	if a.o.AcknowledgeTrusted {
		return
	}
	warned.Do(func() {
		fmt.Fprintln(warnOut, "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set AcknowledgeTrusted to silence.")
	})
}

func newAdapter(o Options) (*Adapter, error) {
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	if _, err := exec.LookPath(shell[0]); err != nil {
		return nil, &ShellMissingError{Shell: shell[0], Err: err}
	}
	every := o.PruneEveryTurns
	if every == 0 {
		every = 4
	}
	a := &Adapter{o: o, shell: shell, history: NewHistory(every, o.OnPrune), runs: map[string]*runState{}, busy: map[string]int{}}
	if o.KeepTools {
		hooks := []*tn.Hooks{a.history.Hook()}
		if o.Meter != nil {
			a.meter = &meter{cost: o.Meter.Cost}
			hooks = append(hooks, a.meter.hook())
		}
		a.hooks = tn.ChainHooks(hooks...)
	} else {
		a.hooks = a.transcriptHooks()
	}
	return a, nil
}

// Attach is New + c.WithHarness: the host's client with freehand layered on. Calls
// made through tn-tool pass c's hooks (Options.Hooks overrides).
func Attach(c *tn.Client, o Options) (*tn.Client, error) {
	a, err := newAdapter(o)
	if err != nil {
		return nil, err
	}
	a.warn()
	return c.WithHarness(a), nil
}

// UseHostHooks implements tn.HostHooksUser: the client it is layered on (Attach,
// ClientOptions.Harness or WithHarness) hands over its hooks, which tn-tool calls
// then pass unless Options.Hooks is set.
func (a *Adapter) UseHostHooks(h *tn.Hooks) {
	a.mu.Lock()
	a.hostHooks = h
	a.mu.Unlock()
}

// bridgeHooks are the hooks a tn-tool call passes.
func (a *Adapter) bridgeHooks() *tn.Hooks {
	if a.o.Hooks != nil {
		return a.o.Hooks
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.hostHooks
}

// Tools builds the 0.32 building blocks without an adapter: the 0.32 bash tool for
// o and the history tool of h (h may be shared with HistoryHook(h)).
func Tools(o Options, h *History) []tn.Tool {
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	return []tn.Tool{legacyBashTool(o.Dir, shell), h.Tool()}
}

// posixShell reports whether the shell runs POSIX sh syntax, so the PATH prefix
// may be put in front of the command; any other Shell gets the env PATH only.
func posixShell(prog string) bool {
	switch filepath.Base(prog) {
	case "bash", "sh", "dash", "zsh", "ksh", "ash", "busybox":
		return true
	}
	return false
}

// Tools implements tn.Harness for a caller without a run context; the loop uses
// ToolsForRun.
func (a *Adapter) Tools(base *tn.Toolkit) *tn.Toolkit {
	return a.ToolsForRun(context.Background(), base)
}

// ToolsForRun implements tn.RunTools. By default the result offers exactly bash
// (then history with KeepHistoryTool), plus base's relay tools (the host executes
// those, so they cannot run in a shell). Builtins other than bash are dropped;
// every other tool of base is bridged: reachable from bash through tn-tool, not
// offered to the model. It also opens the run's state (transcript.json) and
// carries the run's system prompt (the transcript path filled in) in place of the
// core skills catalog. With KeepTools it is the 0.32 mapping. base is not modified.
func (a *Adapter) ToolsForRun(ctx context.Context, base *tn.Toolkit) *tn.Toolkit {
	if a.o.KeepTools {
		return a.keepTools(base)
	}
	var bashHints *tn.ToolHints
	var relays, bridged, kept []tn.Tool
	for _, t := range base.Tools() {
		switch {
		case a.keepModelTool(t.Name):
			kept = append(kept, t)
		case t.Name == "bash":
			bashHints = t.Hints // replaced in place, keeping its hints (rules keyed on the name still apply)
		case t.Source == tn.SourceRelay:
			relays = append(relays, t)
		case t.Source == tn.SourceBuiltin:
		default:
			bridged = append(bridged, t)
		}
	}
	var br *bridge
	var set *toolSet
	fellBack := false
	if len(bridged) > 0 {
		var err error
		if br, err = a.ensureBridge(); err != nil {
			a.fallback.Do(func() {
				fmt.Fprintf(warnOut, "toolnexus/freehand: %v; offering the host tools as model tools (KeepTools) instead\n", err)
			})
			fellBack = true
		} else {
			set = newToolSet(base, bridged)
		}
	}
	st := a.attachRun(ctx, base, set, fellBack)
	if fellBack {
		return a.fallbackTools(base)
	}
	bash := a.bashTool(br, set)
	bash.Hints = bashHints
	out := base.MapTools(func(t tn.Tool) (tn.Tool, bool) { return t, false })
	out.Register(bash)
	if a.o.KeepHistoryTool {
		out.Register(a.history.Tool())
	}
	out.Register(kept...)
	out.Register(relays...)
	path := a.o.TranscriptPathInShell
	if path == "" && st != nil {
		path = st.transcriptPath()
	}
	out.SetSystemPrompt(func(system string) string {
		if path == "" {
			return system
		}
		return strings.ReplaceAll(system, TranscriptPlaceholder, path)
	})
	return out
}

// keepModelTool reports whether Options.ModelTools keeps name as a model tool.
func (a *Adapter) keepModelTool(name string) bool {
	if name == "bash" || name == "history" {
		return false
	}
	for _, n := range a.o.ModelTools {
		if n == name {
			return true
		}
	}
	return false
}

// fallbackTools is the KeepTools surface for a run whose bridge could not start,
// with the KeepTools prompt (and the core skills catalog, as KeepTools sends it)
// in place of the freehand text Prompt placed.
func (a *Adapter) fallbackTools(base *tn.Toolkit) *tn.Toolkit {
	out := a.keepTools(base)
	core, keep := a.coreText(), a.o.Prompt
	if keep == "" {
		keep = AdapterPrompt
		if a.o.HideOtherBuiltins {
			keep = Prompt
		}
	}
	catalog, mode := base.SkillsPrompt(), a.o.PromptMode
	out.SetSystemPrompt(func(system string) string {
		system = swapCore(system, core, keep, mode)
		if catalog == "" {
			return system
		}
		if system == "" {
			return catalog
		}
		return system + "\n\n" + catalog
	})
	return out
}

// swapCore replaces the core text Prompt placed in system with repl.
func swapCore(system, core, repl string, mode PromptMode) string {
	switch {
	case core == repl:
		return system
	case system == core:
		return repl
	case mode == PromptPrepend && strings.HasPrefix(system, core+"\n\n"):
		return repl + system[len(core):]
	case mode != PromptPrepend && strings.HasSuffix(system, "\n\n"+core):
		return system[:len(system)-len(core)] + repl
	}
	if i := strings.LastIndex(system, core); i >= 0 {
		return system[:i] + repl + system[i+len(core):]
	}
	return system
}

func (a *Adapter) ensureBridge() (*bridge, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.bridge != nil {
		return a.bridge, nil
	}
	if a.bridgeErr != nil {
		return nil, a.bridgeErr
	}
	br, err := startBridge(&a.seq, a.bridgeHooks)
	if err != nil {
		a.bridgeErr = err
		return nil, err
	}
	a.bridge = br
	return br, nil
}

// BridgeDir is the tn-tool directory, "" before the first run with bridged tools
// and after Close.
func (a *Adapter) BridgeDir() string {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.bridge == nil {
		return ""
	}
	return a.bridge.dir
}

// keepTools is the 0.32 mapping: base with bash replacing the builtin bash in place
// (keeping its hints) or added when absent, plus history.
func (a *Adapter) keepTools(base *tn.Toolkit) *tn.Toolkit {
	mine := Tools(a.o, a.history)
	bash := mine[0]
	replaced := false
	out := base.MapTools(func(t tn.Tool) (tn.Tool, bool) {
		if t.Name == "bash" {
			replaced = true
			bash.Hints = t.Hints
			return bash, true
		}
		if a.o.HideOtherBuiltins && t.Source == tn.SourceBuiltin {
			return t, false
		}
		return t, true
	})
	if !replaced {
		out.Register(bash)
	}
	out.Register(mine[1])
	return out
}

// coreText is the prompt text Prompt places: Options.Prompt, else SystemPrompt
// (with the history sentence under KeepHistoryTool; KeepTools: the 0.32
// AdapterPrompt, or Prompt with HideOtherBuiltins).
func (a *Adapter) coreText() string {
	if a.o.Prompt != "" {
		return a.o.Prompt
	}
	if !a.o.KeepTools {
		if a.o.KeepHistoryTool {
			return SystemPromptWithHistory
		}
		return SystemPrompt
	}
	if a.o.HideOtherBuiltins {
		return Prompt
	}
	return AdapterPrompt
}

// Prompt implements tn.Harness. It places the core text; the run's toolkit fills
// in the transcript path.
func (a *Adapter) Prompt(base string) string {
	p := a.coreText()
	switch {
	case a.o.PromptMode == PromptReplace || base == "":
		return p
	case a.o.PromptMode == PromptPrepend:
		return p + "\n\n" + base
	}
	return base + "\n\n" + p
}

// Hooks implements tn.Harness: the transcript hooks (KeepTools: the prune hook,
// then the 0.32 meter).
func (a *Adapter) Hooks() *tn.Hooks { return a.hooks }

// ClientOverrides implements tn.Harness.
func (a *Adapter) ClientOverrides() *tn.ClientOverrides {
	if a.o.KeepTools {
		ov := &tn.ClientOverrides{DisableCompaction: !a.o.KeepHostCompaction, DisableStopRecovery: !a.o.KeepHostCompaction, MaxTurns: a.o.MaxTurns}
		if a.meter != nil {
			ov.OnMetric = a.meter.observe
		}
		return ov
	}
	return &tn.ClientOverrides{DisableStopRecovery: !a.o.KeepHostCompaction, MaxTurns: a.o.MaxTurns, OnRejected: a.onRejected}
}

// Close implements tn.Harness: it stops the tn-tool bridge (cancelling in-flight
// calls), removes its directory and the private state directories. A
// host-supplied StateDir is kept. Idempotent.
func (a *Adapter) Close() error {
	a.mu.Lock()
	br, root := a.bridge, a.tempRoot
	a.bridge, a.tempRoot = nil, ""
	a.runs = map[string]*runState{}
	a.busy = map[string]int{}
	a.mu.Unlock()
	var err error
	if br != nil {
		err = br.close()
	}
	if root != "" {
		if e := os.RemoveAll(root); e != nil && err == nil {
			err = e
		}
	}
	return err
}

// meter is the KeepTools (0.32) meter: the previous llm call's usage as a
// trailing line of the outgoing request.
type meter struct {
	cost func(MeterUsage) (float64, bool)
	mu   sync.Mutex
	last *MeterUsage
}

func (m *meter) observe(ev tn.MetricEvent) {
	if ev.Event != "llm" || ev.Status == "error" {
		return
	}
	u := MeterUsage{Model: ev.Model, PromptTokens: ev.PromptTokens, CompletionTokens: ev.CompletionTokens,
		CacheReadTokens: ev.CacheReadTokens, CacheWriteTokens: ev.CacheWriteTokens, CacheHitShare: ev.CacheHitShare}
	if u.CacheHitShare > 0 && u.CacheReadTokens > 0 {
		u.ContextTokens = int(math.Round(float64(u.CacheReadTokens) / u.CacheHitShare))
	} else {
		u.ContextTokens = u.PromptTokens + u.CacheWriteTokens
	}
	m.mu.Lock()
	m.last = &u
	m.mu.Unlock()
}

func (m *meter) line() string {
	m.mu.Lock()
	u := m.last
	m.mu.Unlock()
	if u == nil {
		return ""
	}
	cache := "n/a"
	if u.CacheReadTokens+u.CacheWriteTokens > 0 {
		cache = fmt.Sprintf("%.0f%%", u.CacheHitShare*100)
	}
	cost := "n/a"
	if m.cost != nil {
		if usd, ok := m.cost(*u); ok {
			cost = fmt.Sprintf("$%.4f", usd)
		}
	}
	return fmt.Sprintf("[meter] context %s tokens | cache hit %s | cost %s", humanTokens(u.ContextTokens), cache, cost)
}

func humanTokens(n int) string {
	if n >= 1000 {
		return strings.TrimSuffix(fmt.Sprintf("%.1f", float64(n)/1000), ".0") + "k"
	}
	return fmt.Sprint(n)
}

// hook appends the meter line as a trailing user message of the outgoing request.
// Nothing is added before the first call has reported usage.
func (m *meter) hook() *tn.Hooks {
	return &tn.Hooks{BeforeLLM: func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
		line := m.line()
		if line == "" {
			return nil, nil
		}
		out := append(append([]any{}, ev.Messages...), map[string]any{"role": "user", "content": line})
		return &tn.LLMOverride{Messages: out}, nil
	}}
}

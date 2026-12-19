// Package freehand is an OPT-IN harness style modelled on Microsoft's FreeHand: a
// short prompt, one shell tool, and a tool that lets the model prune its own
// history. It is a tn.Harness adapter: it runs over the HOST's client (HTTP or
// in-process) and the HOST's toolkit, appends to the host's system prompt, chains
// after the host's hooks, and registers bash as a normal toolkit tool so permission
// rules, BeforeTool/AfterTool and turn cancellation apply to it.
//
// By default the model sees exactly two tools, bash and history (plus any relay
// tools). The host's other builtins are dropped; every other host tool (MCP,
// custom, native, HTTP, A2A, media, skill) stays callable from bash through the
// tn-tool command (tn-tool list | help NAME | call NAME '<json>'), gated by the
// host's hooks like a model call. KeepTools restores the 0.32 surface.
//
//	c, err := freehand.Attach(hostClient, freehand.Options{AcknowledgeTrusted: true})
//	defer c.Close()                      // removes the tn-tool bridge
//	c.Run(ctx, "...", hostToolkit)       // MCP tools and skills reachable via tn-tool
package freehand

import (
	"bytes"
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
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// OneToolPrompt is the default freehand prompt (SPEC §8D ONE_TOOL, byte-pinned).
// The tools line and skills section follow it when the run has bridged tools or
// described skills.
const OneToolPrompt = `You have one tool, bash, for a shell-like environment: run commands, write scripts, inspect and edit files. Each call is a fresh process, so keep state in files; set timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.`

// SkillsHeader opens the skills section of the default prompt (SPEC §8D SKILLS);
// one "- NAME: DESCRIPTION" line per described skill follows, in code-point order.
const SkillsHeader = `Skills (load one with tn-tool call skill '{"name":"NAME"}' before following it):`

// ToolsLine is the prompt line naming the n bridged tools (SPEC §8D TOOLS_LINE).
func ToolsLine(n int) string {
	return fmt.Sprintf("%d more tools are callable from bash: run tn-tool list to see them, tn-tool help NAME for one's input, and tn-tool call NAME '<json>' to call one.", n)
}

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

// MeterUsage is one model call's usage as the meter sees it.
type MeterUsage struct {
	Model            string
	ContextTokens    int
	PromptTokens     int
	CompletionTokens int
	CacheReadTokens  int
	CacheWriteTokens int
	CacheHitShare    float64
}

// MeterOptions turns on the per-turn meter line.
type MeterOptions struct {
	// Cost prices one call. Return ok=false when the price is unknown; the line
	// then says "cost n/a" (never 0).
	Cost func(MeterUsage) (usd float64, ok bool)
}

// Options configures the adapter.
type Options struct {
	// Client is used only by the deprecated NewClient (the stand-alone client
	// config); the adapter ignores it, the host brings its own client.
	Client tn.ClientOptions
	// Dir is the working directory of bash ("" = the process's).
	Dir string
	// Shell is the command prefix the bash tool runs ("-c"-style); default
	// ["bash","-lc"]. Windows is unverified: set e.g. ["cmd","/C"] yourself.
	Shell []string
	// AcknowledgeTrusted silences the one-time trusted-mode warning. It does NOT
	// bypass any gate: bash is a normal tool and every host rule still applies. It
	// does not silence the separate notice New prints (once per process) when no
	// Hooks is set, that tn-tool calls pass no hooks: that is a missing gate, fixed
	// by Attach or Hooks, not acknowledged away.
	AcknowledgeTrusted bool
	// Prompt overrides the freehand prompt text; PromptMode places it (default
	// append). By default it replaces OneToolPrompt only: the tools line and the
	// skills section are still added.
	Prompt     string
	PromptMode PromptMode
	// KeepTools restores the 0.32 surface: every host tool stays a model tool, bash
	// replaces the builtin bash, history is added, no tn-tool bridge, and the core
	// skills catalog is sent as without a harness.
	KeepTools bool
	// HideOtherBuiltins drops the toolkit's other built-in tools under KeepTools
	// (MCP tools, skills and custom tools are kept).
	//
	// Deprecated: the default surface already drops them; only KeepTools reads it.
	HideOtherBuiltins bool
	// Hooks gate calls made through tn-tool (BeforeTool, then the tool, then
	// AfterTool; ids <bash call id>.<n>, ParentID the bash call id). Attach uses the
	// host client's hooks; a non-nil Hooks overrides them. With neither, tn-tool
	// calls run directly.
	Hooks *tn.Hooks
	// PruneEveryTurns batches history drops: they are applied at most once per this
	// many model calls (0 = 4; 1 = next call).
	PruneEveryTurns int
	// OnPrune is told which ids were actually stubbed when a batch applies.
	OnPrune func(PruneEvent)
	// Meter, when set, adds one line per turn (context used, cache-hit share, cost)
	// built from the previous call's llm metric event.
	Meter *MeterOptions
	// KeepHostCompaction leaves the host's CompactOnOverflow and StopRecovery on
	// (by default freehand turns them off: the model manages its own context).
	KeepHostCompaction bool
	// MaxTurns is suggested when the host set none; a host MaxTurns always wins.
	MaxTurns int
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
	meter   *meter

	mu        sync.Mutex
	bridge    *bridge
	bridgeErr error        // set once the bridge failed to start
	hostHooks *tn.Hooks    // the host client's, set by Attach
	seq       atomic.Int64 // numbers bridged calls (<parent>.<n>), per adapter
	fallback  sync.Once    // one warning when the bridge cannot start
}

// Compile-time check that Adapter is a harness.
var _ tn.Harness = (*Adapter)(nil)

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
// nil (Attach, which takes the host client's hooks, does not print it), whatever
// AcknowledgeTrusted says.
const HooksNotice = "toolnexus/freehand: calls made through tn-tool do not pass hooks: use Attach or set Hooks"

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
	a := &Adapter{o: o, shell: shell, history: NewHistory(every, o.OnPrune)}
	hooks := []*tn.Hooks{a.history.Hook()}
	if o.Meter != nil {
		a.meter = &meter{cost: o.Meter.Cost}
		hooks = append(hooks, a.meter.hook())
	}
	a.hooks = tn.ChainHooks(hooks...)
	return a, nil
}

// Attach is New + c.WithHarness: the host's client with freehand layered on. Calls
// made through tn-tool pass c's hooks (Options.Hooks overrides).
func Attach(c *tn.Client, o Options) (*tn.Client, error) {
	a, err := newAdapter(o)
	if err != nil {
		return nil, err
	}
	a.hostHooks = c.Hooks()
	a.warn()
	return c.WithHarness(a), nil
}

// bridgeHooks are the hooks a tn-tool call passes.
func (a *Adapter) bridgeHooks() *tn.Hooks {
	if a.o.Hooks != nil {
		return a.o.Hooks
	}
	return a.hostHooks
}

// Tools builds the building blocks without an adapter: the bash tool for o and the
// history tool of h (h may be shared with HistoryHook(h)).
func Tools(o Options, h *History) []tn.Tool {
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	return []tn.Tool{bashTool(o.Dir, shell, nil, nil), h.Tool()}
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

// bashTool is the shell tool. With a bridge and a non-empty set, every command gets
// the tn-tool directory on PATH (prepended in the command itself too, since a login
// shell's profile may reset PATH) and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN in its env.
func bashTool(dir string, shell []string, br *bridge, set *toolSet) tn.Tool {
	return tn.Tool{Name: "bash", Source: tn.SourceCustom, Description: "Run a shell command; returns combined stdout/stderr.",
		InputSchema: tn.JSONSchema{"type": "object", "required": []string{"command"}, "properties": map[string]any{
			"command": map[string]any{"type": "string"}, "timeout_seconds": map[string]any{"type": "number"}}},
		Execute: func(a map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
			secs := 120.0
			if v, ok := a["timeout_seconds"].(float64); ok && v > 0 {
				secs = v
			}
			parent := context.Background()
			if tc != nil && tc.Ctx != nil {
				parent = tc.Ctx
			}
			ctx, cancel := context.WithTimeout(parent, time.Duration(secs*float64(time.Second)))
			defer cancel()
			command := fmt.Sprint(a["command"])
			var env []string
			if br != nil && set != nil {
				callID := "bash"
				if tc != nil && tc.CallID != "" {
					callID = tc.CallID
				}
				token, leave := br.enter(ctx, set, callID)
				defer leave()
				env = append(os.Environ(), "TOOLNEXUS_BRIDGE="+br.dir, "TOOLNEXUS_CALL_ID="+callID, "TOOLNEXUS_RUN="+token,
					"PATH="+br.dir+string(os.PathListSeparator)+os.Getenv("PATH"))
				if posixShell(shell[0]) {
					command = `PATH="$TOOLNEXUS_BRIDGE:$PATH"; export PATH; ` + command
				}
			}
			cmd := exec.CommandContext(ctx, shell[0], append(append([]string{}, shell[1:]...), command)...)
			cmd.Dir = dir
			cmd.Env = env
			confine(cmd)
			var buf bytes.Buffer
			cmd.Stdout, cmd.Stderr = &buf, &buf
			err := cmd.Run()
			out := buf.String()
			if err != nil {
				if parent.Err() != nil {
					return tn.ToolResult{Output: out + "\n[cancelled]", IsError: true}, nil
				}
				return tn.ToolResult{Output: out + "\n[exit: " + err.Error() + "]"}, nil
			}
			return tn.ToolResult{Output: out}, nil
		}}
}

// Tools implements tn.Harness. By default the result offers exactly bash then
// history, plus base's relay tools (the host executes those, so they cannot run in
// a shell). Builtins other than bash are dropped; every other tool of base is
// bridged: reachable from bash through tn-tool, not offered to the model. The
// result also carries the run's system prompt (one-tool text, tools line, skills
// section) in place of the core skills catalog. With KeepTools it is the 0.32
// mapping. base (may be nil) is not modified.
func (a *Adapter) Tools(base *tn.Toolkit) *tn.Toolkit {
	if a.o.KeepTools {
		return a.keepTools(base)
	}
	var bashHints *tn.ToolHints
	var relays, bridged []tn.Tool
	for _, t := range base.Tools() {
		switch {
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
	if len(bridged) > 0 {
		var err error
		if br, err = a.ensureBridge(); err != nil {
			a.fallback.Do(func() {
				fmt.Fprintf(os.Stderr, "toolnexus/freehand: %v; offering the host tools as model tools (KeepTools) instead\n", err)
			})
			return a.fallbackTools(base)
		}
		set = newToolSet(base, bridged)
	}
	bash := bashTool(a.o.Dir, a.shell, br, set)
	bash.Hints = bashHints
	out := base.MapTools(func(t tn.Tool) (tn.Tool, bool) { return t, false })
	out.Register(bash, a.history.Tool())
	out.Register(relays...)
	core := a.coreText()
	full := core
	if len(bridged) > 0 {
		full += "\n\n" + ToolsLine(len(bridged))
	}
	if sk := skillsSection(base, set); sk != "" {
		full += "\n\n" + sk
	}
	mode := a.o.PromptMode
	out.SetSystemPrompt(func(system string) string { return splice(system, core, full, mode) })
	return out
}

// skillsSection lists the described skills, when the skill tool is bridged.
func skillsSection(base *tn.Toolkit, set *toolSet) string {
	if set == nil {
		return ""
	}
	if t, ok := set.byKey["skill"]; !ok || t.Source != tn.SourceSkill {
		return ""
	}
	lines := []string{}
	for _, s := range base.Skills() { // sorted by name, byte-wise (= code points)
		if s.Description != "" {
			lines = append(lines, "- "+s.Name+": "+s.Description)
		}
	}
	if len(lines) == 0 {
		return ""
	}
	return SkillsHeader + "\n" + strings.Join(lines, "\n")
}

// splice puts the run's full freehand prompt where Prompt placed the core text.
// system is the client's SystemPrompt (the host's, joined by Prompt).
func splice(system, core, full string, mode PromptMode) string {
	switch {
	case core == full:
		return system
	case strings.Contains(system, core):
		return swapCore(system, core, full, mode)
	case system == "":
		return full
	}
	return system + "\n\n" + full[len(core):]
}

// fallbackTools is the KeepTools surface for a run whose bridge could not start,
// with the KeepTools prompt (and the core skills catalog, as KeepTools sends it)
// in place of the one-tool text Prompt placed.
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

// coreText is the prompt text Prompt places: Options.Prompt, else OneToolPrompt
// (KeepTools: the 0.32 AdapterPrompt, or Prompt with HideOtherBuiltins).
func (a *Adapter) coreText() string {
	if a.o.Prompt != "" {
		return a.o.Prompt
	}
	if !a.o.KeepTools {
		return OneToolPrompt
	}
	if a.o.HideOtherBuiltins {
		return Prompt
	}
	return AdapterPrompt
}

// Prompt implements tn.Harness. It places the core text; a run's tools line and
// skills section are added by the toolkit Tools returns.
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

// Hooks implements tn.Harness: the prune hook, then the meter.
func (a *Adapter) Hooks() *tn.Hooks { return a.hooks }

// ClientOverrides implements tn.Harness.
func (a *Adapter) ClientOverrides() *tn.ClientOverrides {
	ov := &tn.ClientOverrides{DisableCompaction: !a.o.KeepHostCompaction, DisableStopRecovery: !a.o.KeepHostCompaction, MaxTurns: a.o.MaxTurns}
	if a.meter != nil {
		ov.OnMetric = a.meter.observe
	}
	return ov
}

// Close implements tn.Harness: it stops the tn-tool bridge (cancelling in-flight
// calls) and removes its directory. Idempotent.
func (a *Adapter) Close() error {
	a.mu.Lock()
	br := a.bridge
	a.bridge = nil
	a.mu.Unlock()
	if br == nil {
		return nil
	}
	return br.close()
}

// meter keeps the previous llm call's usage and renders the one-line meter.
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

// hook appends the meter line as a trailing user message of the outgoing request
// only (never stored), so the cached prefix is untouched. Nothing is added before
// the first call has reported usage.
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

// Package freehand is an OPT-IN harness style modelled on Microsoft's FreeHand: a
// short prompt, a shell tool, and a tool that lets the model prune its own history.
// It is a tn.Harness adapter: it runs over the HOST's client (HTTP or in-process)
// and the HOST's toolkit, appends to the host's system prompt, chains after the
// host's hooks, and registers bash as a normal toolkit tool so permission rules,
// BeforeTool/AfterTool and turn cancellation apply to it.
//
//	h, err := freehand.New(freehand.Options{AcknowledgeTrusted: true})
//	client = client.WithHarness(h)       // host client, hooks and prompt intact
//	client.Run(ctx, "...", hostToolkit)  // MCP tools and skills stay callable
package freehand

import (
	"bytes"
	"context"
	"fmt"
	"math"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// Prompt is the text used when HideOtherBuiltins makes bash the model's only
// built-in tool (true FreeHand).
const Prompt = `You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.`

// AdapterPrompt is the default text: it adds bash and history to whatever else the
// host provides, so it does not claim bash is the only tool.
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
	// bypass any gate: bash is a normal tool and every host rule still applies.
	AcknowledgeTrusted bool
	// Prompt overrides the freehand prompt text; PromptMode places it (default append).
	Prompt     string
	PromptMode PromptMode
	// HideOtherBuiltins drops the toolkit's other built-in tools (true FreeHand: one
	// tool). MCP tools, skills and custom tools are kept.
	HideOtherBuiltins bool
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
	once    sync.Once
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
func New(o Options) (*Adapter, error) {
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	if _, err := exec.LookPath(shell[0]); err != nil {
		return nil, &ShellMissingError{Shell: shell[0], Err: err}
	}
	if !o.AcknowledgeTrusted {
		warned.Do(func() {
			fmt.Fprintln(os.Stderr, "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set AcknowledgeTrusted to silence.")
		})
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

// Attach is New + c.WithHarness: the host's client with freehand layered on.
func Attach(c *tn.Client, o Options) (*tn.Client, error) {
	a, err := New(o)
	if err != nil {
		return nil, err
	}
	return c.WithHarness(a), nil
}

// Tools builds the building blocks without an adapter: the bash tool for o and the
// history tool of h (h may be shared with HistoryHook(h)).
func Tools(o Options, h *History) []tn.Tool {
	shell := o.Shell
	if len(shell) == 0 {
		shell = []string{"bash", "-lc"}
	}
	return []tn.Tool{bashTool(o.Dir, shell), h.Tool()}
}

func bashTool(dir string, shell []string) tn.Tool {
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
			cmd := exec.CommandContext(ctx, shell[0], append(append([]string{}, shell[1:]...), fmt.Sprint(a["command"]))...)
			cmd.Dir = dir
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

// Tools implements tn.Harness: base (may be nil) with bash replacing the builtin
// bash in place (keeping its hints, so rules keyed on the name still apply) or
// added when absent, plus history. base is not modified.
func (a *Adapter) Tools(base *tn.Toolkit) *tn.Toolkit {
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

// Prompt implements tn.Harness.
func (a *Adapter) Prompt(base string) string {
	p := a.o.Prompt
	if p == "" {
		p = AdapterPrompt
		if a.o.HideOtherBuiltins {
			p = Prompt
		}
	}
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

// Close implements tn.Harness; it is idempotent and holds nothing to release.
func (a *Adapter) Close() error { a.once.Do(func() {}); return nil }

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

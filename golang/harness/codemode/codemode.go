// Package codemode is an OPT-IN harness style: the model sees only REPL and Poll.
// Inside REPL every tool of the host's toolkit is an async function ops.<name>(args);
// scripts keep their top-level declarations between calls, can fan out with
// Promise.all and can be detached and collected with Poll.
//
// It is a tn.Harness adapter over a coderuntime.CodeRuntime (node or bun, one shared
// protocol-v1 driver), registered as "codemode". It never replaces the host's hooks
// or system prompt. Scripts run with the engine's full authority (node and bun are
// not sandboxes).
//
//	h, err := codemode.New(codemode.Options{Runtime: "auto", InnerHooks: true, Hooks: hostHooks, AcknowledgeTrusted: true})
//	client = client.WithHarness(h)
//	defer client.Close() // kills the engine children
package codemode

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/coderuntime"
)

// Options configure the adapter.
type Options struct {
	// Runtime selects the engine: "node", "bun" or "auto" (node, then bun; default).
	Runtime string
	// ScriptTimeout caps one script (default 120s). The clock pauses while a Waiting
	// operation is outstanding; a host watchdog enforces it even on a synchronous
	// infinite loop by killing the engine child.
	ScriptTimeout time.Duration
	// AcknowledgeTrusted silences the one-time trusted-mode warning.
	AcknowledgeTrusted bool
	// InnerHooks routes every inner ops call through Hooks.BeforeTool/AfterTool (and so
	// the host's permission gate), with the REPL call as ParentID. Off by default: inner
	// calls then run the toolkit directly with no hook overhead.
	InnerHooks bool
	// Hooks are the host's hooks, used for inner calls when InnerHooks is on. (A
	// harness is not handed the host's hooks, so pass the same set you gave the client.)
	Hooks *tn.Hooks
	// Tools, when set, lets the system prompt list the available operations; without
	// it the list is carried by the REPL tool description, built per run from the
	// toolkit the loop hands over.
	Tools *tn.Toolkit
	// MaxTurns is a suggested turn cap, used only when the host left MaxTurns at 0.
	MaxTurns int
	// StateDir overrides the toolnexus state directory (driver copy, process ledger).
	StateDir string
	// CodeRuntime injects a ready runtime (tests, custom engines); Runtime is ignored.
	CodeRuntime coderuntime.CodeRuntime

	// Node is the engine binary, default "node".
	//
	// Deprecated: use Runtime. It overrides the binary used for the selected engine.
	Node string
	// Client is the model client configuration used by the deprecated NewClient.
	//
	// Deprecated: layer the adapter on your own client with client.WithHarness.
	Client tn.ClientOptions
}

var warned sync.Once

// Adapter is the codemode tn.Harness.
type Adapter struct {
	o     Options
	rt    coderuntime.CodeRuntime
	ownRT bool

	mu      sync.Mutex
	base    *tn.Toolkit
	tools   map[string]tn.Tool
	opKey   string
	sess    coderuntime.Session
	pending []string
	// finished holds the output of a detach=true script that completed before the
	// engine could hand back a handle; Poll delivers it like any other.
	finished map[string]string
	inner    int64
	closed   bool
}

var _ tn.Harness = (*Adapter)(nil)

func init() {
	_ = tn.RegisterHarness("codemode", tn.HarnessAPI, func(cfg any) (tn.Harness, error) {
		switch v := cfg.(type) {
		case nil:
			return New(Options{})
		case Options:
			return New(v)
		case *Options:
			return New(*v)
		}
		return nil, fmt.Errorf("toolnexus/codemode: config must be codemode.Options, got %T", cfg)
	})
}

// New builds the adapter. The engine is resolved and version-checked here, so a missing
// or too-old node/bun fails now with *coderuntime.RuntimeUnavailableError, not on the
// model's first call. The child itself is spawned on the first REPL call. A quiet sweep
// kills children left by dead hosts.
func New(o Options) (*Adapter, error) {
	if !o.AcknowledgeTrusted {
		warned.Do(func() {
			msg := "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority"
			if o.InnerHooks {
				msg += "; inner ops calls pass BeforeTool/AfterTool (InnerHooks)"
			} else {
				msg += "; calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating, only the outer REPL call does (set InnerHooks to route them)"
			}
			fmt.Fprintln(os.Stderr, msg+". Set AcknowledgeTrusted to silence.")
		})
	}
	a := &Adapter{o: o, tools: map[string]tn.Tool{}}
	if o.CodeRuntime != nil {
		a.rt = o.CodeRuntime
	} else {
		if o.Node != "" && o.Runtime == "" {
			o.Runtime = "node"
		}
		rt, err := coderuntime.New(o.Runtime, coderuntime.Config{StateDir: o.StateDir, DefaultTimeout: o.ScriptTimeout, Command: o.Node})
		if err != nil {
			return nil, err
		}
		a.rt, a.ownRT = rt, true
		coderuntime.SweepQuiet(o.StateDir)
	}
	if o.Tools != nil {
		a.setBase(o.Tools)
	}
	return a, nil
}

// Runtime is the resolved engine (name and version), for diagnostics.
func (a *Adapter) Runtime() coderuntime.CodeRuntime { return a.rt }

func (a *Adapter) setBase(tk *tn.Toolkit) {
	m := map[string]tn.Tool{}
	if tk != nil {
		for _, t := range tk.Tools() {
			if t.Name != "REPL" && t.Name != "Poll" {
				m[t.Name] = t
			}
		}
	}
	a.mu.Lock()
	a.base, a.tools = tk, m
	a.mu.Unlock()
}

func (a *Adapter) names() []string {
	a.mu.Lock()
	defer a.mu.Unlock()
	n := make([]string, 0, len(a.tools))
	for k := range a.tools {
		n = append(n, k)
	}
	sort.Strings(n)
	return n
}

// signature renders one operation as name(a, b?) from its input schema.
func signature(t tn.Tool) string {
	props, _ := t.InputSchema["properties"].(map[string]any)
	req := map[string]bool{}
	switch r := t.InputSchema["required"].(type) {
	case []string:
		for _, x := range r {
			req[x] = true
		}
	case []any:
		for _, x := range r {
			if s, ok := x.(string); ok {
				req[s] = true
			}
		}
	}
	var keys []string
	for k := range props {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	var parts []string
	for _, k := range keys { // required first, then optional, each sorted
		if req[k] {
			parts = append(parts, k)
		}
	}
	for _, k := range keys {
		if !req[k] {
			parts = append(parts, k+"?")
		}
	}
	s := t.Name + "({" + strings.Join(parts, ", ") + "})"
	if d := firstLine(t.Description); d != "" {
		s += " - " + d
	}
	return s
}

func firstLine(s string) string {
	s = strings.TrimSpace(s)
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		s = s[:i]
	}
	if len(s) > 100 {
		s = s[:100] + "..."
	}
	return s
}

func (a *Adapter) opList() string {
	a.mu.Lock()
	ts := make([]tn.Tool, 0, len(a.tools))
	for _, t := range a.tools {
		ts = append(ts, t)
	}
	a.mu.Unlock()
	sort.Slice(ts, func(i, j int) bool { return ts[i].Name < ts[j].Name })
	var lines []string
	for _, t := range ts {
		lines = append(lines, "- ops."+signature(t))
	}
	return strings.Join(lines, "\n")
}

const promptText = `You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns "error: <message>".`

// Prompt implements tn.Harness: appended to the host's prompt, never replacing it.
func (a *Adapter) Prompt(base string) string {
	p := promptText
	if a.o.Tools != nil {
		p += "\n\nOperations:\n" + a.opList()
	}
	if base == "" {
		return p
	}
	return base + "\n\n" + p
}

// Hooks implements tn.Harness; codemode adds none (inner hooks use Options.Hooks).
func (a *Adapter) Hooks() *tn.Hooks { return nil }

// ClientOverrides implements tn.Harness.
func (a *Adapter) ClientOverrides() *tn.ClientOverrides {
	return &tn.ClientOverrides{MaxTurns: a.o.MaxTurns}
}

// Tools implements tn.Harness: the model sees REPL and Poll only; base's tools become
// operations inside scripts. base is not modified.
func (a *Adapter) Tools(base *tn.Toolkit) *tn.Toolkit {
	if base != nil {
		a.setBase(base)
	}
	out := base.MapTools(func(tn.Tool) (tn.Tool, bool) { return tn.Tool{}, false })
	out.Register(a.replTool(), a.pollTool())
	return out
}

// Close kills the engine children and releases the runtime. Idempotent.
func (a *Adapter) Close() error {
	a.mu.Lock()
	if a.closed {
		a.mu.Unlock()
		return nil
	}
	a.closed = true
	sess := a.sess
	a.sess = nil
	a.mu.Unlock()
	var first error
	if sess != nil {
		first = sess.Close()
	}
	if a.ownRT {
		if err := a.rt.Close(); err != nil && first == nil {
			first = err
		}
	}
	return first
}

type parentKey struct{}

// session returns the live session, opening it (or reopening after a lost one) and
// teaching it the current operation set.
func (a *Adapter) session(ctx context.Context) (coderuntime.Session, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		return nil, errors.New("codemode: harness is closed")
	}
	key := strings.Join(a.namesLocked(), "\x00")
	if a.sess == nil {
		s, err := a.rt.Open(ctx, a.opsLocked(), coderuntime.SessionOptions{})
		if err != nil {
			return nil, err
		}
		a.sess, a.opKey = s, key
		return s, nil
	}
	if key != a.opKey {
		if err := a.sess.SetOperations(ctx, a.opsLocked()); err != nil {
			return nil, err
		}
		a.opKey = key
	}
	return a.sess, nil
}

func (a *Adapter) namesLocked() []string {
	n := make([]string, 0, len(a.tools))
	for k := range a.tools {
		n = append(n, k)
	}
	sort.Strings(n)
	return n
}

func (a *Adapter) opsLocked() []coderuntime.Operation {
	var ops []coderuntime.Operation
	for _, n := range a.namesLocked() {
		t := a.tools[n]
		ops = append(ops, coderuntime.Operation{Name: n, Description: t.Description, Schema: t.InputSchema, Handler: a.handler(n)})
	}
	return ops
}

func (a *Adapter) dropSession(lost coderuntime.Session) {
	a.mu.Lock()
	if a.sess == lost {
		a.sess, a.pending = nil, nil
	}
	a.mu.Unlock()
	if lost != nil {
		_ = lost.Close()
	}
}

// handler runs one operation: through the host's hooks when InnerHooks is on,
// directly on the toolkit otherwise.
func (a *Adapter) handler(name string) func(context.Context, coderuntime.CallInfo, map[string]any) (any, error) {
	return func(ctx context.Context, _ coderuntime.CallInfo, args map[string]any) (any, error) {
		a.mu.Lock()
		base, tool := a.base, a.tools[name]
		a.mu.Unlock()
		if base == nil {
			return nil, fmt.Errorf("operation %q: no toolkit", name)
		}
		var res tn.ToolResult
		var err error
		if a.o.InnerHooks && a.o.Hooks != nil {
			res, err = a.viaHooks(ctx, base, tool, name, args)
		} else {
			res, err = base.Execute(ctx, name, args)
		}
		if err != nil {
			return nil, err
		}
		if res.IsError {
			return nil, errors.New(res.Output)
		}
		return res.Output, nil
	}
}

func (a *Adapter) viaHooks(ctx context.Context, base *tn.Toolkit, tool tn.Tool, name string, args map[string]any) (tn.ToolResult, error) {
	h := a.o.Hooks
	parent, _ := ctx.Value(parentKey{}).(string)
	if parent == "" {
		parent = "repl"
	}
	a.mu.Lock()
	a.inner++
	id := fmt.Sprintf("%s.%d", parent, a.inner)
	a.mu.Unlock()
	if h.BeforeTool != nil {
		ov, err := h.BeforeTool(ctx, tn.BeforeToolEvent{Name: name, Args: args, ID: id, ParentID: parent, Hints: tool.Hints})
		if err != nil {
			return tn.ToolResult{}, err
		}
		if ov != nil {
			if ov.Result != nil {
				return *ov.Result, nil // denied or answered by the gate; AfterTool does not run
			}
			if ov.Args != nil {
				args = ov.Args
			}
		}
	}
	res, err := base.Execute(ctx, name, args)
	if err != nil {
		return res, err
	}
	if h.AfterTool != nil {
		ov, err := h.AfterTool(ctx, tn.AfterToolEvent{Name: name, Args: args, Result: res, ID: id, ParentID: parent})
		if err != nil {
			return res, err
		}
		if ov != nil && ov.Result != nil {
			res = *ov.Result
		}
	}
	return res, nil
}

func (a *Adapter) replTool() tn.Tool {
	desc := "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll."
	if a.o.Tools == nil {
		a.mu.Lock()
		have := len(a.tools) > 0
		a.mu.Unlock()
		if have {
			desc += " Operations:\n" + a.opList()
		}
	}
	return tn.Tool{Name: "REPL", Source: tn.SourceCustom, Description: desc,
		InputSchema: tn.JSONSchema{"type": "object", "required": []string{"code"}, "properties": map[string]any{
			"code": map[string]any{"type": "string"}, "detach": map[string]any{"type": "boolean"}}},
		Execute: a.execREPL}
}

func ctxOf(tc *tn.ToolContext) (context.Context, string) {
	ctx, id := context.Background(), ""
	if tc != nil {
		if tc.Ctx != nil {
			ctx = tc.Ctx
		}
		id = tc.CallID
	}
	return ctx, id
}

func (a *Adapter) execREPL(args map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
	ctx, callID := ctxOf(tc)
	ctx = context.WithValue(ctx, parentKey{}, callID)
	code := fmt.Sprint(args["code"])
	detach, _ := args["detach"].(bool)
	s, err := a.session(ctx)
	if err != nil {
		return tn.ToolResult{Output: "error: " + err.Error(), IsError: true}, nil
	}
	res, err := s.Run(ctx, code, coderuntime.RunOptions{Timeout: a.o.ScriptTimeout, Detach: detach})
	if err != nil {
		var lost *coderuntime.SessionLostError
		switch {
		case errors.As(err, &lost):
			a.dropSession(s)
			msg := "error: " + lost.Reason
			if lost.Timeout {
				msg = "error: script timed out (" + lost.Reason + ")"
			}
			return tn.ToolResult{Output: msg + "; the session state was lost", IsError: true}, nil
		case ctx.Err() != nil:
			return tn.ToolResult{Output: "[cancelled]", IsError: true}, nil
		}
		return tn.ToolResult{Output: "error: " + err.Error(), IsError: true}, nil
	}
	if detach {
		a.mu.Lock()
		a.pending = append(a.pending, res.Handle)
		if !res.Detached {
			if a.finished == nil {
				a.finished = map[string]string{}
			}
			a.finished[res.Handle] = format(res)
		}
		a.mu.Unlock()
		return tn.ToolResult{Output: fmt.Sprintf("script %s detached; call Poll", res.Handle)}, nil
	}
	return tn.ToolResult{Output: format(res), IsError: res.Status != "done"}, nil
}

func format(r coderuntime.RunResult) string {
	var b strings.Builder
	for _, e := range r.Events {
		b.WriteString(e + "\n")
	}
	switch r.Status {
	case "done":
		if r.Value != nil {
			if s, ok := r.Value.(string); ok {
				b.WriteString(s + "\n")
			} else if j, err := json.Marshal(r.Value); err == nil {
				b.WriteString(string(j) + "\n")
			}
		}
	case "check":
		b.WriteString("error: check failed\n")
		for _, d := range r.Diagnostics {
			b.WriteString(d.String() + "\n")
		}
	case "timeout":
		b.WriteString("error: script timed out\n")
	case "cancelled":
		b.WriteString("error: cancelled\n")
	default:
		msg := r.Error
		if msg == "" {
			msg = r.Status
		}
		b.WriteString("error: " + msg + "\n")
	}
	out := strings.TrimSpace(b.String())
	if out == "" {
		return "(no output)"
	}
	return out
}

func (a *Adapter) pollTool() tn.Tool {
	return tn.Tool{Name: "Poll", Source: tn.SourceCustom, Description: "Wait for detached scripts to finish and return their output.",
		InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{
			"handle": map[string]any{"type": "string", "description": "one script (default: all detached scripts)"},
			"wait":   map[string]any{"type": "boolean", "description": "wait for completion (default true); false returns what is available now"}}},
		Execute: a.execPoll}
}

func (a *Adapter) execPoll(args map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
	ctx, _ := ctxOf(tc)
	a.mu.Lock()
	s := a.sess
	handles := append([]string(nil), a.pending...)
	a.mu.Unlock()
	if h, _ := args["handle"].(string); h != "" {
		handles = []string{h}
	}
	wait := true
	if w, ok := args["wait"].(bool); ok {
		wait = w
	}
	if len(handles) == 0 {
		return tn.ToolResult{Output: "(no pending events)"}, nil
	}
	var lines []string
	for _, h := range handles {
		a.mu.Lock()
		out, fin := a.finished[h]
		delete(a.finished, h)
		a.mu.Unlock()
		if fin {
			a.forget(h)
			lines = append(lines, fmt.Sprintf("script %s: %s", h, out))
			continue
		}
		if s == nil {
			a.forget(h)
			continue
		}
		var r coderuntime.RunResult
		for {
			var err error
			w := time.Duration(0)
			if wait {
				w = 5 * time.Second
			}
			r, err = s.Poll(ctx, h, w)
			if err != nil {
				var lost *coderuntime.SessionLostError
				if errors.As(err, &lost) {
					a.dropSession(s)
					return tn.ToolResult{Output: "error: " + lost.Reason + "; the session state was lost", IsError: true}, nil
				}
				if ctx.Err() != nil {
					return tn.ToolResult{Output: "[cancelled]", IsError: true}, nil
				}
				lines = append(lines, fmt.Sprintf("script %s: error: %v", h, err))
				a.forget(h)
				r = coderuntime.RunResult{}
				break
			}
			if r.Done || !wait {
				break
			}
		}
		if r.Handle == "" {
			continue
		}
		if !r.Done { // wait=false peek at a script still running
			if len(r.Events) > 0 {
				lines = append(lines, fmt.Sprintf("script %s (running): %s", h, strings.Join(r.Events, "\n")))
			}
			continue
		}
		a.forget(h)
		lines = append(lines, fmt.Sprintf("script %s: %s", h, formatPoll(r)))
	}
	if len(lines) == 0 {
		return tn.ToolResult{Output: "(no pending events)"}, nil
	}
	return tn.ToolResult{Output: strings.Join(lines, "\n")}, nil
}

func formatPoll(r coderuntime.RunResult) string {
	r.Done = true
	if r.Status != "done" && r.Error == "" {
		r.Error = r.Status
	}
	return format(r)
}

func (a *Adapter) forget(h string) {
	a.mu.Lock()
	for i, x := range a.pending {
		if x == h {
			a.pending = append(a.pending[:i], a.pending[i+1:]...)
			break
		}
	}
	a.mu.Unlock()
}

// Client is the stand-alone client the previous codemode API returned.
//
// Deprecated: build your own client and layer the adapter with client.WithHarness.
type Client struct {
	c  *tn.Client
	tk *tn.Toolkit
	a  *Adapter
}

// NewClient builds a client over o.Client with codemode layered on, exposing o.Tools
// inside scripts as ops.<name>.
//
// Deprecated: use New with client.WithHarness. Scripts now call ops.<name> (was
// tools.<name>) and print (was log).
func NewClient(o Options) (*Client, error) {
	if o.InnerHooks && o.Hooks == nil {
		o.Hooks = o.Client.Hooks
	}
	a, err := New(o)
	if err != nil {
		return nil, err
	}
	tk := o.Tools
	if tk == nil {
		if tk, err = tn.CreateToolkit(context.Background(), tn.Options{Builtins: false}); err != nil {
			a.Close()
			return nil, err
		}
	}
	return &Client{c: tn.CreateClient(o.Client).WithHarness(a), tk: tk, a: a}, nil
}

// Run executes one prompt against the wrapper's toolkit.
func (c *Client) Run(ctx context.Context, prompt string) (tn.RunResult, error) {
	return c.c.Run(ctx, prompt, c.tk)
}

// Close kills the engine children.
func (c *Client) Close() error { return c.c.Close() }

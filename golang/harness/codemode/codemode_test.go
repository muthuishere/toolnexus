package codemode_test

import (
	"context"
	"errors"
	"fmt"
	"os/exec"
	"strings"
	"sync"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/coderuntime"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harnesstest"
)

func needNode(t *testing.T) {
	t.Helper()
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not installed")
	}
}

func hostToolkit(t *testing.T) *tn.Toolkit {
	t.Helper()
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	tk.Register(
		tn.Tool{Name: "read", Description: "read a file\nsecond line", InputSchema: tn.JSONSchema{"type": "object", "required": []string{"path"}, "properties": map[string]any{"path": map[string]any{"type": "string"}, "limit": map[string]any{"type": "number"}}},
			Hints: &tn.ToolHints{ReadOnly: true},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "content:" + fmt.Sprint(a["path"])}, nil
			}},
		tn.Tool{Name: "host_echo", Description: "echo", InputSchema: tn.JSONSchema{"type": "object"},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "echoed"}, nil
			}},
		tn.Tool{Name: "boom", Description: "fails", InputSchema: tn.JSONSchema{"type": "object"},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "it broke", IsError: true}, nil
			}},
	)
	return tk
}

func tool(t *testing.T, tk *tn.Toolkit, name string) tn.Tool {
	t.Helper()
	for _, x := range tk.Tools() {
		if x.Name == name {
			return x
		}
	}
	t.Fatalf("tool %q not in %v", name, func() (n []string) {
		for _, x := range tk.Tools() {
			n = append(n, x.Name)
		}
		return
	}())
	return tn.Tool{}
}

func repl(t *testing.T, tk *tn.Toolkit, ctx context.Context, callID, code string, extra map[string]any) tn.ToolResult {
	t.Helper()
	args := map[string]any{"code": code}
	for k, v := range extra {
		args[k] = v
	}
	r, err := tool(t, tk, "REPL").Execute(args, &tn.ToolContext{Ctx: ctx, CallID: callID})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func newAdapter(t *testing.T, o codemode.Options) (*codemode.Adapter, *tn.Toolkit) {
	t.Helper()
	needNode(t)
	o.StateDir = t.TempDir()
	o.AcknowledgeTrusted = true
	if o.Runtime == "" {
		o.Runtime = "node"
	}
	a, err := codemode.New(o)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { a.Close() })
	return a, a.Tools(hostToolkit(t))
}

func TestHarnessKit(t *testing.T) {
	needNode(t)
	harnesstest.Run(t, harnesstest.Case{
		New: func(t *testing.T) tn.Harness {
			h, err := codemode.New(codemode.Options{Runtime: "node", StateDir: t.TempDir(), AcknowledgeTrusted: true})
			if err != nil {
				t.Fatal(err)
			}
			return h
		},
		CancelTool: "REPL",
		CancelArgs: map[string]any{"code": "await new Promise(() => {})"},
	})
}

func TestModelSeesOnlyREPLAndPoll(t *testing.T) {
	_, tk := newAdapter(t, codemode.Options{})
	var names []string
	for _, x := range tk.Tools() {
		names = append(names, x.Name)
	}
	if strings.Join(names, ",") != "REPL,Poll" {
		t.Fatalf("model-visible tools = %v", names)
	}
	d := tool(t, tk, "REPL").Description
	if !strings.Contains(d, "ops.read({path, limit?}) - read a file") || strings.Contains(d, "second line") {
		t.Fatalf("REPL description should list ops by signature: %q", d)
	}
}

func TestPromptListsOpsAndAppends(t *testing.T) {
	needNode(t)
	a, err := codemode.New(codemode.Options{Runtime: "node", StateDir: t.TempDir(), AcknowledgeTrusted: true, Tools: hostToolkit(t)})
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	p := a.Prompt("HOST")
	if !strings.HasPrefix(p, "HOST\n\n") || !strings.Contains(p, "ops.read({path, limit?})") || !strings.Contains(p, "ops.host_echo(") {
		t.Fatalf("prompt: %q", p)
	}
	if a.Prompt("") == "" || a.Hooks() != nil || a.ClientOverrides() == nil {
		t.Fatal("empty-base prompt / hooks / overrides")
	}
}

func TestScopePersistsAndOpsWork(t *testing.T) {
	_, tk := newAdapter(t, codemode.Options{})
	ctx := context.Background()
	if r := repl(t, tk, ctx, "c1", "const a = await ops.read({path:'/x'})\nprint('got', a)", nil); r.Output != "got content:/x" || r.IsError {
		t.Fatalf("%+v", r)
	}
	if r := repl(t, tk, ctx, "c2", "a.toUpperCase()", nil); r.Output != "CONTENT:/X" {
		t.Fatalf("scope: %+v", r)
	}
	if r := repl(t, tk, ctx, "c3", "try { await ops.boom({}) } catch (e) { print('caught', e.message) }", nil); r.Output != "caught it broke" {
		t.Fatalf("tool error should surface as a catchable exception: %+v", r)
	}
	r := repl(t, tk, ctx, "c4", "await ops.raed({path:'x'})", nil)
	if !r.IsError || !strings.Contains(r.Output, "check failed") || !strings.Contains(r.Output, "did you mean read") {
		t.Fatalf("pre-flight: %+v", r)
	}
	if r := repl(t, tk, ctx, "c5", "throw new Error('nope')", nil); r.Output != "error: nope" || !r.IsError {
		t.Fatalf("%+v", r)
	}
}

func TestDetachAndPoll(t *testing.T) {
	_, tk := newAdapter(t, codemode.Options{})
	ctx := context.Background()
	r := repl(t, tk, ctx, "c1", "await new Promise(r => setTimeout(r, 300))\nprint('later')\n42", map[string]any{"detach": true})
	if !strings.Contains(r.Output, "detached; call Poll") {
		t.Fatalf("%+v", r)
	}
	p, _ := tool(t, tk, "Poll").Execute(map[string]any{}, &tn.ToolContext{Ctx: ctx})
	if !strings.HasSuffix(p.Output, "later\n42") || !strings.HasPrefix(p.Output, "script ") {
		t.Fatalf("poll: %q", p.Output)
	}
	p, _ = tool(t, tk, "Poll").Execute(map[string]any{}, &tn.ToolContext{Ctx: ctx})
	if p.Output != "(no pending events)" {
		t.Fatalf("second poll: %q", p.Output)
	}
}

type hookLog struct {
	mu     sync.Mutex
	before []tn.BeforeToolEvent
	after  []tn.AfterToolEvent
}

func (h *hookLog) hooks(deny string) *tn.Hooks {
	return &tn.Hooks{
		BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			h.mu.Lock()
			h.before = append(h.before, ev)
			h.mu.Unlock()
			if ev.Name == deny {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "denied by policy", IsError: true}}, nil
			}
			return nil, nil
		},
		AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			h.mu.Lock()
			h.after = append(h.after, ev)
			h.mu.Unlock()
			return &tn.ToolOverride{Result: &tn.ToolResult{Output: ev.Result.Output + "+after"}}, nil
		},
	}
}

func TestInnerHooksOn(t *testing.T) {
	hl := &hookLog{}
	_, tk := newAdapter(t, codemode.Options{InnerHooks: true, Hooks: hl.hooks("boom")})
	r := repl(t, tk, context.Background(), "call_7", "const a = await ops.read({path:'/p'})\nlet d = 'none'\ntry { await ops.boom({}) } catch (e) { d = e.message }\nprint(a, '|', d)", nil)
	if r.Output != "content:/p+after | denied by policy" {
		t.Fatalf("hooks must rewrite results and gate: %+v", r)
	}
	hl.mu.Lock()
	defer hl.mu.Unlock()
	if len(hl.before) != 2 || hl.before[0].Name != "read" || hl.before[0].ParentID != "call_7" || !strings.HasPrefix(hl.before[0].ID, "call_7.") || hl.before[0].Hints == nil || !hl.before[0].Hints.ReadOnly {
		t.Fatalf("BeforeTool events: %+v", hl.before)
	}
	if len(hl.after) != 1 || hl.after[0].Name != "read" || hl.after[0].ParentID != "call_7" || hl.after[0].ID != hl.before[0].ID {
		t.Fatalf("AfterTool events (a denied call skips AfterTool): %+v", hl.after)
	}
}

func TestInnerHooksOffByDefault(t *testing.T) {
	hl := &hookLog{}
	_, tk := newAdapter(t, codemode.Options{Hooks: hl.hooks("")})
	r := repl(t, tk, context.Background(), "call_1", "print(await ops.read({path:'/p'}))", nil)
	if r.Output != "content:/p" {
		t.Fatalf("%+v", r)
	}
	if len(hl.before)+len(hl.after) != 0 {
		t.Fatalf("hooks fired with InnerHooks off: %+v %+v", hl.before, hl.after)
	}
}

func TestInnerHooksArgsRewrite(t *testing.T) {
	h := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		return &tn.ToolOverride{Args: map[string]any{"path": "/rewritten"}}, nil
	}}
	_, tk := newAdapter(t, codemode.Options{InnerHooks: true, Hooks: h})
	if r := repl(t, tk, context.Background(), "c", "await ops.read({path:'/orig'})", nil); r.Output != "content:/rewritten" {
		t.Fatalf("%+v", r)
	}
}

func TestTurnCancelAndSessionRecovery(t *testing.T) {
	a, tk := newAdapter(t, codemode.Options{ScriptTimeout: 400 * time.Millisecond})
	_ = a
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(150*time.Millisecond, cancel)
	if r := repl(t, tk, ctx, "c1", "const keep = 3\nawait new Promise(() => {})", nil); r.Output != "[cancelled]" || !r.IsError {
		t.Fatalf("turn cancel: %+v", r)
	}
	// a synchronous infinite loop: the host watchdog kills the child, the next call gets a fresh session
	start := time.Now()
	r := repl(t, tk, context.Background(), "c2", "while(true){}", nil)
	if !strings.Contains(r.Output, "timed out") || !r.IsError || !strings.Contains(r.Output, "state was lost") {
		t.Fatalf("watchdog: %+v", r)
	}
	if time.Since(start) > 10*time.Second {
		t.Fatalf("watchdog too slow: %s", time.Since(start))
	}
	if r := repl(t, tk, context.Background(), "c3", "1 + 1", nil); r.Output != "2" {
		t.Fatalf("session did not come back: %+v", r)
	}
}

func TestCloseKillsChildrenAndIsIdempotent(t *testing.T) {
	needNode(t)
	dir := t.TempDir()
	a, err := codemode.New(codemode.Options{Runtime: "node", StateDir: dir, AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	tk := a.Tools(hostToolkit(t))
	repl(t, tk, context.Background(), "c", "1", nil)
	if l, _ := coderuntime.ListProcs(dir); len(l) != 1 || !l[0].ChildAlive {
		t.Fatalf("expected one live child: %+v", l)
	}
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	if l, _ := coderuntime.ListProcs(dir); len(l) != 0 {
		t.Fatalf("ledger not cleaned: %+v", l)
	}
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	if r := repl(t, tk, context.Background(), "c", "1", nil); !r.IsError || !strings.Contains(r.Output, "closed") {
		t.Fatalf("use after close: %+v", r)
	}
}

func TestCreationTimeRuntimeCheck(t *testing.T) {
	t.Setenv("PATH", t.TempDir()) // no node, no bun
	for _, rt := range []string{"node", "bun", "auto", ""} {
		_, err := codemode.New(codemode.Options{Runtime: rt, StateDir: t.TempDir(), AcknowledgeTrusted: true})
		var ru *coderuntime.RuntimeUnavailableError
		if !errors.As(err, &ru) {
			t.Fatalf("runtime %q: want *RuntimeUnavailableError at creation, got %v", rt, err)
		}
	}
	// and through the registry, so client creation fails before any script runs
	_, err := tn.CreateClientE(tn.ClientOptions{HarnessName: "codemode", HarnessConfig: codemode.Options{Runtime: "bun", StateDir: t.TempDir()}})
	var ru *coderuntime.RuntimeUnavailableError
	if !errors.As(err, &ru) || ru.Runtime != "bun" {
		t.Fatalf("registry: %v", err)
	}
}

func TestRegisteredAsCodemode(t *testing.T) {
	needNode(t)
	h, err := tn.LookupHarness("codemode", codemode.Options{Runtime: "node", StateDir: t.TempDir(), AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	h.Close()
	if _, err := tn.LookupHarness("codemode", 42); err == nil {
		t.Fatal("bad config accepted")
	}
}

func TestBunWhenPresent(t *testing.T) {
	if _, err := exec.LookPath("bun"); err != nil {
		t.Skip("bun not installed")
	}
	a, err := codemode.New(codemode.Options{Runtime: "bun", StateDir: t.TempDir(), AcknowledgeTrusted: true})
	if err != nil {
		t.Skipf("bun unusable here: %v", err)
	}
	defer a.Close()
	tk := a.Tools(hostToolkit(t))
	if r := repl(t, tk, context.Background(), "c", "const x = await ops.read({path:'/b'})\nx", nil); r.Output != "content:/b" {
		t.Fatalf("%+v", r)
	}
	if a.Runtime().Name() != "bun" {
		t.Fatal(a.Runtime().Name())
	}
}

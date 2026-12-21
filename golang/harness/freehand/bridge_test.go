//go:build !windows

package freehand_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// helloDesc is the shared fixture skill's description (examples/skills/hello-world).
const helloDesc = "A tiny example skill. Use when you want to see how skill loading (progressive disclosure) works end to end."

type probe struct {
	mu        sync.Mutex
	ran       []string
	cancelled atomic.Bool
	started   chan struct{}
	once      sync.Once
}

func (p *probe) mark(n string) {
	p.mu.Lock()
	p.ran = append(p.ran, n)
	p.mu.Unlock()
}

func (p *probe) did(n string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, r := range p.ran {
		if r == n {
			return true
		}
	}
	return false
}

// examplesKit is the shared examples toolkit: default builtins, the hello-world
// skill and MCP-sourced tools (registered with Source mcp, so the test needs no
// MCP server or network).
func examplesKit(t *testing.T, p *probe) *tn.Toolkit {
	t.Helper()
	skills, _ := filepath.Abs("../../../examples/skills")
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{SkillsDir: []string{skills}})
	if err != nil {
		t.Fatal(err)
	}
	ro := true
	tk.Register(
		tn.Tool{Name: "files_read_file", Source: tn.SourceMCP, Description: "Read a file from the project.\nPaths are relative.",
			Hints:       &tn.ToolHints{ReadOnly: ro},
			InputSchema: tn.JSONSchema{"type": "object", "required": []string{"path"}, "properties": map[string]any{"path": map[string]any{"type": "string", "description": "a <path> & more"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				p.mark("files_read_file")
				return tn.ToolResult{Output: "contents of " + fmt.Sprint(a["path"])}, nil
			}},
		tn.Tool{Name: "files_write_file", Source: tn.SourceMCP, Description: strings.Repeat("w", 130),
			InputSchema: tn.JSONSchema{"type": "object"},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				p.mark("files_write_file")
				return tn.ToolResult{Output: "written"}, nil
			}},
		tn.Tool{Name: "files_fail", Source: tn.SourceMCP, Description: "Always fails.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "boom: no such file", IsError: true}, nil
			}},
		tn.Tool{Name: "files_wait", Source: tn.SourceMCP, Description: "Blocks until cancelled.",
			Execute: func(_ map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
				p.once.Do(func() { close(p.started) })
				select {
				case <-tc.Ctx.Done():
					p.cancelled.Store(true)
					return tn.ToolResult{Output: "cancelled", IsError: true}, nil
				case <-time.After(30 * time.Second):
					return tn.ToolResult{Output: "late"}, nil
				}
			}},
		tn.Tool{Name: "files_len", Source: tn.SourceCustom, Description: "Length of data.",
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: fmt.Sprint(len(fmt.Sprint(a["data"])))}, nil
			}},
		tn.Tool{Name: "files_bin", Source: tn.SourceNative, Description: "Binary output.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "a\x00b\x01\xff\nno-newline"}, nil
			}},
	)
	return tk
}

func newProbe() *probe { return &probe{started: make(chan struct{})} }

func toolNames(req tn.InProcessRequest) []string {
	raw, _ := json.Marshal(req.Tools)
	var ts []struct {
		Name     string `json:"name"`
		Function struct {
			Name string `json:"name"`
		} `json:"function"`
	}
	_ = json.Unmarshal(raw, &ts)
	var out []string
	for _, x := range ts {
		n := x.Function.Name
		if n == "" {
			n = x.Name
		}
		out = append(out, n)
	}
	return out
}

func systemOf(req tn.InProcessRequest) string {
	m, _ := req.Messages[0].(map[string]any)
	if m["role"] != "system" {
		return ""
	}
	s, _ := m["content"].(string)
	return s
}

// runBash runs one scripted bash command per model turn over tk and returns each
// command's tool result (as the model saw it) and the requests.
func runBash(t *testing.T, a *freehand.Adapter, tk *tn.Toolkit, hooks *tn.Hooks, cmds ...string) ([]string, *script) {
	t.Helper()
	var steps []tn.InProcessResponse
	for i, c := range cmds {
		steps = append(steps, callBash(fmt.Sprintf("c%d", i+1), c))
	}
	s := &script{steps: append(steps, say("done"))}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, SystemPrompt: "HOST", Hooks: hooks})
	if a == nil {
		var err error
		if c, err = freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true}); err != nil {
			t.Fatal(err)
		}
		defer c.Close()
	} else {
		c = c.WithHarness(a)
	}
	res, err := c.Run(context.Background(), "go", tk)
	if err != nil || res.Status != "done" {
		t.Fatalf("status %q err %v", res.Status, err)
	}
	last := s.reqs[len(s.reqs)-1]
	out := make([]string, len(cmds))
	for i := range cmds {
		out[i] = stripTail(toolMsg(last, fmt.Sprintf("c%d", i+1)))
	}
	return out, s
}

// stripTail removes bash's tail line ("\n[exit N, S.Ss]" / "[killed after Ts
// timeout]"), leaving exactly the command's output: the harness puts one newline
// between a non-empty output and the tail.
func stripTail(s string) string {
	for _, mark := range []string{"[exit ", "[killed after "} {
		if i := strings.LastIndex(s, mark); i >= 0 && strings.HasSuffix(s, "]") {
			if i == 0 {
				return ""
			}
			return strings.TrimSuffix(s[:i], "\n")
		}
	}
	return s
}

// pinnedSystem checks that sys is the pinned freehand prompt for some transcript
// path, placed by before/after, and returns that path.
func pinnedSystem(t *testing.T, sys, before, after string) string {
	t.Helper()
	i := strings.Index(sys, "Your context is the file ")
	j := strings.Index(sys, ", written by the framework")
	if i < 0 || j < i {
		t.Fatalf("no transcript path in system prompt %q", sys)
	}
	path := sys[i+len("Your context is the file ") : j]
	want := before + strings.ReplaceAll(freehand.SystemPrompt, freehand.TranscriptPlaceholder, path) + after
	if sys != want {
		t.Fatalf("system prompt:\n%q\nwant\n%q", sys, want)
	}
	if !strings.HasSuffix(path, "/transcript.json") {
		t.Fatalf("transcript path %q", path)
	}
	return path
}

func TestDefaultSurfaceIsBashOnlyWithPinnedPrompt(t *testing.T) {
	tk := examplesKit(t, newProbe())
	tk.Register(tn.RelayTool("ask_host", "the host answers", tn.JSONSchema{"type": "object"}))
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	_, s := runBash(t, a, tk, nil, "true")
	for i, r := range s.reqs {
		if got := strings.Join(toolNames(r), ","); got != "bash,ask_host" {
			t.Fatalf("req %d tools offered = %s", i, got)
		}
	}
	bridged := 0
	for _, x := range tk.Tools() {
		if x.Source != tn.SourceBuiltin && x.Source != tn.SourceRelay {
			bridged++
		}
	}
	if bridged != 7 { // skill + 6 host tools
		t.Fatalf("bridged = %d", bridged)
	}
	pinnedSystem(t, systemOf(s.reqs[0]), "HOST\n\n", "")
	if strings.Contains(systemOf(s.reqs[0]), tn.SkillsPromptPreamble) || strings.Contains(systemOf(s.reqs[0]), "## Available Skills") {
		t.Fatal("the core skills catalog must not be sent under default freehand")
	}
	// the host toolkit is untouched and, without a harness, still gets the catalog
	if _, ok := tk.Get("history"); ok || !strings.Contains(tk.SkillsPrompt(), "## Available Skills") {
		t.Fatal("host toolkit mutated")
	}
}

func TestEmptyToolkitHasNoToolsLineNoSkillsNoBridge(t *testing.T) {
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	_, s := runBash(t, a, emptyToolkit(t), nil, "command -v tn-tool || echo absent")
	if got := strings.Join(toolNames(s.reqs[0]), ","); got != "bash" {
		t.Fatalf("tools = %s", got)
	}
	pinnedSystem(t, systemOf(s.reqs[0]), "HOST\n\n", "")
	block, _ := s.reqs[0].Messages[1].(map[string]any)["content"].(string)
	if !strings.HasPrefix(block, "Environment: cwd ") || strings.Contains(block, "\n") {
		t.Fatalf("an empty toolkit's context block is the environment line only: %q", block)
	}
	if a.BridgeDir() != "" {
		t.Fatal("no bridged tools => no bridge")
	}
	// a nil toolkit behaves the same
	if got := strings.Join(toolNames(func() tn.InProcessRequest {
		_, s := runBash(t, a, nil, nil, "true")
		return s.reqs[0]
	}()), ","); got != "bash" {
		t.Fatalf("nil toolkit tools = %s", got)
	}
}

func TestPromptOverrideAndModes(t *testing.T) {
	tk := examplesKit(t, newProbe())
	for _, tc := range []struct {
		o             freehand.Options
		before, after string
		exact         string
	}{
		{o: freehand.Options{Prompt: "FH"}, exact: "HOST\n\nFH"},
		{o: freehand.Options{PromptMode: freehand.PromptPrepend}, after: "\n\nHOST"},
		{o: freehand.Options{PromptMode: freehand.PromptReplace}},
	} {
		a := newHarness(t, tc.o)
		_, s := runBash(t, a, tk, nil, "true")
		a.Close()
		if tc.exact != "" {
			if got := systemOf(s.reqs[0]); got != tc.exact {
				t.Fatalf("%+v: %q", tc.o, got)
			}
			continue
		}
		pinnedSystem(t, systemOf(s.reqs[0]), tc.before, tc.after)
	}
}

func TestTnToolListHelpCallSkillAndMCP(t *testing.T) {
	tk := examplesKit(t, newProbe())
	skillOut, err := tk.Execute(context.Background(), "skill", map[string]any{"name": "hello-world"})
	if err != nil || skillOut.IsError {
		t.Fatalf("skill fixture: %v %+v", err, skillOut)
	}
	outs, _ := runBash(t, nil, tk, nil,
		"tn-tool list",
		"tn-tool help files_read_file",
		`tn-tool call skill '{"name":"hello-world"}'`,
		`tn-tool call files_read_file '{"path":"todo.md"}'`,
		`tn-tool call files_bin | base64`,
	)
	wantList := "files_bin - Binary output.\n" +
		"files_fail - Always fails.\n" +
		"files_len - Length of data.\n" +
		"files_read_file - Read a file from the project.\n" +
		"files_wait - Blocks until cancelled.\n" +
		"files_write_file - " + strings.Repeat("w", 120) + "…\n" +
		"skill - " + listFirst(t, tk, "skill") + "\n"
	if outs[0] != wantList {
		t.Fatalf("list:\n%q\nwant\n%q", outs[0], wantList)
	}
	wantHelp := "files_read_file\nRead a file from the project.\nPaths are relative.\n" +
		`{"properties":{"path":{"description":"a <path> & more","type":"string"}},"required":["path"],"type":"object"}` + "\n"
	if outs[1] != wantHelp {
		t.Fatalf("help:\n%q\nwant\n%q", outs[1], wantHelp)
	}
	if outs[2] != skillOut.Output {
		t.Fatalf("skill via tn-tool differs from the skill tool:\n%q\nvs\n%q", outs[2], skillOut.Output)
	}
	if outs[3] != "contents of todo.md" {
		t.Fatalf("mcp call = %q", outs[3])
	}
	if outs[4] != base64.StdEncoding.EncodeToString([]byte("a\x00b\x01\xff\nno-newline"))+"\n" {
		t.Fatalf("output must pass through verbatim: %q", outs[4])
	}
}

func listFirst(t *testing.T, tk *tn.Toolkit, name string) string {
	x, ok := tk.Get(name)
	if !ok {
		t.Fatalf("no %s", name)
	}
	first, _, _ := strings.Cut(x.Description, "\n")
	first = strings.TrimSpace(first)
	if r := []rune(first); len(r) > 120 {
		return string(r[:120]) + "…"
	}
	return first
}

func TestTnToolExitCodesAndUsageErrors(t *testing.T) {
	tk := examplesKit(t, newProbe())
	outs, _ := runBash(t, nil, tk, nil,
		`tn-tool call nope 2>&1 >/dev/null; echo "rc=$?"`,
		`tn-tool call files_read_file '{"path":' 2>&1; echo "rc=$?"`,
		`tn-tool call files_fail; echo " rc=$?"`,
		`tn-tool 2>&1; echo "rc=$?"`,
		`tn-tool help nope 2>&1; echo "rc=$?"`,
		`tn-tool call files_read_file '[1]' 2>&1; echo "rc=$?"`,
		`tn-tool call 'a"b' 2>&1; echo "rc=$?"`,
	)
	if outs[0] != "tn-tool: unknown tool nope\nrc=2\n" {
		t.Fatalf("unknown: %q", outs[0])
	}
	if !strings.HasPrefix(outs[1], "tn-tool: invalid JSON arguments: ") || !strings.HasSuffix(outs[1], "\nrc=2\n") {
		t.Fatalf("invalid json: %q", outs[1])
	}
	if outs[2] != "boom: no such file rc=1\n" {
		t.Fatalf("IsError: %q", outs[2])
	}
	if outs[3] != "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\nrc=2\n" {
		t.Fatalf("usage: %q", outs[3])
	}
	if outs[4] != "tn-tool: unknown tool nope\nrc=2\n" {
		t.Fatalf("help unknown: %q", outs[4])
	}
	if outs[5] != "tn-tool: invalid JSON arguments: not a JSON object\nrc=2\n" {
		t.Fatalf("non-object: %q", outs[5])
	}
	if outs[6] != "tn-tool: unknown tool a\"b\nrc=2\n" {
		t.Fatalf("odd name: %q", outs[6])
	}
}

func TestBridgedCallPassesHostHooksWithParentID(t *testing.T) {
	p := newProbe()
	tk := examplesKit(t, p)
	var mu sync.Mutex
	var before []tn.BeforeToolEvent
	var after []tn.AfterToolEvent
	hooks := &tn.Hooks{
		BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			mu.Lock()
			before = append(before, ev)
			mu.Unlock()
			if ev.Name == "files_read_file" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "denied by policy", IsError: true}}, nil
			}
			return nil, nil
		},
		AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			mu.Lock()
			after = append(after, ev)
			mu.Unlock()
			if ev.Name == "files_write_file" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "rewritten by AfterTool"}}, nil
			}
			return nil, nil
		},
	}
	outs, _ := runBash(t, nil, tk, hooks,
		`tn-tool call files_read_file '{"path":"todo.md"}'; echo " rc=$?"`,
		`tn-tool call files_write_file; echo " rc=$?"`)
	if p.did("files_read_file") {
		t.Fatal("a denied tool must not run")
	}
	if outs[0] != "denied by policy rc=1\n" {
		t.Fatalf("deny: %q", outs[0])
	}
	if outs[1] != "rewritten by AfterTool rc=0\n" {
		t.Fatalf("AfterTool: %q", outs[1])
	}
	mu.Lock()
	defer mu.Unlock()
	var inner []tn.BeforeToolEvent
	for _, ev := range before {
		if ev.Name != "bash" {
			inner = append(inner, ev)
		}
	}
	if len(inner) != 2 || inner[0].ParentID != "c1" || inner[0].ID != "c1.1" || inner[1].ParentID != "c2" || inner[1].ID != "c2.2" {
		t.Fatalf("inner BeforeTool events: %+v", inner)
	}
	if inner[0].Hints == nil || !inner[0].Hints.ReadOnly {
		t.Fatal("the gate must see the bridged tool's hints")
	}
	if len(after) != 3 || after[1].Name != "files_write_file" || after[1].ParentID != "c2" { // bash c1, files_write_file, bash c2
		t.Fatalf("AfterTool events: %+v", after)
	}
}

func TestPermissionRuleOnHintsAndOptionsHooksOverride(t *testing.T) {
	p := newProbe()
	tk := examplesKit(t, p)
	// a plan-mode permission rule: only read-only tools may run (bash itself is allowed)
	rule := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.Name != "bash" && (ev.Hints == nil || !ev.Hints.ReadOnly) {
			return &tn.ToolOverride{Result: &tn.ToolResult{Output: "plan mode: " + ev.Name + " is not read-only", IsError: true}}, nil
		}
		return nil, nil
	}}
	hostDenyAll := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.Name != "bash" {
			return &tn.ToolOverride{Result: &tn.ToolResult{Output: "host says no", IsError: true}}, nil
		}
		return nil, nil
	}}
	s := &script{steps: []tn.InProcessResponse{
		callBash("c1", `tn-tool call files_write_file; echo " rc=$?"`),
		callBash("c2", `tn-tool call files_read_file '{"path":"a"}'; echo " rc=$?"`),
		say("done")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hostDenyAll})
	c, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true, Hooks: rule})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, err := c.Run(context.Background(), "go", tk); err != nil {
		t.Fatal(err)
	}
	last := s.reqs[len(s.reqs)-1]
	if got := toolMsg(last, "c1"); got != "plan mode: files_write_file is not read-only rc=1\n" || p.did("files_write_file") {
		t.Fatalf("rule deny: %q", got)
	}
	if got := toolMsg(last, "c2"); got != "contents of a rc=0\n" {
		t.Fatalf("Options.Hooks must override the host's: %q", got)
	}
}

func TestCancelMidBridgedCall(t *testing.T) {
	p := newProbe()
	tk := examplesKit(t, p)
	a := newHarness(t, freehand.Options{})
	s := &script{steps: []tn.InProcessResponse{callBash("c1", "tn-tool call files_wait; echo after"), say("done")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}).WithHarness(a)
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		select {
		case <-p.started:
		case <-time.After(10 * time.Second):
		}
		cancel()
	}()
	start := time.Now()
	_, _ = c.Run(ctx, "go", tk)
	if el := time.Since(start); el > 8*time.Second {
		t.Fatalf("cancel took %v", el)
	}
	deadline := time.Now().Add(5 * time.Second)
	for !p.cancelled.Load() && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if !p.cancelled.Load() {
		t.Fatal("cancelling the bash call must cancel the in-flight bridged call")
	}
	dir := a.BridgeDir()
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Fatalf("bridge dir left behind: %v", err)
	}
}

func TestLargeArgsUseTheFileFallback(t *testing.T) {
	tk := examplesKit(t, newProbe())
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	big := strings.Repeat("x", 10000)
	outs, _ := runBash(t, a, tk, nil,
		`tn-tool call files_len '{"data":"`+big+`"}'`,
		`ls "$TOOLNEXUS_BRIDGE"`)
	if outs[0] != "10000" {
		t.Fatalf("large call = %q", outs[0])
	}
	if outs[1] != "req\ntn-tool\n" {
		t.Fatalf("bridge dir must hold only req and tn-tool after calls: %q", outs[1])
	}
}

func TestCloseRemovesDirStopsReaderAndIsIdempotent(t *testing.T) {
	before := runtime.NumGoroutine()
	tk := examplesKit(t, newProbe())
	a := newHarness(t, freehand.Options{})
	outs, _ := runBash(t, a, tk, nil, `tn-tool call files_read_file '{"path":"x"}'`)
	if outs[0] != "contents of x" {
		t.Fatalf("call = %q", outs[0])
	}
	dir := a.BridgeDir()
	fi, err := os.Stat(dir)
	if err != nil || fi.Mode().Perm() != 0o700 {
		t.Fatalf("bridge dir must be 0700: %v %v", fi.Mode(), err)
	}
	for i := 0; i < 3; i++ {
		if err := a.Close(); err != nil {
			t.Fatalf("Close #%d: %v", i+1, err)
		}
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Fatalf("dir still there: %v", err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for runtime.NumGoroutine() > before && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if n := runtime.NumGoroutine(); n > before {
		buf := make([]byte, 1<<16)
		t.Fatalf("goroutines leaked: %d > %d\n%s", n, before, buf[:runtime.Stack(buf, true)])
	}
}

func TestTnToolUnderDashAndLoginBash(t *testing.T) {
	tk := examplesKit(t, newProbe())
	shells := [][]string{{"bash", "-lc"}}
	if _, err := exec.LookPath("dash"); err == nil {
		shells = append(shells, []string{"dash", "-c"})
	}
	shells = append(shells, []string{"sh", "-c"})
	for _, sh := range shells {
		a := newHarness(t, freehand.Options{Shell: sh})
		outs, _ := runBash(t, a, tk, nil, `tn-tool call files_read_file '{"path":"p q"}'; echo " rc=$?"`, `tn-tool call nope 2>&1; echo "rc=$?"`)
		a.Close()
		if outs[0] != "contents of p q rc=0\n" || outs[1] != "tn-tool: unknown tool nope\nrc=2\n" {
			t.Fatalf("%v: %q", sh, outs)
		}
	}
}

func TestConcurrentRunsSeeTheirOwnToolkit(t *testing.T) {
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	mk := func(name string) *tn.Toolkit {
		tk := emptyToolkit(t)
		tk.Register(tn.Tool{Name: name, Source: tn.SourceCustom, Description: name,
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "I am " + name}, nil
			}})
		return tk
	}
	var wg sync.WaitGroup
	errs := make(chan string, 8)
	for i := 0; i < 4; i++ {
		for _, name := range []string{"alpha", "beta"} {
			wg.Add(1)
			go func(name string) {
				defer wg.Done()
				s := &script{steps: []tn.InProcessResponse{callBash("c1", "sleep 0.1; tn-tool list; tn-tool call "+name), say("done")}}
				c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}).WithHarness(a)
				if _, err := c.Run(context.Background(), "go", mk(name)); err != nil {
					errs <- err.Error()
					return
				}
				if got := toolMsg(s.reqs[len(s.reqs)-1], "c1"); got != name+" - "+name+"\nI am "+name {
					errs <- got
				}
			}(name)
		}
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		t.Fatal(e)
	}
}

func TestRealMCPServerThroughTnTool(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not on PATH")
	}
	fixture, _ := filepath.Abs("../../../examples/mcp-progress-server.mjs")
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false,
		McpConfig: map[string]any{"mcpServers": map[string]any{"fx": map[string]any{"type": "local", "command": []string{"node", fixture}, "timeout": 5000}}}})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	var name string
	for _, x := range tk.Tools() {
		if x.Source == tn.SourceMCP && strings.HasSuffix(x.Name, "slow") {
			name = x.Name
		}
	}
	if name == "" {
		t.Fatal("fixture tool missing")
	}
	direct, err := tk.Execute(context.Background(), name, map[string]any{"ms": 1})
	if err != nil {
		t.Fatal(err)
	}
	outs, s := runBash(t, nil, tk, nil, `tn-tool call `+name+` '{"ms":1}'; echo " rc=$?"`)
	if strings.Join(toolNames(s.reqs[0]), ",") != "bash" {
		t.Fatal("MCP tool must not be a model tool")
	}
	if outs[0] != direct.Output+" rc=0\n" {
		t.Fatalf("mcp via tn-tool = %q, direct %q", outs[0], direct.Output)
	}
}

// The deprecated stand-alone client still runs bash (over an HTTP mock).
func TestLegacyNewClientStillWorks(t *testing.T) {
	var mu sync.Mutex
	n := 0
	var lastTools []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Tools []struct {
				Function struct{ Name string } `json:"function"`
			} `json:"tools"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		n++
		k := n
		lastTools = nil
		for _, x := range body.Tools {
			lastTools = append(lastTools, x.Function.Name)
		}
		mu.Unlock()
		msg := map[string]any{"role": "assistant", "content": "legacy ok"}
		finish := "stop"
		if k == 1 {
			finish = "tool_calls"
			msg = map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{"id": "call_1", "type": "function",
				"function": map[string]any{"name": "bash", "arguments": `{"command":"echo legacy"}`}}}}
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": msg, "finish_reason": finish}}})
	}))
	defer srv.Close()
	c, err := freehand.NewClient(freehand.Options{AcknowledgeTrusted: true,
		Client: tn.ClientOptions{BaseURL: srv.URL, Style: tn.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE"}})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	res, err := c.Run(context.Background(), "go")
	if err != nil || res.Text != "legacy ok" {
		t.Fatalf("res %q err %v", res.Text, err)
	}
	if len(res.ToolCalls) != 1 || !strings.Contains(res.ToolCalls[0].Output, "legacy") {
		t.Fatalf("bash did not run: %+v", res.ToolCalls)
	}
	mu.Lock()
	defer mu.Unlock()
	if strings.Join(lastTools, ",") != "bash,history" {
		t.Fatalf("legacy tools = %v", lastTools)
	}
}

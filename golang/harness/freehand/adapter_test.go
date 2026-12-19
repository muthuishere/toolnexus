package freehand_test

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
	"github.com/muthuishere/toolnexus/golang/harnesstest"
)

// script is an in-process model: step i returns steps[i] (the last repeats) and every
// request it was handed is kept.
type script struct {
	mu    sync.Mutex
	steps []tn.InProcessResponse
	reqs  []tn.InProcessRequest
	usage *tn.InProcessUsage
}

func (s *script) gen(req tn.InProcessRequest) (tn.InProcessResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := len(s.reqs)
	s.reqs = append(s.reqs, req)
	if n >= len(s.steps) {
		n = len(s.steps) - 1
	}
	r := s.steps[n]
	r.Usage = s.usage
	return r, nil
}

func callBash(id, cmd string) tn.InProcessResponse {
	return tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: id, Name: "bash", Arguments: map[string]any{"command": cmd}}}}
}
func callHistory(id string, drop ...string) tn.InProcessResponse {
	return tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: id, Name: "history", Arguments: map[string]any{"drop": drop}}}}
}
func say(s string) tn.InProcessResponse { return tn.InProcessResponse{Content: s} }

func newHarness(t *testing.T, o freehand.Options) *freehand.Adapter {
	t.Helper()
	o.AcknowledgeTrusted = true
	a, err := freehand.New(o)
	if err != nil {
		t.Fatal(err)
	}
	return a
}

func emptyToolkit(t *testing.T) *tn.Toolkit {
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	return tk
}

// toolMsg is the command output answering id (bash's tail line removed).
func toolMsg(req tn.InProcessRequest, id string) string { return stripTail(rawToolMsg(req, id)) }

// rawToolMsg is the tool message content as sent.
func rawToolMsg(req tn.InProcessRequest, id string) string {
	for _, m := range req.Messages {
		if mm, ok := m.(map[string]any); ok && mm["role"] == "tool" && mm["tool_call_id"] == id {
			s, _ := mm["content"].(string)
			return s
		}
	}
	return "<absent>"
}

func TestKit(t *testing.T) {
	harnesstest.Run(t, harnesstest.Case{
		New:        func(t *testing.T) tn.Harness { return newHarness(t, freehand.Options{}) },
		CancelTool: "bash", CancelArgs: map[string]any{"command": "sleep 30"},
	})
}

func TestKeepToolsMCPToolAndSkillStayModelTools(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not on PATH")
	}
	fixture, _ := filepath.Abs("../../../examples/mcp-progress-server.mjs")
	skills, _ := filepath.Abs("../../../examples/skills")
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{
		McpConfig: map[string]any{"mcpServers": map[string]any{"fx": map[string]any{"type": "local", "command": []string{"node", fixture}, "timeout": 5000}}},
		SkillsDir: []string{skills},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	var mcpTool string
	for _, x := range tk.Tools() {
		if x.Source == tn.SourceMCP && strings.HasSuffix(x.Name, "slow") {
			mcpTool = x.Name
		}
	}
	if mcpTool == "" {
		t.Fatalf("fixture mcp tool missing: %v", tk.Tools())
	}
	s := &script{steps: []tn.InProcessResponse{
		{ToolCalls: []tn.InProcessToolCall{{ID: "m1", Name: mcpTool, Arguments: map[string]any{"ms": 1}}}},
		{ToolCalls: []tn.InProcessToolCall{{ID: "s1", Name: "skill", Arguments: map[string]any{"name": "hello-world"}}}},
		say("ok")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, SystemPrompt: "HOST"})
	c, err = freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true, KeepTools: true, HideOtherBuiltins: true})
	if err != nil {
		t.Fatal(err)
	}
	res, err := c.Run(context.Background(), "go", tk)
	if err != nil || res.Status != "done" {
		t.Fatalf("status %q err %v", res.Status, err)
	}
	last := s.reqs[len(s.reqs)-1]
	if strings.HasPrefix(toolMsg(last, "m1"), "Unknown tool") || toolMsg(last, "m1") == "<absent>" {
		t.Fatalf("MCP tool not reachable: %q", toolMsg(last, "m1"))
	}
	if sk := toolMsg(last, "s1"); strings.HasPrefix(sk, "Unknown tool") || !strings.Contains(strings.ToLower(sk), "hello") {
		t.Fatalf("skill not reachable: %q", sk)
	}
	if len(tk.Tools()) == 0 || func() bool { _, ok := tk.Get("history"); return ok }() {
		t.Fatal("the host toolkit must not be mutated")
	}
}

func TestInProcessClientRunsBashThroughSameLoop(t *testing.T) {
	s := &script{steps: []tn.InProcessResponse{callBash("c1", "echo hi-from-shell"), say("the shell said hi")}}
	c, err := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, SystemPrompt: "HOST-PROMPT"}),
		freehand.Options{AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	res, err := c.Run(context.Background(), "go", emptyToolkit(t))
	if err != nil || res.Text != "the shell said hi" {
		t.Fatalf("res %+v err %v", res, err)
	}
	if got := toolMsg(s.reqs[1], "c1"); !strings.Contains(got, "hi-from-shell") {
		t.Fatalf("bash output not fed back: %q", got)
	}
	sys, _ := s.reqs[0].Messages[0].(map[string]any)["content"].(string)
	if !strings.HasPrefix(sys, "HOST-PROMPT\n\n") || !strings.Contains(sys, "bash") {
		t.Fatalf("freehand prompt must append to the host's: %q", sys)
	}
}

func TestDenyRuleBlocksBashAndCancelKillsSleep(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "marker")
	var mu sync.Mutex
	var seen []string
	hooks := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		mu.Lock()
		seen = append(seen, ev.Name)
		mu.Unlock()
		if ev.Name == "bash" && strings.Contains(fmt.Sprint(ev.Args["command"]), "touch") {
			return &tn.ToolOverride{Result: &tn.ToolResult{Output: "denied by policy", IsError: true}}, nil
		}
		return nil, nil
	}}
	// builtins ON: the host toolkit already has its own bash; freehand's replaces it
	// and the same name-keyed rule gates it.
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{})
	if err != nil {
		t.Fatal(err)
	}
	s := &script{steps: []tn.InProcessResponse{callBash("d1", "touch "+marker), say("ok")}}
	c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hooks}), freehand.Options{AcknowledgeTrusted: true})
	if _, err := c.Run(context.Background(), "go", tk); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("deny rule did not stop the command")
	}
	if got := toolMsg(s.reqs[1], "d1"); got != "denied by policy" {
		t.Fatalf("model saw %q", got)
	}
	mu.Lock()
	if len(seen) != 1 || seen[0] != "bash" {
		t.Fatalf("BeforeTool must see bash: %v", seen)
	}
	mu.Unlock()

	// cancelling the turn kills a running sleep (and its process group) promptly
	s2 := &script{steps: []tn.InProcessResponse{callBash("z1", "sleep 30; echo late"), say("ok")}}
	c2, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s2.gen}), freehand.Options{AcknowledgeTrusted: true})
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(500*time.Millisecond, cancel)
	start := time.Now()
	c2.Run(ctx, "go", emptyToolkit(t))
	if el := time.Since(start); el > 8*time.Second {
		t.Fatalf("cancel took %v", el)
	}
}

func TestKeepToolsBashReplacesBuiltinAndHideOtherBuiltins(t *testing.T) {
	tk, _ := tn.CreateToolkit(context.Background(), tn.Options{})
	tk.Register(tn.Tool{Name: "srv_ping", Source: tn.SourceMCP, Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { return tn.ToolResult{}, nil }})
	var builtinBash tn.Tool
	nBuiltin := 0
	for _, x := range tk.Tools() {
		if x.Source == tn.SourceBuiltin {
			nBuiltin++
		}
		if x.Name == "bash" {
			builtinBash = x
		}
	}
	if builtinBash.Name == "" || nBuiltin < 2 {
		t.Skip("builtin toolkit has no bash on this platform")
	}
	count := func(k *tn.Toolkit, name string) (n int) {
		for _, x := range k.Tools() {
			if x.Name == name {
				n++
			}
		}
		return
	}
	keep := newHarness(t, freehand.Options{KeepTools: true}).Tools(tk)
	if count(keep, "bash") != 1 || count(keep, "history") != 1 || count(keep, "srv_ping") != 1 || len(keep.Tools()) != len(tk.Tools())+1 {
		t.Fatalf("bash must replace the builtin one-for-one: %d tools vs %d", len(keep.Tools()), len(tk.Tools()))
	}
	got, _ := keep.Get("bash")
	if got.Source == tn.SourceBuiltin || got.Hints != builtinBash.Hints {
		t.Fatal("replacement keeps the builtin's hints but is a freehand tool")
	}
	hide := newHarness(t, freehand.Options{KeepTools: true, HideOtherBuiltins: true}).Tools(tk)
	for _, x := range hide.Tools() {
		if x.Source == tn.SourceBuiltin {
			t.Fatalf("builtin %s should be hidden", x.Name)
		}
	}
	if count(hide, "bash") != 1 || count(hide, "srv_ping") != 1 {
		t.Fatal("HideOtherBuiltins keeps bash and MCP tools")
	}
	if len(tk.Tools()) != nBuiltin+1 {
		t.Fatal("base toolkit was mutated")
	}
}

func TestHistoryDropByIDStubsOnlyChosenAndBatches(t *testing.T) {
	run := func(every int) (*script, []freehand.PruneEvent) {
		var evs []freehand.PruneEvent
		s := &script{steps: []tn.InProcessResponse{
			callBash("c1", "echo one"), callBash("c2", "echo two"), callHistory("h1", "c1"),
			callBash("c3", "echo three"), callBash("c4", "echo four"), say("done")}}
		c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}),
			freehand.Options{AcknowledgeTrusted: true, KeepHistoryTool: true, PruneEveryTurns: every, OnPrune: func(e freehand.PruneEvent) { evs = append(evs, e) }})
		if res, err := c.Run(context.Background(), "go", emptyToolkit(t)); err != nil || res.Status != "done" {
			t.Fatalf("status %q err %v", res.Status, err)
		}
		return s, evs
	}
	// every=1: the request after the history call already carries the stub
	s, evs := run(1)
	r := s.reqs[3] // first request after history h1
	if got := toolMsg(r, "c1"); got != "[pruned by model: call c1]" {
		t.Fatalf("c1 = %q", got)
	}
	if !strings.Contains(toolMsg(r, "c2"), "two") {
		t.Fatalf("c2 must be intact: %q", toolMsg(r, "c2"))
	}
	if len(evs) != 1 || strings.Join(evs[0].Stubbed, ",") != "c1" {
		t.Fatalf("OnPrune = %v", evs)
	}
	// the stub stays on every later request (stable prefix)
	if toolMsg(s.reqs[5], "c1") != "[pruned by model: call c1]" {
		t.Fatal("stub must persist")
	}
	// every=5: calls 4 is untouched, call 5 applies the queued drop
	s, _ = run(5)
	if !strings.Contains(toolMsg(s.reqs[3], "c1"), "one") {
		t.Fatalf("batched prune must wait: %q", toolMsg(s.reqs[3], "c1"))
	}
	if toolMsg(s.reqs[4], "c1") != "[pruned by model: call c1]" {
		t.Fatalf("batch never applied: %q", toolMsg(s.reqs[4], "c1"))
	}
}

func TestAfterToolSeesHistoryCallIDAndDroppedIDs(t *testing.T) {
	var got tn.AfterToolEvent
	hooks := &tn.Hooks{AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
		if ev.Name == "history" {
			got = ev
		}
		return nil, nil
	}}
	s := &script{steps: []tn.InProcessResponse{callBash("c1", "echo one"), callHistory("h9", "c1", "c0"), say("ok")}}
	c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hooks}), freehand.Options{AcknowledgeTrusted: true, KeepHistoryTool: true})
	if _, err := c.Run(context.Background(), "go", emptyToolkit(t)); err != nil {
		t.Fatal(err)
	}
	h, _ := got.Result.Metadata["history"].(map[string]any)
	ids, _ := h["drop"].([]string)
	if got.ID != "h9" || strings.Join(ids, ",") != "c1,c0" {
		t.Fatalf("audit data missing: id=%q meta=%v", got.ID, got.Result.Metadata)
	}
}

func TestPromptModes(t *testing.T) {
	p := func(m freehand.PromptMode, base string) string {
		return newHarness(t, freehand.Options{Prompt: "FH", PromptMode: m}).Prompt(base)
	}
	if p("", "HOST") != "HOST\n\nFH" || p(freehand.PromptAppend, "HOST") != "HOST\n\nFH" {
		t.Fatal("append is the default")
	}
	if p(freehand.PromptPrepend, "HOST") != "FH\n\nHOST" || p(freehand.PromptReplace, "HOST") != "FH" || p("", "") != "FH" {
		t.Fatal("prepend/replace/empty-host")
	}
}

// KeepTools keeps the 0.32 opt-in [meter] line (the default surface has the
// always-on [harness] meter, tested in transcript_test.go).
func TestMeterLineNAWhenFieldsMissingAndCostWhenKnown(t *testing.T) {
	run := func(m *freehand.MeterOptions) string {
		s := &script{usage: &tn.InProcessUsage{PromptTokens: 1500, CompletionTokens: 10, TotalTokens: 1510},
			steps: []tn.InProcessResponse{callBash("c1", "echo x"), say("done")}}
		c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}),
			freehand.Options{AcknowledgeTrusted: true, KeepTools: true, Meter: m})
		if _, err := c.Run(context.Background(), "go", emptyToolkit(t)); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(fmt.Sprint(s.reqs[0].Messages), "[meter]") {
			t.Fatal("no usage yet on the first call, so no meter line")
		}
		last := s.reqs[1].Messages[len(s.reqs[1].Messages)-1].(map[string]any)
		l, _ := last["content"].(string)
		return l
	}
	if got := run(&freehand.MeterOptions{}); got != "[meter] context 1.5k tokens | cache hit n/a | cost n/a" {
		t.Fatalf("missing cache/price must print n/a, not 0: %q", got)
	}
	got := run(&freehand.MeterOptions{Cost: func(u freehand.MeterUsage) (float64, bool) { return float64(u.PromptTokens) * 1e-6, true }})
	if !strings.HasSuffix(got, "cost $0.0015") {
		t.Fatalf("cost = %q", got)
	}
	// off by default: no meter line anywhere
	s := &script{usage: &tn.InProcessUsage{PromptTokens: 5}, steps: []tn.InProcessResponse{callBash("c1", "echo x"), say("d")}}
	c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}), freehand.Options{AcknowledgeTrusted: true, KeepTools: true})
	c.Run(context.Background(), "go", emptyToolkit(t))
	if strings.Contains(fmt.Sprint(s.reqs[1].Messages), "[meter]") {
		t.Fatal("meter must be opt-in")
	}
}

func TestStreamingStillEmitsTextAndToolEventsWithPruneAndMeter(t *testing.T) {
	var mu sync.Mutex
	n := 0
	gen := func(_ context.Context, req tn.InProcessRequest, emit func(tn.StreamEvent)) (tn.InProcessResponse, error) {
		mu.Lock()
		n++
		k := n
		mu.Unlock()
		if k == 1 {
			return tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: "c1", Name: "bash", Arguments: map[string]any{"command": "echo hi"}}},
				Usage: &tn.InProcessUsage{PromptTokens: 10}}, nil
		}
		emit(tn.StreamEvent{Type: "text", Delta: "all "})
		emit(tn.StreamEvent{Type: "text", Delta: "done"})
		return tn.InProcessResponse{Content: "all done", Usage: &tn.InProcessUsage{PromptTokens: 20}}, nil
	}
	c, err := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", GenerateStream: gen}),
		freehand.Options{AcknowledgeTrusted: true, Meter: &freehand.MeterOptions{}, PruneEveryTurns: 1})
	if err != nil {
		t.Fatal(err)
	}
	ch, err := c.Stream(context.Background(), "go", emptyToolkit(t))
	if err != nil {
		t.Fatal(err)
	}
	var text strings.Builder
	types := map[string]bool{}
	for ev := range ch {
		types[ev.Type] = true
		if ev.Type == "text" {
			text.WriteString(ev.Delta)
		}
	}
	if text.String() != "all done" || !types["tool_call"] || !types["tool_result"] || types["error"] {
		t.Fatalf("text=%q types=%v", text.String(), types)
	}
}

func TestShellMissingIsTypedAtCreation(t *testing.T) {
	_, err := freehand.New(freehand.Options{Shell: []string{"definitely-not-a-shell-xyz", "-c"}})
	var m *freehand.ShellMissingError
	if !errors.As(err, &m) || m.Shell != "definitely-not-a-shell-xyz" {
		t.Fatalf("want *ShellMissingError, got %v", err)
	}
	if _, err := freehand.NewClient(freehand.Options{Shell: []string{"definitely-not-a-shell-xyz"}}); !errors.As(err, &m) {
		t.Fatal("the deprecated wrapper must fail the same way")
	}
}

func TestRegisteredForDoctorAndLookup(t *testing.T) {
	found := false
	for _, h := range tn.Harnesses() {
		if h.Name == "freehand" && h.API == tn.HarnessAPI {
			found = true
		}
	}
	if !found {
		t.Fatalf("freehand not listed: %v", tn.Harnesses())
	}
	h, err := tn.LookupHarness("freehand", freehand.Options{AcknowledgeTrusted: true})
	if err != nil || h == nil {
		t.Fatalf("lookup: %v", err)
	}
	c, err := tn.CreateClientE(tn.ClientOptions{HarnessName: "freehand", HarnessConfig: freehand.Options{AcknowledgeTrusted: true}, BaseURL: "http://x.invalid", APIKey: "YOUR_KEY_HERE"})
	if err != nil || c == nil {
		t.Fatal(err)
	}
	if _, err := tn.LookupHarness("freehand", 42); err == nil {
		t.Fatal("bad config type must fail")
	}
}

// SPEC §8D: the default turns stop recovery off but keeps the host's reactive
// overflow compaction as the last resort; KeepTools keeps 0.32 (both off).
func TestHostBudgetsWinAndCompactionOff(t *testing.T) {
	a := newHarness(t, freehand.Options{MaxTurns: 50})
	ov := a.ClientOverrides()
	if ov.DisableCompaction || !ov.DisableStopRecovery || ov.MaxTurns != 50 || ov.OnRejected == nil {
		t.Fatalf("%+v", ov)
	}
	if kt := newHarness(t, freehand.Options{KeepTools: true}).ClientOverrides(); !kt.DisableCompaction || !kt.DisableStopRecovery {
		t.Fatalf("KeepTools: %+v", kt)
	}
	if keep := newHarness(t, freehand.Options{KeepHostCompaction: true}).ClientOverrides(); keep.DisableCompaction || keep.DisableStopRecovery {
		t.Fatal("KeepHostCompaction")
	}
	// a host MaxTurns of 2 stops a model that would loop forever, despite the suggested 50
	s := &script{steps: []tn.InProcessResponse{callBash("c", "echo x")}}
	c, _ := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, MaxTurns: 2}), freehand.Options{AcknowledgeTrusted: true, MaxTurns: 50})
	c.Run(context.Background(), "go", emptyToolkit(t))
	if len(s.reqs) > 3 {
		t.Fatalf("host MaxTurns must win, model was called %d times", len(s.reqs))
	}
}

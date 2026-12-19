package toolnexus

import (
	"context"
	"errors"
	"strings"
	"testing"
)

type fakeHarness struct {
	hooks  *Hooks
	over   *ClientOverrides
	prompt func(string) string
	closed int
}

func (f *fakeHarness) Tools(b *Toolkit) *Toolkit { return b }
func (f *fakeHarness) Prompt(b string) string {
	if f.prompt != nil {
		return f.prompt(b)
	}
	return b
}
func (f *fakeHarness) Hooks() *Hooks                     { return f.hooks }
func (f *fakeHarness) ClientOverrides() *ClientOverrides { return f.over }
func (f *fakeHarness) Close() error                      { f.closed++; return nil }

func TestChainHooksRunsInOrderHostFirst(t *testing.T) {
	var order []string
	mk := func(n string) *Hooks {
		return &Hooks{
			BeforeLLM: func(_ context.Context, ev BeforeLLMEvent) (*LLMOverride, error) {
				order = append(order, n+".beforeLLM")
				return &LLMOverride{Messages: append(append([]any{}, ev.Messages...), n)}, nil
			},
			BeforeTool: func(_ context.Context, ev BeforeToolEvent) (*ToolOverride, error) {
				order = append(order, n+".beforeTool")
				return nil, nil
			},
			AfterTool: func(_ context.Context, ev AfterToolEvent) (*ToolOverride, error) {
				order = append(order, n+".afterTool")
				return nil, nil
			},
			AfterLLM: func(context.Context, AfterLLMEvent) error { order = append(order, n+".afterLLM"); return nil },
			AfterRound: func(context.Context, AfterRoundEvent) (*RoundInjection, error) {
				return &RoundInjection{Inject: []string{n}}, nil
			},
		}
	}
	h := ChainHooks(mk("host"), nil, mk("harness"))
	ov, _ := h.BeforeLLM(context.Background(), BeforeLLMEvent{Messages: []any{"m"}})
	if len(ov.Messages) != 3 || ov.Messages[1] != "host" || ov.Messages[2] != "harness" {
		t.Fatalf("second hook must see the first's rewrite: %v", ov.Messages)
	}
	h.BeforeTool(context.Background(), BeforeToolEvent{})
	h.AfterTool(context.Background(), AfterToolEvent{})
	h.AfterLLM(context.Background(), AfterLLMEvent{})
	inj, _ := h.AfterRound(context.Background(), AfterRoundEvent{})
	if got := strings.Join(order, ","); got != "host.beforeLLM,harness.beforeLLM,host.beforeTool,harness.beforeTool,host.afterTool,harness.afterTool,host.afterLLM,harness.afterLLM" {
		t.Fatalf("order = %s", got)
	}
	if strings.Join(inj.Inject, ",") != "host,harness" {
		t.Fatalf("inject = %v", inj.Inject)
	}
}

func TestChainHooksBeforeToolDenyShortCircuitsAndNilCases(t *testing.T) {
	if ChainHooks() != nil || ChainHooks(nil, nil) != nil {
		t.Fatal("no hooks => nil")
	}
	only := &Hooks{}
	if ChainHooks(nil, only) != only {
		t.Fatal("a single set passes through unchanged")
	}
	ran := false
	deny := &ToolResult{Output: "denied", IsError: true}
	h := ChainHooks(
		&Hooks{BeforeTool: func(context.Context, BeforeToolEvent) (*ToolOverride, error) { return &ToolOverride{Result: deny}, nil }},
		&Hooks{BeforeTool: func(context.Context, BeforeToolEvent) (*ToolOverride, error) { ran = true; return nil, nil }})
	ov, _ := h.BeforeTool(context.Background(), BeforeToolEvent{})
	if ov == nil || ov.Result != deny || ran {
		t.Fatalf("host deny must stop the chain: %v ran=%v", ov, ran)
	}
	boom := errors.New("boom")
	h = ChainHooks(&Hooks{AfterLLM: func(context.Context, AfterLLMEvent) error { return boom }}, &Hooks{AfterLLM: func(context.Context, AfterLLMEvent) error { ran = true; return nil }})
	if err := h.AfterLLM(context.Background(), AfterLLMEvent{}); err != boom {
		t.Fatal("error must abort")
	}
}

func TestHarnessRegistryUnknownAPIAndListing(t *testing.T) {
	if len(Harnesses()) != 0 {
		t.Fatalf("no harness registered by default, got %v", Harnesses())
	}
	_, err := LookupHarness("nope", nil)
	var u *UnknownHarnessError
	if !errors.As(err, &u) || !strings.Contains(err.Error(), "nope") {
		t.Fatalf("want UnknownHarnessError naming nope, got %v", err)
	}
	if _, err := CreateClientE(ClientOptions{HarnessName: "nope"}); err == nil || !strings.Contains(err.Error(), "nope") {
		t.Fatalf("client creation must fail naming the harness, got %v", err)
	}
	var ae *HarnessAPIError
	if err := RegisterHarness("future", HarnessAPI+1, func(any) (Harness, error) { return &fakeHarness{}, nil }); !errors.As(err, &ae) {
		t.Fatalf("wrong harnessApi must be refused, got %v", err)
	}
	if len(Harnesses()) != 0 {
		t.Fatal("a refused harness must not be listed")
	}
	if err := RegisterHarness("zeta", HarnessAPI, func(any) (Harness, error) { return &fakeHarness{}, nil }); err != nil {
		t.Fatal(err)
	}
	RegisterHarness("alpha", HarnessAPI, func(any) (Harness, error) { return &fakeHarness{}, nil })
	l := Harnesses()
	if len(l) != 2 || l[0].Name != "alpha" || l[1].Name != "zeta" || l[0].API != HarnessAPI {
		t.Fatalf("listing = %v", l)
	}
	c, err := CreateClientE(ClientOptions{HarnessName: "alpha", BaseURL: "http://x.invalid", APIKey: "YOUR_KEY_HERE"})
	if err != nil || len(c.harnesses) != 1 {
		t.Fatalf("named harness must resolve: %v", err)
	}
	harnessReg.Lock()
	delete(harnessReg.m, "alpha")
	delete(harnessReg.m, "zeta")
	harnessReg.Unlock()
}

func TestClientOverridesHostBudgetsWin(t *testing.T) {
	compact := func(context.Context, BeforeLLMEvent) (*LLMOverride, error) { return nil, nil }
	var seen []string
	h := &fakeHarness{over: &ClientOverrides{DisableCompaction: true, DisableStopRecovery: true, MaxTurns: 7,
		OnMetric: func(MetricEvent) { seen = append(seen, "harness") }}}
	got := applyHarness(ClientOptions{MaxTurns: 3, StopRecovery: true, CompactOnOverflow: compact,
		OnMetric: func(MetricEvent) { seen = append(seen, "host") }}, h)
	if got.MaxTurns != 3 {
		t.Fatalf("host MaxTurns must win, got %d", got.MaxTurns)
	}
	if got.CompactOnOverflow != nil || got.StopRecovery {
		t.Fatal("harness asked compaction and stop-recovery off")
	}
	got.OnMetric(MetricEvent{})
	if strings.Join(seen, ",") != "host,harness" {
		t.Fatalf("metrics must chain host first: %v", seen)
	}
	if applyHarness(ClientOptions{}, h).MaxTurns != 7 {
		t.Fatal("suggested MaxTurns applies when the host set none")
	}
}

func TestHarnessPromptAppendsAndToolsApplyPerRun(t *testing.T) {
	h := &fakeHarness{prompt: func(b string) string { return b + "+H" }}
	c := CreateClient(ClientOptions{SystemPrompt: "HOST", Harness: h})
	if c.opts.SystemPrompt != "HOST+H" || c.opts.Harness != nil {
		t.Fatalf("prompt = %q", c.opts.SystemPrompt)
	}
	d := c.WithHarness(&fakeHarness{prompt: func(b string) string { return b + "+G" }})
	if d.opts.SystemPrompt != "HOST+H+G" || len(d.harnesses) != 2 || len(c.harnesses) != 1 {
		t.Fatalf("layering must not touch the receiver: %q", d.opts.SystemPrompt)
	}
	if err := d.Close(); err != nil || h.closed != 1 {
		t.Fatalf("Close must reach harnesses, closed=%d err=%v", h.closed, err)
	}
	if CreateClient(ClientOptions{SystemPrompt: "X"}).opts.SystemPrompt != "X" {
		t.Fatal("no harness => unchanged")
	}
}

func TestMapToolsDoesNotMutateBase(t *testing.T) {
	tk, _ := CreateToolkit(context.Background(), Options{Builtins: false})
	tk.Register(Tool{Name: "a"}, Tool{Name: "b"})
	m := tk.MapTools(func(t Tool) (Tool, bool) { return t, t.Name != "a" })
	if len(tk.Tools()) != 2 || len(m.Tools()) != 1 || m.Tools()[0].Name != "b" {
		t.Fatal("MapTools must filter a copy")
	}
	if (*Toolkit)(nil).MapTools(func(t Tool) (Tool, bool) { return t, true }) == nil {
		t.Fatal("nil base maps to an empty toolkit")
	}
}

func TestToolkitSetSystemPromptReplacesCatalogJoinAndSkillsAccessor(t *testing.T) {
	tk, err := CreateToolkit(context.Background(), Options{Builtins: false, SkillsDir: []string{"../examples/skills"}})
	if err != nil {
		t.Fatal(err)
	}
	c := CreateClient(ClientOptions{SystemPrompt: "HOST"})
	if got := c.system(tk); got != "HOST\n\n"+tk.SkillsPrompt() {
		t.Fatalf("default join changed: %q", got)
	}
	if sk := tk.Skills(); len(sk) != 1 || sk[0].Name != "hello-world" {
		t.Fatalf("Skills() = %+v", sk)
	}
	mapped := tk.MapTools(func(x Tool) (Tool, bool) { return x, true })
	mapped.SetSystemPrompt(func(s string) string { return s + "|mine" })
	if got := c.system(mapped); got != "HOST|mine" {
		t.Fatalf("SetSystemPrompt ignored: %q", got)
	}
	if got := c.system(mapped.MapTools(func(x Tool) (Tool, bool) { return x, true })); got != "HOST|mine" {
		t.Fatal("MapTools must carry the system prompt func")
	}
	if c.system(tk) != "HOST\n\n"+tk.SkillsPrompt() || (*Toolkit)(nil).Skills() != nil {
		t.Fatal("the source toolkit must be unaffected")
	}
	h := &Hooks{}
	if CreateClient(ClientOptions{Hooks: h}).Hooks() != h || CreateClient(ClientOptions{}).Hooks() != nil {
		t.Fatal("Client.Hooks")
	}
}

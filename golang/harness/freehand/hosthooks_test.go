package freehand_test

import (
	"context"
	"errors"
	"strings"
	"testing"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// SPEC §8D: an adapter layered with ClientOptions.Harness (not Attach) still
// passes the host client's hooks to tn-tool calls, so wrapping never silently
// skips a permission hook.
func TestHostHooksReachTnToolWithClientOptionsHarness(t *testing.T) {
	ran := false
	tk := emptyToolkit(t)
	tk.Register(tn.Tool{Name: "guarded", Source: tn.SourceCustom, Description: "denied by the host",
		Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
			ran = true
			return tn.ToolResult{Output: "ran"}, nil
		}})
	hooks := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.Name == "guarded" {
			return nil, errors.New("denied by host policy")
		}
		return nil, nil
	}}
	for _, how := range []string{"ClientOptions.Harness", "WithHarness"} {
		ran = false
		s := &script{steps: []tn.InProcessResponse{callBash("c1", `tn-tool call guarded 2>&1; echo "rc=$?"`), say("done")}}
		a := newHarness(t, freehand.Options{})
		var c *tn.Client
		if how == "WithHarness" {
			c = tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hooks}).WithHarness(a)
		} else {
			c = tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hooks, Harness: a})
		}
		res, err := c.Run(context.Background(), "go", tk)
		c.Close()
		if err != nil || res.Status != "done" {
			t.Fatalf("%s: run %q %v", how, res.Status, err)
		}
		if got := toolMsg(s.reqs[len(s.reqs)-1], "c1"); got != "tn-tool: hook error: denied by host policy\nrc=1\n" {
			t.Fatalf("%s: the host BeforeTool must gate the bridged call: %q", how, got)
		}
		if ran {
			t.Fatalf("%s: a denied tool ran", how)
		}
	}
}

// SPEC §8D: Options.ModelTools keeps named tools as model tools beside bash; they
// are not bridged and not counted in the tools line.
func TestModelToolsStayModelTools(t *testing.T) {
	tk := emptyToolkit(t)
	for _, n := range []string{"write_plan", "other_a", "other_b"} {
		name := n
		tk.Register(tn.Tool{Name: name, Source: tn.SourceCustom, Description: name,
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: name + " ran"}, nil
			}})
	}
	s, res, _ := fhRun(t, freehand.Options{ModelTools: []string{"write_plan", "bash", "history", "missing"}}, tk,
		tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: "c1", Name: "write_plan", Arguments: map[string]any{}}}},
		callBash("c2", "tn-tool list"),
		say("done"))
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	if got := strings.Join(toolNames(s.reqs[0]), ","); got != "bash,write_plan" {
		t.Fatalf("tools = %s, want bash,write_plan", got)
	}
	first := msgsJSON(s.reqs[0])
	if !strings.Contains(first, "2 more tools are reachable from bash") {
		t.Fatalf("the tools line must count only the bridged tools: %s", first)
	}
	last := s.reqs[len(s.reqs)-1]
	if got := toolMsg(last, "c1"); got != "write_plan ran" {
		t.Fatalf("write_plan as a model tool: %q", got)
	}
	if got := toolMsg(last, "c2"); strings.Contains(got, "write_plan") || !strings.Contains(got, "other_a") {
		t.Fatalf("tn-tool list must not list a model tool: %q", got)
	}
}

// One adapter layered on two clients: each run's tn-tool calls pass the hooks of
// the client running it, never the other client's.
func TestHostHooksArePerClientForOneAdapter(t *testing.T) {
	ran := 0
	tk := emptyToolkit(t)
	tk.Register(tn.Tool{Name: "guarded", Source: tn.SourceCustom, Description: "denied by client A only",
		Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
			ran++
			return tn.ToolResult{Output: "ran"}, nil
		}})
	deny := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.Name == "guarded" {
			return nil, errors.New("client A denies")
		}
		return nil, nil
	}}
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	sA := &script{steps: []tn.InProcessResponse{callBash("c1", `tn-tool call guarded 2>&1; echo "rc=$?"`), say("done")}}
	sB := &script{steps: []tn.InProcessResponse{callBash("c1", `tn-tool call guarded 2>&1; echo "rc=$?"`), say("done")}}
	cA := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: sA.gen, Hooks: deny, Harness: a})
	cB := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: sB.gen}).WithHarness(a) // layered last, no hooks
	for _, c := range []*tn.Client{cA, cB} {
		if res, err := c.Run(context.Background(), "go", tk); err != nil || res.Status != "done" {
			t.Fatalf("run %q %v", res.Status, err)
		}
	}
	if got := toolMsg(sA.reqs[len(sA.reqs)-1], "c1"); got != "tn-tool: hook error: client A denies\nrc=1\n" {
		t.Fatalf("client A's run must pass client A's hooks: %q", got)
	}
	if got := toolMsg(sB.reqs[len(sB.reqs)-1], "c1"); got != "ranrc=0\n" {
		t.Fatalf("client B's run must not pass client A's hooks: %q", got)
	}
	if ran != 1 {
		t.Fatalf("guarded ran %d times, want 1 (client B only)", ran)
	}
}

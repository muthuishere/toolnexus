// Package harnesstest is the reusable conformance kit for tn.Harness adapters. An
// adapter's own test calls Run with a factory; it passes only when the three seam
// properties hold: hooks chain without overwriting the host's, cancellation reaches
// the harness's tools, and Close is idempotent.
package harnesstest

import (
	"context"
	"strings"
	"sync"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// Case describes the adapter under test.
type Case struct {
	// New builds a fresh harness (called once per subtest).
	New func(t *testing.T) tn.Harness
	// CancelTool names one of the harness's tools that blocks until its context is
	// cancelled (or for a long time), and CancelArgs its arguments. Empty skips the
	// cancellation subtest.
	CancelTool string
	CancelArgs map[string]any
}

// fakeModel asks for tool (once, if non-empty) and then answers "done". seen
// records the system message of every request.
type fakeModel struct {
	mu     sync.Mutex
	tool   string
	args   map[string]any
	called int
	system []string
}

func (m *fakeModel) generate(req tn.InProcessRequest) (tn.InProcessResponse, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, x := range req.Messages {
		if mm, ok := x.(map[string]any); ok && mm["role"] == "system" {
			s, _ := mm["content"].(string)
			m.system = append(m.system, s)
			break
		}
	}
	m.called++
	if m.tool != "" && m.called == 1 {
		return tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: "call_1", Name: m.tool, Arguments: m.args}}}, nil
	}
	return tn.InProcessResponse{Content: "done"}, nil
}

// Run executes the kit against c.
func Run(t *testing.T, c Case) {
	t.Run("hooks chain and never overwrite the host", func(t *testing.T) {
		h := c.New(t)
		defer h.Close()
		model := &fakeModel{tool: "host_echo", args: map[string]any{}}
		var mu sync.Mutex
		var events []string
		hostHooks := &tn.Hooks{
			BeforeLLM: func(context.Context, tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
				mu.Lock()
				events = append(events, "host.beforeLLM")
				mu.Unlock()
				return nil, nil
			},
			BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
				mu.Lock()
				events = append(events, "host.beforeTool:"+ev.Name)
				mu.Unlock()
				return nil, nil
			},
			AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
				mu.Lock()
				events = append(events, "host.afterTool:"+ev.Name)
				mu.Unlock()
				return nil, nil
			},
		}
		client := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: model.generate,
			SystemPrompt: "HOST-PROMPT", Hooks: hostHooks, Harness: h})
		tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
		if err != nil {
			t.Fatal(err)
		}
		tk.Register(tn.Tool{Name: "host_echo", Description: "echo", InputSchema: tn.JSONSchema{"type": "object"},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "echoed"}, nil
			}})
		res, err := client.Run(context.Background(), "go", tk)
		if err != nil || res.Status != "done" {
			t.Fatalf("run: status %q err %v", res.Status, err)
		}
		mu.Lock()
		got := strings.Join(events, ",")
		mu.Unlock()
		for _, want := range []string{"host.beforeLLM", "host.beforeTool:host_echo", "host.afterTool:host_echo"} {
			if !strings.Contains(got, want) {
				t.Errorf("host hook %q was dropped; saw %s", want, got)
			}
		}
		if len(model.system) == 0 || !strings.Contains(model.system[0], "HOST-PROMPT") {
			t.Errorf("host system prompt was overwritten: %q", model.system)
		}
	})

	t.Run("cancellation reaches tools", func(t *testing.T) {
		if c.CancelTool == "" {
			t.Skip("adapter declared no blocking tool")
		}
		h := c.New(t)
		defer h.Close()
		model := &fakeModel{tool: c.CancelTool, args: c.CancelArgs}
		client := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: model.generate, Harness: h})
		ctx, cancel := context.WithCancel(context.Background())
		time.AfterFunc(400*time.Millisecond, cancel)
		done := make(chan struct{})
		go func() {
			defer close(done)
			_, _ = client.Run(ctx, "go", nil)
		}()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Fatal("cancelling the turn did not stop the harness tool")
		}
	})

	t.Run("Close is idempotent", func(t *testing.T) {
		h := c.New(t)
		for i := 0; i < 3; i++ {
			if err := h.Close(); err != nil {
				t.Fatalf("Close #%d: %v", i+1, err)
			}
		}
	})
}

// harnessseam: the harness seam (SPEC.md section 8D.1) with a harness of our own,
// against an in-process mock OpenAI-compatible server. No network, no real key.
//
//	go run ./examples/harnessseam
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"

	toolnexus "github.com/muthuishere/toolnexus/golang"
)

// mock: while the transcript holds fewer tool results than steps, call the next
// scripted tool; after that, answer. It records every system prompt it was sent.
type mock struct {
	mu      sync.Mutex
	steps   []string // tool names, one call per model turn
	answer  string
	systems []string
}

func (m *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Messages []map[string]any `json:"messages"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	m.mu.Lock()
	defer m.mu.Unlock()
	results := 0
	for _, msg := range body.Messages {
		switch msg["role"] {
		case "system":
			m.systems = append(m.systems, fmt.Sprint(msg["content"]))
		case "tool":
			results++
		}
	}
	msg := map[string]any{"role": "assistant", "content": m.answer}
	finish := "stop"
	if results < len(m.steps) {
		finish = "tool_calls"
		msg = map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{
			"id": fmt.Sprintf("call_%d", results+1), "type": "function",
			"function": map[string]any{"name": m.steps[results], "arguments": "{}"}}}}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"choices": []any{map[string]any{"message": msg, "finish_reason": finish}},
		"usage":   map[string]any{"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
	})
}

// stamp is a harness of our own: it adds one tool, appends one prompt line and
// watches every tool call. Nothing else. That is the whole interface.
type stamp struct {
	mu   sync.Mutex
	seen []string
}

func (s *stamp) Tools(base *toolnexus.Toolkit) *toolnexus.Toolkit {
	// base may be nil and must not be mutated: MapTools returns a copy.
	out := base.MapTools(func(t toolnexus.Tool) (toolnexus.Tool, bool) { return t, true })
	out.Register(toolnexus.NativeTool("stamp", "Return a fixed stamp", nil,
		func(context.Context, map[string]any) (string, error) { return "stamp-42", nil }))
	return out
}

func (s *stamp) Prompt(base string) string { return base + "\n\nYou also have a stamp tool." }

func (s *stamp) Hooks() *toolnexus.Hooks {
	return &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		s.mu.Lock()
		s.seen = append(s.seen, ev.Name)
		s.mu.Unlock()
		return nil, nil
	}}
}

func (s *stamp) ClientOverrides() *toolnexus.ClientOverrides {
	return &toolnexus.ClientOverrides{MaxTurns: 5} // a suggestion, used only if the host left MaxTurns at 0
}

func (s *stamp) Close() error { return nil } // must be idempotent

func opts(srv *httptest.Server) toolnexus.ClientOptions {
	return toolnexus.ClientOptions{BaseURL: srv.URL, Style: toolnexus.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE",
		SystemPrompt: "You are the host agent."}
}

func main() {
	ctx := context.Background()
	tk, err := toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false})
	if err != nil {
		log.Fatal(err)
	}
	defer tk.Close()

	// 1. Layer the harness onto the host's own client. The host keeps its prompt and hooks.
	m := &mock{steps: []string{"stamp"}, answer: "done"}
	srv := httptest.NewServer(m)
	defer srv.Close()
	var hostSaw []string
	o := opts(srv)
	o.Hooks = &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		hostSaw = append(hostSaw, ev.Name)
		return nil, nil
	}}
	h := &stamp{}
	c := toolnexus.CreateClient(o).WithHarness(h)
	defer c.Close()
	res, err := c.Run(ctx, "stamp it", tk)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Printf("1. answer=%q turns=%d host hook saw=%v harness hook saw=%v\n", res.Text, res.Turns, hostSaw, h.seen)
	fmt.Printf("   last system prompt: %q\n", m.systems[len(m.systems)-1])

	// 2. Host first, harness after; a host BeforeTool result short-circuits the chain.
	var order []string
	mark := func(name string, deny bool) *toolnexus.Hooks {
		return &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
			order = append(order, name)
			if deny {
				return &toolnexus.ToolOverride{Result: &toolnexus.ToolResult{Output: "denied by host", IsError: true}}, nil
			}
			return nil, nil
		}}
	}
	chained := toolnexus.ChainHooks(mark("host", true), mark("harness", false))
	_, _ = chained.BeforeTool(ctx, toolnexus.BeforeToolEvent{Name: "stamp"})
	fmt.Printf("2. chain order with a host deny: %v\n", order)

	// 3. A harness may suggest MaxTurns; the host's own value always wins.
	loop := &mock{steps: []string{"stamp", "stamp", "stamp", "stamp"}, answer: "never reached"}
	ls := httptest.NewServer(loop)
	defer ls.Close()
	lo := opts(ls)
	lo.MaxTurns = 2
	lr, err := toolnexus.CreateClient(lo).WithHarness(&stamp{}).Run(ctx, "loop", tk)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Printf("3. host MaxTurns=2, harness suggests 5: status=%s limit=%s turns=%d\n", lr.Status, lr.Limit, lr.Turns)

	// 4. Register by name, then build the client from the name.
	if err := toolnexus.RegisterHarness("stamp", toolnexus.HarnessAPI, func(any) (toolnexus.Harness, error) { return &stamp{}, nil }); err != nil {
		log.Fatal(err)
	}
	fmt.Println("4. registered:", toolnexus.Harnesses())
	no := opts(srv)
	no.HarnessName = "stamp"
	if _, err := toolnexus.CreateClientE(no); err != nil {
		log.Fatal(err)
	}
	no.HarnessName = "nope"
	_, err = toolnexus.CreateClientE(no)
	var unknown *toolnexus.UnknownHarnessError
	fmt.Println("   unknown name:", errors.As(err, &unknown), "-", err)

	// 5. A harness built for another API version is refused at registration.
	err = toolnexus.RegisterHarness("future", 2, func(any) (toolnexus.Harness, error) { return &stamp{}, nil })
	var apiErr *toolnexus.HarnessAPIError
	fmt.Println("5. wrong HarnessAPI:", errors.As(err, &apiErr), "-", err)

	if res.Text != "done" || strings.Join(hostSaw, ",") != "stamp" || strings.Join(h.seen, ",") != "stamp" ||
		strings.Join(order, ",") != "host" || lr.Status != "incomplete" || lr.Turns != 2 || unknown == nil || apiErr == nil {
		log.Fatal("unexpected result")
	}
	fmt.Println("ok: harness seam behaved as documented")
}

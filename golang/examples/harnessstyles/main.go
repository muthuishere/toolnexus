// harnessstyles: the two opt-in harness styles (SPEC.md section 8D) against an
// in-process mock OpenAI-compatible server. No network, no real key.
//
//	go run ./examples/harnessstyles     (codemode needs node or bun on PATH)
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"

	toolnexus "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// mock: first request -> one scripted tool call; once a tool result is in the
// transcript -> a final answer. It records the tool result the model saw.
type mock struct {
	mu         sync.Mutex
	tool, args string
	answer     string
	seen       string
}

func (m *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Messages []map[string]any `json:"messages"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	m.mu.Lock()
	defer m.mu.Unlock()
	last := ""
	for _, msg := range body.Messages {
		if msg["role"] == "tool" {
			last, _ = msg["content"].(string)
		}
	}
	msg := map[string]any{"role": "assistant"}
	finish := "stop"
	if last == "" {
		msg["content"] = nil
		msg["tool_calls"] = []any{map[string]any{"id": "call_1", "type": "function",
			"function": map[string]any{"name": m.tool, "arguments": m.args}}}
		finish = "tool_calls"
	} else {
		m.seen = last
		msg["content"] = m.answer
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"choices": []any{map[string]any{"index": 0, "message": msg, "finish_reason": finish}},
		"usage":   map[string]any{"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
	})
}

func opts(srv *httptest.Server) toolnexus.ClientOptions {
	return toolnexus.ClientOptions{BaseURL: srv.URL, Style: toolnexus.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE"}
}

func main() {
	ctx := context.Background()

	// 1. Freehand: bash + history.
	fm := &mock{tool: "bash", args: `{"command":"echo hi"}`, answer: "the shell said hi"}
	fs := httptest.NewServer(fm)
	defer fs.Close()
	// The host's own client, toolkit and hooks; freehand layers on top of them.
	var hostSaw []string
	host := toolnexus.CreateClient(toolnexus.ClientOptions{BaseURL: fs.URL, Style: toolnexus.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE",
		SystemPrompt: "You are the host agent.",
		Hooks: &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
			hostSaw = append(hostSaw, ev.Name) // the host's policy gate still sees freehand's bash
			return nil, nil
		}}})
	fc, err := freehand.Attach(host, freehand.Options{AcknowledgeTrusted: true})
	if err != nil {
		log.Fatal(err)
	}
	hostTk, err := toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false})
	if err != nil {
		log.Fatal(err)
	}
	fr, err := fc.Run(ctx, "say hi using the shell", hostTk)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println("freehand answer:", fr.Text, "| tool result:", strings.TrimSpace(fm.seen), "| host hook saw:", hostSaw)
	if fr.Text != "the shell said hi" || !strings.Contains(fm.seen, "hi") || len(hostSaw) != 1 || hostSaw[0] != "bash" {
		log.Fatalf("freehand unexpected: %q / %q / %v", fr.Text, fm.seen, hostSaw)
	}

	// 2. Code mode: REPL + Poll over a toolkit with one native tool.
	schema := toolnexus.JSONSchema{"type": "object", "properties": map[string]any{
		"a": map[string]any{"type": "number"}, "b": map[string]any{"type": "number"}}}
	tk, err := toolnexus.CreateToolkit(ctx, toolnexus.Options{ExtraTools: []toolnexus.Tool{
		toolnexus.NativeTool("add", "Add two numbers", schema,
			func(_ context.Context, a map[string]any) (string, error) {
				x, _ := a["a"].(float64)
				y, _ := a["b"].(float64)
				return fmt.Sprint(x + y), nil
			}),
	}})
	if err != nil {
		log.Fatal(err)
	}
	defer tk.Close()
	cm := &mock{tool: "REPL", args: `{"code":"print(await ops.add({a:2,b:3}))"}`, answer: "2 + 3 = 5"}
	cs := httptest.NewServer(cm)
	defer cs.Close()
	// The host's hooks see the REPL call; with InnerHooks they also see each inner
	// ops call, with the REPL call as its parent.
	var hookMu sync.Mutex
	var gated []string
	hostHooks := &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		hookMu.Lock()
		gated = append(gated, fmt.Sprintf("%s(parent=%q)", ev.Name, ev.ParentID))
		hookMu.Unlock()
		return nil, nil
	}}
	co := opts(cs)
	co.Hooks = hostHooks
	h, err := codemode.New(codemode.Options{Runtime: "auto", InnerHooks: true, Hooks: hostHooks, Tools: tk, AcknowledgeTrusted: true})
	if err != nil {
		log.Fatal(err) // *coderuntime.RuntimeUnavailableError when neither node nor bun is installed
	}
	cc := toolnexus.CreateClient(co).WithHarness(h)
	defer cc.Close() // kills the engine child
	cr, err := cc.Run(ctx, "what is 2 + 3?", tk)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println("codemode answer:", cr.Text, "| tool result:", strings.TrimSpace(cm.seen), "| gated:", gated)
	if cr.Text != "2 + 3 = 5" || !strings.Contains(cm.seen, "5") || len(gated) != 2 || !strings.HasPrefix(gated[1], "add(parent=\"") || strings.Contains(gated[1], `parent=""`) {
		log.Fatalf("codemode unexpected: %q / %q / %v", cr.Text, cm.seen, gated)
	}
	fmt.Println("ok: both harness styles ran against the mock")
}

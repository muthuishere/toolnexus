// freehandhistory: freehand as a harness adapter on the host's own client, run for
// real against an in-process mock. Shows the tools the model sees (bash, plus
// history with KeepHistoryTool), history drop by call id, the batched prune, the
// always-on meter line, and a host skill reached from bash through tn-tool. No
// network, no real key.
//
//	go run ./examples/freehandhistory      (needs bash on PATH)
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"

	toolnexus "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

type step struct {
	tool string
	args map[string]any
}

// mock sends one scripted tool call per model turn, then answers. It keeps the
// request the model saw on its last turn.
type mock struct {
	mu    sync.Mutex
	steps []step
	tools []string
	last  []map[string]any
}

func (m *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Messages []map[string]any `json:"messages"`
		Tools    []struct {
			Function struct {
				Name string `json:"name"`
			} `json:"function"`
		} `json:"tools"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	m.mu.Lock()
	defer m.mu.Unlock()
	m.last = body.Messages
	m.tools = m.tools[:0]
	for _, t := range body.Tools {
		m.tools = append(m.tools, t.Function.Name)
	}
	sort.Strings(m.tools)
	n := 0
	for _, msg := range body.Messages {
		if msg["role"] == "tool" {
			n++
		}
	}
	msg := map[string]any{"role": "assistant", "content": "all done"}
	finish := "stop"
	if n < len(m.steps) {
		raw, _ := json.Marshal(m.steps[n].args)
		finish = "tool_calls"
		msg = map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{
			"id": fmt.Sprintf("call_%d", n+1), "type": "function",
			"function": map[string]any{"name": m.steps[n].tool, "arguments": string(raw)}}}}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"choices": []any{map[string]any{"message": msg, "finish_reason": finish}},
		"usage":   map[string]any{"prompt_tokens": 1200, "completion_tokens": 20, "total_tokens": 1220},
	})
}

func main() {
	ctx := context.Background()
	bash := func(cmd string) step { return step{"bash", map[string]any{"command": cmd}} }
	m := &mock{steps: []step{
		bash("echo first-large-output"),
		bash("echo second-output"),
		{"history", map[string]any{"drop": []string{"call_1"}}},
		bash("echo third-output"),
		bash("tn-tool list"), // the host's skill tool, reached through the shell
	}}
	srv := httptest.NewServer(m)
	defer srv.Close()

	// The host's own client, toolkit and prompt. Builtins on (freehand drops all but
	// bash) and the shared hello-world skill (bridged: callable via tn-tool).
	tk, err := toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: true, SkillsDir: []string{"../examples/skills"}})
	if err != nil {
		log.Fatal(err)
	}
	defer tk.Close()
	host := toolnexus.CreateClient(toolnexus.ClientOptions{BaseURL: srv.URL, Style: toolnexus.StyleOpenAI, Model: "mock",
		APIKey: "YOUR_KEY_HERE", SystemPrompt: "You are the host agent.", MaxTurns: 20})

	var pruned []string
	c, err := freehand.Attach(host, freehand.Options{
		AcknowledgeTrusted: true,
		KeepHistoryTool:    true, // the default surface is bash only; this keeps history too
		PruneEveryTurns:    1,    // apply a drop on the very next model call (default 4)
		OnPrune: func(ev freehand.PruneEvent) {
			pruned = append(pruned, fmt.Sprintf("turn %d stubbed %v", ev.Turn, ev.Stubbed))
		},
	})
	if err != nil {
		log.Fatal(err)
	}
	defer c.Close()

	res, err := c.Run(ctx, "run three commands, then drop the first result", tk)
	if err != nil {
		log.Fatal(err)
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	hasBash, hasHistory := false, false
	for _, t := range m.tools {
		hasBash = hasBash || t == "bash"
		hasHistory = hasHistory || t == "history"
	}
	fmt.Printf("answer: %q  turns: %d  bash and history offered: %v\n", res.Text, res.Turns, hasBash && hasHistory)
	fmt.Println("tools offered:", strings.Join(m.tools, ", "))
	fmt.Println("prune events:", pruned)
	meters := 0
	for _, msg := range m.last {
		if strings.Contains(fmt.Sprint(msg["content"]), "[harness] turn ") {
			meters++
		}
	}
	fmt.Println("meter lines the model saw on its last turn (never stored in RunResult.Messages):", meters)
	fmt.Println("what the model saw on its last turn:")
	for _, msg := range m.last {
		role := fmt.Sprint(msg["role"])
		if role == "tool" || role == "user" {
			fmt.Printf("  %-5s %s\n", role, strings.TrimSpace(fmt.Sprint(msg["content"])))
		}
	}
}

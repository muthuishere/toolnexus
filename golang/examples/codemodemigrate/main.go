// codemodemigrate: what changed for codemode scripts in 0.32.0, run for real.
// A scripted mock model sends each script to REPL/Poll and we print what the model
// would have read back. No network, no real key; needs node or bun on PATH.
//
//	go run ./examples/codemodemigrate
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"time"

	toolnexus "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
)

type step struct {
	label string
	tool  string
	args  map[string]any
}

// mock sends one scripted tool call per model turn and records every tool result.
type mock struct {
	mu    sync.Mutex
	steps []step
	seen  []string
}

func (m *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Messages []map[string]any `json:"messages"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	m.mu.Lock()
	defer m.mu.Unlock()
	var results []string
	for _, msg := range body.Messages {
		if msg["role"] == "tool" {
			results = append(results, fmt.Sprint(msg["content"]))
		}
	}
	m.seen = results
	msg := map[string]any{"role": "assistant", "content": "finished"}
	finish := "stop"
	if n := len(results); n < len(m.steps) {
		s := m.steps[n]
		raw, _ := json.Marshal(s.args)
		finish = "tool_calls"
		msg = map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{
			"id": fmt.Sprintf("call_%d", n+1), "type": "function",
			"function": map[string]any{"name": s.tool, "arguments": string(raw)}}}}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"choices": []any{map[string]any{"message": msg, "finish_reason": finish}},
		"usage":   map[string]any{"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
	})
}

func main() {
	ctx := context.Background()
	schema := toolnexus.JSONSchema{"type": "object", "required": []string{"a", "b"}, "properties": map[string]any{
		"a": map[string]any{"type": "number"}, "b": map[string]any{"type": "number"}}}
	tk, err := toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false, ExtraTools: []toolnexus.Tool{
		toolnexus.NativeTool("add", "Add two numbers", schema, func(_ context.Context, a map[string]any) (string, error) {
			x, _ := a["a"].(float64)
			y, _ := a["b"].(float64)
			return fmt.Sprint(x + y), nil
		}),
	}})
	if err != nil {
		log.Fatal(err)
	}
	defer tk.Close()

	repl := func(label, code string) step { return step{label, "REPL", map[string]any{"code": code}} }
	steps := []step{
		repl("legacy script: tools.add and log", "log(await tools.add({a: 2, b: 3}))"),
		repl("migrated script: ops.add and print", "print(await ops.add({a: 2, b: 3}))"),
		repl("declare once ...", "const total = Number(await ops.add({a: 20, b: 22}))"),
		repl("... use it in a later call", "print(total * 2)"),
		repl("typo in an operation name", "print(await ops.ad({a: 1, b: 1}))"),
		{"detach a slow script", "REPL", map[string]any{"detach": true, "code": "await new Promise(r => setTimeout(r, 300)); print('slow script finished')"}},
		{"collect it with Poll", "Poll", map[string]any{}},
		repl("a script that never yields", "while (true) {}"),
		repl("the next call opens a fresh session", "print(await ops.add({a: 1, b: 1}))"),
		repl("variables from the lost session are gone", "print(total)"),
	}
	m := &mock{steps: steps}
	srv := httptest.NewServer(m)
	defer srv.Close()

	runtime := "auto" // or "node" / "bun": go run ./examples/codemodemigrate bun
	if len(os.Args) > 1 {
		runtime = os.Args[1]
	}
	h, err := codemode.New(codemode.Options{Runtime: runtime, Tools: tk, AcknowledgeTrusted: true, ScriptTimeout: 2 * time.Second})
	if err != nil {
		log.Fatal(err) // *coderuntime.RuntimeUnavailableError when neither node nor bun is installed
	}
	c := toolnexus.CreateClient(toolnexus.ClientOptions{BaseURL: srv.URL, Style: toolnexus.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE", MaxTurns: 20}).WithHarness(h)
	defer c.Close() // kills the engine child
	if _, err := c.Run(ctx, "run the scripts", tk); err != nil {
		log.Fatal(err)
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for i, s := range steps {
		fmt.Printf("%d. %s\n   %s\n", i+1, s.label, strings.ReplaceAll(strings.TrimSpace(m.seen[i]), "\n", "\n   "))
	}
}

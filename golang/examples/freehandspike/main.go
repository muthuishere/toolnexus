// freehandspike: request size and tool count per turn for the same toolkit and the
// same task under three surfaces: the plain client (no harness), freehand 0.32
// (KeepTools: every host tool is a model tool) and the new default freehand (bash
// only; host tools and skills through tn-tool). Hermetic: an in-process mock
// OpenAI-compatible server, simulated MCP-sourced tools, no network, no key.
//
// The scripted "model" does the same three things in every variant: load the
// hello-world skill, call an MCP tool, answer. Natively for the first two
// variants, through `tn-tool call` in bash for the third.
//
//	go run ./examples/freehandspike      (from golang/; needs bash on PATH)
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

type call struct{ name, args string }

type turn struct {
	body, system, tools int
	names               []string
}

type mock struct {
	mu    sync.Mutex
	plan  [][]call // one entry per turn; past the end the model answers
	turns []turn
}

func (m *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(r.Body)
	var env struct {
		Messages []map[string]any `json:"messages"`
		Tools    []struct {
			Function struct {
				Name string `json:"name"`
			} `json:"function"`
		} `json:"tools"`
	}
	_ = json.Unmarshal(raw, &env)
	t := turn{body: len(raw), tools: len(env.Tools)}
	for _, x := range env.Tools {
		t.names = append(t.names, x.Function.Name)
	}
	if len(env.Messages) > 0 && env.Messages[0]["role"] == "system" {
		s, _ := env.Messages[0]["content"].(string)
		t.system = len(s)
	}
	m.mu.Lock()
	n := len(m.turns)
	m.turns = append(m.turns, t)
	m.mu.Unlock()
	msg := map[string]any{"role": "assistant", "content": "done"}
	finish := "stop"
	if n < len(m.plan) {
		var tcs []any
		for i, c := range m.plan[n] {
			tcs = append(tcs, map[string]any{"id": fmt.Sprintf("call_%d_%d", n+1, i+1), "type": "function",
				"function": map[string]any{"name": c.name, "arguments": c.args}})
		}
		msg = map[string]any{"role": "assistant", "content": nil, "tool_calls": tcs}
		finish = "tool_calls"
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": msg, "finish_reason": finish}},
		"usage": map[string]any{"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}})
}

// toolkit: default builtins, the shared hello-world skill and six tools with
// Source mcp shaped like a small files + issues server.
func toolkit(ctx context.Context) *tn.Toolkit {
	tk, err := tn.CreateToolkit(ctx, tn.Options{Builtins: true, SkillsDir: []string{"../examples/skills"}})
	if err != nil {
		log.Fatal(err)
	}
	str := map[string]any{"type": "string"}
	mk := func(name, desc string, props map[string]any, req ...string) tn.Tool {
		return tn.Tool{Name: name, Source: tn.SourceMCP, Description: desc,
			InputSchema: tn.JSONSchema{"type": "object", "properties": props, "required": req},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				b, _ := json.Marshal(a)
				return tn.ToolResult{Output: name + " ok " + string(b)}, nil
			}}
	}
	tk.Register(
		mk("files_read_file", "Read the complete contents of a file from the file system.", map[string]any{"path": str}, "path"),
		mk("files_write_file", "Create a new file or overwrite an existing file with new content.", map[string]any{"path": str, "content": str}, "path", "content"),
		mk("files_list_directory", "Get a detailed listing of all files and directories in a specified path.", map[string]any{"path": str}, "path"),
		mk("issues_search", "Search issues by free-text query, state and label.", map[string]any{"query": str, "state": map[string]any{"type": "string", "enum": []string{"open", "closed", "all"}}, "label": str}, "query"),
		mk("issues_get", "Get one issue with its comments.", map[string]any{"id": map[string]any{"type": "integer"}}, "id"),
		mk("issues_comment", "Add a comment to an issue.", map[string]any{"id": map[string]any{"type": "integer"}, "body": str}, "id", "body"),
	)
	return tk
}

// failedTail is bash's tail line for a non-zero exit or a timeout.
var failedTail = regexp.MustCompile(`\[exit [1-9][0-9]*, |\[killed after `)

func bash(cmd string) call {
	b, _ := json.Marshal(map[string]any{"command": cmd})
	return call{"bash", string(b)}
}

func main() {
	ctx := context.Background()
	native := [][]call{{{"skill", `{"name":"hello-world"}`}}, {{"issues_search", `{"query":"flaky test"}`}}}
	viaBash := [][]call{{bash(`tn-tool call skill '{"name":"hello-world"}'`)}, {bash(`tn-tool call issues_search '{"query":"flaky test"}'`)}}
	variants := []struct {
		name string
		plan [][]call
		fh   *freehand.Options
	}{
		{"plain client (no harness)", native, nil},
		{"freehand 0.32 (KeepTools)", native, &freehand.Options{AcknowledgeTrusted: true, KeepTools: true}},
		{"freehand default (bash, tn-tool)", viaBash, &freehand.Options{AcknowledgeTrusted: true}},
	}
	fmt.Println("| variant | turn | request bytes | system bytes | tools | tool names |")
	fmt.Println("|---|---|---|---|---|---|")
	totals := map[string]int{}
	for _, v := range variants {
		m := &mock{plan: v.plan}
		srv := httptest.NewServer(m)
		tk := toolkit(ctx)
		c := tn.CreateClient(tn.ClientOptions{BaseURL: srv.URL, Style: tn.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE",
			SystemPrompt: "You are a careful assistant for an engineering team. Answer briefly.", MaxTurns: 10})
		if v.fh != nil {
			var err error
			if c, err = freehand.Attach(c, *v.fh); err != nil {
				log.Fatal(err)
			}
		}
		res, err := c.Run(ctx, "find the flaky-test issue, following the hello-world skill", tk)
		if err != nil || res.Status != "done" {
			log.Fatalf("%s: status %q err %v", v.name, res.Status, err)
		}
		for i, tc := range res.ToolCalls {
			if tc.IsError || strings.HasPrefix(tc.Output, "Unknown tool") || failedTail.MatchString(tc.Output) {
				log.Fatalf("%s: call %d failed: %q", v.name, i, tc.Output)
			}
		}
		for i, t := range m.turns {
			names := strings.Join(t.names, ", ")
			if len(names) > 60 {
				names = names[:57] + "..."
			}
			fmt.Printf("| %s | %d | %d | %d | %d | %s |\n", v.name, i+1, t.body, t.system, t.tools, names)
			totals[v.name] += t.body
		}
		_ = c.Close()
		tk.Close()
		srv.Close()
	}
	fmt.Println()
	for _, v := range variants {
		fmt.Printf("total request bytes, %s: %d\n", v.name, totals[v.name])
	}
}

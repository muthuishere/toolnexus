package harness_test

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strings"
	"sync"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

type scripted struct {
	mu     sync.Mutex
	i      int
	steps  []map[string]any
	bodies []map[string]any
}

func (s *scripted) server() *httptest.Server {
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		var req map[string]any
		json.Unmarshal(b, &req)
		s.mu.Lock()
		n := s.i
		s.i++
		s.bodies = append(s.bodies, req)
		s.mu.Unlock()
		if n >= len(s.steps) {
			n = len(s.steps) - 1
		}
		msg := s.steps[n]
		fin := "stop"
		if msg["tool_calls"] != nil {
			fin = "tool_calls"
		}
		json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": msg, "finish_reason": fin}},
			"usage": map[string]any{"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}})
	}))
}

func call(id, name string, args map[string]any) map[string]any {
	b, _ := json.Marshal(args)
	return map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{
		"id": id, "type": "function", "function": map[string]any{"name": name, "arguments": string(b)}}}}
}
func say(t string) map[string]any { return map[string]any{"role": "assistant", "content": t} }

func opts(url string) tn.ClientOptions {
	return tn.ClientOptions{BaseURL: url, Style: tn.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE", MaxTurns: 10}
}

func toolNames(req map[string]any) []string {
	var out []string
	for _, t := range req["tools"].([]any) {
		out = append(out, t.(map[string]any)["function"].(map[string]any)["name"].(string))
	}
	return out
}

func TestFreehandToolsAndPrune(t *testing.T) {
	big := "printf 'noisy-line\\n%.0s' $(seq 1 400)"
	s := &scripted{steps: []map[string]any{
		call("a", "bash", map[string]any{"command": big}),
		call("b", "bash", map[string]any{"command": big}),
		call("c", "history", map[string]any{"prune": true}),
		call("d", "bash", map[string]any{"command": "echo ok"}),
		say("done"),
	}}
	srv := s.server()
	defer srv.Close()
	c, err := freehand.NewClient(freehand.Options{Client: opts(srv.URL), AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	res, err := c.Run(context.Background(), "go")
	if err != nil || res.Status != "done" {
		t.Fatalf("status %q err %v", res.Status, err)
	}
	if got := strings.Join(toolNames(s.bodies[0]), ","); got != "bash,history" {
		t.Fatalf("tools = %s", got)
	}
	size := func(i int) int { b, _ := json.Marshal(s.bodies[i]["messages"]); return len(b) }
	if !(size(3) < size(2)/2) {
		t.Fatalf("prune did not shrink request: before=%d after=%d", size(2), size(3))
	}
	// the system prompt (prefix) is byte-identical before and after the prune
	first := func(i int) string { b, _ := json.Marshal(s.bodies[i]["messages"].([]any)[0]); return string(b) }
	if first(0) != first(3) {
		t.Fatal("system prefix changed")
	}
	// every tool message answers an assistant tool call (no orphans)
	ids := map[string]bool{}
	for _, m := range s.bodies[4]["messages"].([]any) {
		mm := m.(map[string]any)
		if tcs, ok := mm["tool_calls"].([]any); ok {
			for _, x := range tcs {
				ids[x.(map[string]any)["id"].(string)] = true
			}
		}
		if mm["role"] == "tool" && !ids[mm["tool_call_id"].(string)] {
			t.Fatalf("orphan tool result %v", mm["tool_call_id"])
		}
	}
}

func TestCodeModeFanOutDetachAndHidden(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not installed")
	}
	tk, _ := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	tk.Register(tn.Tool{Name: "add", Description: "add", InputSchema: tn.JSONSchema{"type": "object"},
		Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
			return tn.ToolResult{Output: "" + string(rune('0'+int(a["a"].(float64))+int(a["b"].(float64))))}, nil
		}})
	js := "const r=await Promise.all([ops.add({a:1,b:2}),ops.add({a:3,b:4})]);print('sum',r.join(','))"
	s := &scripted{steps: []map[string]any{
		call("a", "REPL", map[string]any{"code": js}),
		call("b", "REPL", map[string]any{"code": js, "detach": true}),
		call("c", "Poll", map[string]any{}),
		call("d", "REPL", map[string]any{"code": "throw new Error('boom')"}),
		say("done"),
	}}
	srv := s.server()
	defer srv.Close()
	c, err := codemode.NewClient(codemode.Options{StateDir: t.TempDir(), Client: opts(srv.URL), Tools: tk, AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	res, err := c.Run(context.Background(), "go")
	if err != nil || res.Status != "done" {
		t.Fatalf("status %q err %v", res.Status, err)
	}
	if got := strings.Join(toolNames(s.bodies[0]), ","); got != "REPL,Poll" {
		t.Fatalf("model sees %s, want REPL,Poll only", got)
	}
	var outs []string
	for _, m := range res.Messages {
		if mm, _ := m.(map[string]any); mm["role"] == "tool" {
			outs = append(outs, strings.TrimSpace(mm["content"].(string)))
		}
	}
	want := []string{"sum 3,7", "script 2 detached; call Poll", "script 2: sum 3,7", "error: boom"}
	for i, w := range want {
		if i >= len(outs) || outs[i] != w {
			t.Fatalf("tool output %d = %q, want %q (all: %q)", i, outs, w, outs)
		}
	}
}

func TestCodeModeHangingScriptTimesOutAndIsKilled(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not installed")
	}
	tag := fmt.Sprintf("toolnexus-proc=s%d-", os.Getpid())
	tk, _ := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	s := &scripted{steps: []map[string]any{
		call("a", "REPL", map[string]any{"code": "setInterval(()=>{},1000);await new Promise(()=>{})"}),
		say("done"),
	}}
	srv := s.server()
	defer srv.Close()
	c, _ := codemode.NewClient(codemode.Options{StateDir: t.TempDir(), Client: opts(srv.URL), Tools: tk, AcknowledgeTrusted: true, ScriptTimeout: 500 * time.Millisecond})
	start := time.Now()
	res, _ := c.Run(context.Background(), "go")
	if time.Since(start) > 10*time.Second {
		t.Fatal("hung script was not stopped")
	}
	found := false
	for _, m := range res.Messages {
		if mm, _ := m.(map[string]any); mm["role"] == "tool" && strings.Contains(mm["content"].(string), "timed out") {
			found = true
		}
	}
	if !found {
		t.Fatal("no timeout reported to the model")
	}
	if out, _ := exec.Command("pgrep", "-f", tag).Output(); len(strings.TrimSpace(string(out))) == 0 {
		t.Fatal("the session child should still be alive (a timeout ends the run, not the session)")
	}
	_ = c.Close()
	time.Sleep(300 * time.Millisecond)
	if out, _ := exec.Command("pgrep", "-f", tag).Output(); len(strings.TrimSpace(string(out))) > 0 {
		t.Fatalf("engine child left after Close: %s", out)
	}
}

func TestCodeModeMissingRuntime(t *testing.T) {
	tk, _ := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	_, err := codemode.NewClient(codemode.Options{StateDir: t.TempDir(), Client: opts("http://x"), Tools: tk, Node: "no-such-node-binary", AcknowledgeTrusted: true})
	if err == nil || !strings.Contains(err.Error(), "not found") {
		t.Fatalf("want runtime-not-found error, got %v", err)
	}
}

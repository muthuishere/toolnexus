// Spike: three opt-in harness styles on the PUBLIC toolnexus Go API only.
//   go run . freehand | codemode | verify
package main

import (
	"bufio"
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

	tn "github.com/muthuishere/toolnexus/golang"
)

type step func(req map[string]any) map[string]any

func call(id, name string, args map[string]any) map[string]any {
	b, _ := json.Marshal(args)
	return map[string]any{"role": "assistant", "content": nil, "tool_calls": []any{map[string]any{
		"id": id, "type": "function", "function": map[string]any{"name": name, "arguments": string(b)}}}}
}
func say(t string) map[string]any { return map[string]any{"role": "assistant", "content": t} }

func mock(steps []step, sizes *[]int) *httptest.Server {
	var mu sync.Mutex
	i := 0
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		var req map[string]any
		json.Unmarshal(body, &req)
		mu.Lock()
		n := i
		i++
		if sizes != nil {
			*sizes = append(*sizes, len(body))
		}
		mu.Unlock()
		if n >= len(steps) {
			n = len(steps) - 1
		}
		msg := steps[n](req)
		fin := "stop"
		if msg["tool_calls"] != nil {
			fin = "tool_calls"
		}
		json.NewEncoder(w).Encode(map[string]any{
			"choices": []any{map[string]any{"message": msg, "finish_reason": fin}},
			"usage": map[string]any{"prompt_tokens": len(body) / 4, "completion_tokens": 10, "total_tokens": len(body)/4 + 10,
				"prompt_tokens_details": map[string]any{"cached_tokens": len(body) / 8}}})
	}))
}

func client(url string, o tn.ClientOptions) *tn.Client {
	o.BaseURL, o.Style, o.Model, o.APIKey = url, tn.StyleOpenAI, "mock", "YOUR_KEY_HERE"
	return tn.CreateClient(o)
}

func newTK(tools ...tn.Tool) *tn.Toolkit {
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		panic(err)
	}
	return tk.Register(tools...)
}

func tool(name, desc string, props map[string]any, fn func(map[string]any) (string, error)) tn.Tool {
	return tn.Tool{Name: name, Description: desc,
		InputSchema: tn.JSONSchema{"type": "object", "properties": props},
		Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
			s, err := fn(a)
			return tn.ToolResult{Output: s}, err
		}}
}

func main() {
	switch os.Args[1] {
	case "freehand":
		freehand()
	case "codemode":
		codemode()
	case "verify":
		verify()
	}
}

// spike 1: FreeHand style = one bash tool + model-triggered history prune.
func freehand() {
	big := strings.Repeat("noisy-build-log-line\n", 400)
	script := func(prune bool) []step {
		s := []step{
			func(map[string]any) map[string]any { return call("c1", "bash", map[string]any{"command": "make build"}) },
			func(map[string]any) map[string]any { return call("c2", "bash", map[string]any{"command": "make test"}) },
		}
		if prune {
			s = append(s, func(map[string]any) map[string]any { return call("c3", "history", map[string]any{"prune": true}) })
		}
		return append(s, func(map[string]any) map[string]any { return call("c4", "bash", map[string]any{"command": "echo ok"}) },
			func(map[string]any) map[string]any { return say("done") })
	}
	run := func(prune bool) (sizes []int, res tn.RunResult) {
		srv := mock(script(prune), &sizes)
		defer srv.Close()
		var mu sync.Mutex
		pruned := false
		bash := tool("bash", "Run a shell command.", map[string]any{"command": map[string]any{"type": "string"}},
			func(map[string]any) (string, error) { return big, nil })
		hist := tool("history", "Prune stale tool output from your own context.", map[string]any{"prune": map[string]any{"type": "boolean"}},
			func(map[string]any) (string, error) { mu.Lock(); pruned = true; mu.Unlock(); return "pruned", nil })
		tools := []tn.Tool{bash}
		if prune {
			tools = append(tools, hist)
		}
		c := client(srv.URL, tn.ClientOptions{SystemPrompt: "You have a shell. Context is yours to manage.", MaxTurns: 10,
			Hooks: &tn.Hooks{BeforeLLM: func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
				mu.Lock()
				defer mu.Unlock()
				if !pruned {
					return nil, nil
				}
				out := make([]any, len(ev.Messages))
				for i, m := range ev.Messages {
					mm, _ := m.(map[string]any)
					if mm != nil && mm["role"] == "tool" && i < len(ev.Messages)-2 {
						cp := map[string]any{}
						for k, v := range mm {
							cp[k] = v
						}
						cp["content"] = "[pruned by model]"
						out[i] = cp
						continue
					}
					out[i] = m
				}
				return &tn.LLMOverride{Messages: out}, nil
			}}})
		var err error
		res, err = c.Run(context.Background(), "build and test", newTK(tools...))
		if err != nil {
			panic(err)
		}
		return
	}
	a, ra := run(false)
	b, rb := run(true)
	fmt.Println("default  request bytes per turn:", a, "status", ra.Status)
	fmt.Println("freehand request bytes per turn:", b, "status", rb.Status)
}

// spike 2: code mode = REPL (node subprocess, tools as globals) + Poll.
type event struct {
	Script int
	Out    string
}

func codemode() {
	var mu sync.Mutex
	var events []event
	var wg sync.WaitGroup
	next := 0
	var tk *tn.Toolkit
	prelude := `const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});
const log=(...a)=>console.log(a.join(' '));`
	repl := tool("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
		map[string]any{"code": map[string]any{"type": "string"}, "detach": map[string]any{"type": "boolean"}},
		func(a map[string]any) (string, error) {
			mu.Lock()
			next++
			sid := next
			mu.Unlock()
			cmd := exec.Command("node", "-e", prelude+"(async()=>{"+a["code"].(string)+"\n})().then(()=>process.exit(0))")
			in, _ := cmd.StdinPipe()
			outp, _ := cmd.StdoutPipe()
			cmd.Start()
			work := func() string {
				var out strings.Builder
				sc := bufio.NewScanner(outp)
				for sc.Scan() {
					l := sc.Text()
					if strings.HasPrefix(l, "@@") {
						var rpc struct {
							ID   int
							Name string
							Args map[string]any
						}
						json.Unmarshal([]byte(l[2:]), &rpc)
						r, err := tk.Execute(context.Background(), rpc.Name, rpc.Args)
						txt := r.Output
						if err != nil {
							txt = "error: " + err.Error()
						}
						b, _ := json.Marshal(map[string]any{"id": rpc.ID, "result": txt})
						fmt.Fprintln(in, string(b))
						continue
					}
					out.WriteString(l + "\n")
				}
				cmd.Wait()
				return out.String()
			}
			if d, _ := a["detach"].(bool); d {
				wg.Add(1)
				go func() { defer wg.Done(); o := work(); mu.Lock(); events = append(events, event{sid, o}); mu.Unlock() }()
				return fmt.Sprintf("script %d detached", sid), nil
			}
			return work(), nil
		})
	poll := tool("Poll", "Wait for detached scripts; returns their output.", map[string]any{},
		func(map[string]any) (string, error) {
			wg.Wait()
			mu.Lock()
			defer mu.Unlock()
			var s []string
			for _, e := range events {
				s = append(s, fmt.Sprintf("script %d: %s", e.Script, strings.TrimSpace(e.Out)))
			}
			events = nil
			return strings.Join(s, "\n"), nil
		})
	add := tool("add", "add two numbers", map[string]any{"a": map[string]any{"type": "number"}, "b": map[string]any{"type": "number"}},
		func(a map[string]any) (string, error) { return fmt.Sprint(a["a"].(float64) + a["b"].(float64)), nil })
	tk = newTK(repl, poll, add)
	js := "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
	srv := mock([]step{
		func(map[string]any) map[string]any { return call("c1", "REPL", map[string]any{"code": js}) },
		func(map[string]any) map[string]any { return call("c2", "REPL", map[string]any{"code": js, "detach": true}) },
		func(map[string]any) map[string]any { return call("c3", "Poll", map[string]any{}) },
		func(map[string]any) map[string]any { return say("done") },
	}, nil)
	defer srv.Close()
	c := client(srv.URL, tn.ClientOptions{MaxTurns: 8, Hooks: &tn.Hooks{
		BeforeLLM: func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
			var keep []any
			for _, t := range ev.Tools {
				b, _ := json.Marshal(t)
				if !strings.Contains(string(b), `"name":"add"`) {
					keep = append(keep, t)
				}
			}
			return &tn.LLMOverride{Messages: ev.Messages, Tools: keep}, nil
		}}})
	res, err := c.Run(context.Background(), "add things", tk)
	if err != nil {
		panic(err)
	}
	for _, m := range res.Messages {
		mm, _ := m.(map[string]any)
		if mm["role"] == "tool" {
			fmt.Println("tool result:", strings.TrimSpace(fmt.Sprint(mm["content"])))
		}
	}
	fmt.Println("status", res.Status, "turns", res.Turns)
}

// spike 3: verify-retry via AfterRound; resume via Ask(id).
func verify() {
	fails := 2
	srv := mock([]step{
		func(map[string]any) map[string]any { return say("first attempt") },
		func(map[string]any) map[string]any { return say("second attempt") },
		func(map[string]any) map[string]any { return say("third attempt") },
	}, nil)
	defer srv.Close()
	retries := 0
	c := client(srv.URL, tn.ClientOptions{MaxTurns: 10, Hooks: &tn.Hooks{
		AfterRound: func(_ context.Context, ev tn.AfterRoundEvent) (*tn.RoundInjection, error) {
			if !ev.Final || fails == 0 || retries >= 3 {
				return nil, nil
			}
			fails--
			retries++
			return &tn.RoundInjection{Inject: []string{fmt.Sprintf("verify failed (#%d): tests red, fix and finish", retries)}}, nil
		}}})
	res, err := c.Run(context.Background(), "do it", newTK())
	fmt.Println("verify-retry: status", res.Status, "turns", res.Turns, "retries", retries, "err", err, "text", res.Text)

	loop := []step{}
	for i := 0; i < 6; i++ {
		i := i
		loop = append(loop, func(map[string]any) map[string]any { return call(fmt.Sprint("t", i), "noop", map[string]any{}) })
	}
	loop = append(loop, func(map[string]any) map[string]any { return say("finished") })
	srv2 := mock(loop, nil)
	defer srv2.Close()
	noop := tool("noop", "noop", map[string]any{}, func(map[string]any) (string, error) { return "ok", nil })
	c2 := client(srv2.URL, tn.ClientOptions{MaxTurns: 3})
	tk := newTK(noop)
	r1, _ := c2.Ask(context.Background(), "long job", tk, "job-1")
	fmt.Println("resume run1: status", r1.Status, "limit", r1.Limit, "turns", r1.Turns)
	stored, _ := c2.ConversationStore().Get("job-1")
	ids := map[string]bool{}
	for _, m := range stored {
		if mm, _ := m.(map[string]any); mm["role"] == "tool" {
			ids[fmt.Sprint(mm["tool_call_id"])] = true
		}
	}
	dangling := 0
	for _, m := range stored {
		mm, _ := m.(map[string]any)
		if tcs, ok := mm["tool_calls"].([]any); ok {
			for _, t := range tcs {
				if !ids[fmt.Sprint(t.(map[string]any)["id"])] {
					dangling++
				}
			}
		}
	}
	fmt.Println("stored msgs", len(stored), "dangling tool calls", dangling)
	for i := 2; i <= 3; i++ {
		r, err := c2.Ask(context.Background(), "continue", tk, "job-1")
		fmt.Println("resume run", i, ": status", r.Status, "turns", r.Turns, "err", err, "text", r.Text)
	}
}

// Package codemode is an OPT-IN client style: the model sees only REPL and Poll.
// Inside REPL every tool of the wrapped toolkit is tools.<name>(args). Built only
// on the public toolnexus API; core is untouched.
package codemode

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

const Prompt = `You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: `

type Options struct {
	Client tn.ClientOptions
	// Tools is the real toolkit exposed inside the REPL (MCP, skills, builtins...).
	Tools *tn.Toolkit
	// Node is the JS runtime binary, default "node".
	Node string
	// ScriptTimeout caps one script, default 120s.
	ScriptTimeout time.Duration
	// AcknowledgeTrusted silences the one-time trusted-mode warning.
	AcknowledgeTrusted bool
}

type Client struct {
	c     *tn.Client
	front *tn.Toolkit
}

var warned sync.Once

type event struct {
	id  int
	out string
}

const prelude = `const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));`

func NewClient(o Options) (*Client, error) {
	if !o.AcknowledgeTrusted {
		warned.Do(func() {
			fmt.Fprintln(os.Stderr, "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating; only the outer REPL call does. Set AcknowledgeTrusted to silence.")
		})
	}
	node := o.Node
	if node == "" {
		node = "node"
	}
	if _, err := exec.LookPath(node); err != nil {
		return nil, fmt.Errorf("codemode: runtime %q not found: %w", node, err)
	}
	limit := o.ScriptTimeout
	if limit == 0 {
		limit = 120 * time.Second
	}
	var mu sync.Mutex
	var events []event
	var wg sync.WaitGroup
	next := 0

	runScript := func(code string) string {
		ctx, cancel := context.WithTimeout(context.Background(), limit)
		defer cancel()
		cmd := exec.CommandContext(ctx, node, "-e", prelude+"(async()=>{"+code+"\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})")
		in, _ := cmd.StdinPipe()
		outp, _ := cmd.StdoutPipe()
		cmd.Stderr = cmd.Stdout
		if err := cmd.Start(); err != nil {
			return "error: " + err.Error()
		}
		var out strings.Builder
		sc := bufio.NewScanner(outp)
		sc.Buffer(make([]byte, 1<<20), 16<<20)
		for sc.Scan() {
			l := sc.Text()
			if strings.HasPrefix(l, "@@") {
				var rpc struct {
					ID   int
					Name string
					Args map[string]any
				}
				json.Unmarshal([]byte(l[2:]), &rpc)
				go func() {
					r, err := o.Tools.Execute(ctx, rpc.Name, rpc.Args)
					txt := r.Output
					if err != nil {
						txt = "error: " + err.Error()
					}
					b, _ := json.Marshal(map[string]any{"id": rpc.ID, "result": txt})
					mu.Lock()
					fmt.Fprintln(in, string(b))
					mu.Unlock()
				}()
				continue
			}
			out.WriteString(l + "\n")
		}
		if err := cmd.Wait(); ctx.Err() != nil {
			out.WriteString("error: script timed out\n")
		} else if err != nil && out.Len() == 0 {
			out.WriteString("error: " + err.Error() + "\n")
		}
		return strings.TrimSpace(out.String())
	}

	front, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		return nil, err
	}
	front.Register(
		tn.Tool{Name: "REPL", Description: "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
			InputSchema: tn.JSONSchema{"type": "object", "required": []string{"code"}, "properties": map[string]any{
				"code": map[string]any{"type": "string"}, "detach": map[string]any{"type": "boolean"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				code := fmt.Sprint(a["code"])
				if d, _ := a["detach"].(bool); d {
					mu.Lock()
					next++
					id := next
					mu.Unlock()
					wg.Add(1)
					go func() {
						defer wg.Done()
						out := runScript(code)
						mu.Lock()
						events = append(events, event{id, out})
						mu.Unlock()
					}()
					return tn.ToolResult{Output: fmt.Sprintf("script %d detached; call Poll", id)}, nil
				}
				return tn.ToolResult{Output: runScript(code)}, nil
			}},
		tn.Tool{Name: "Poll", Description: "Wait for detached scripts to finish and return their output.",
			InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{}},
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				wg.Wait()
				mu.Lock()
				defer mu.Unlock()
				var s []string
				for _, e := range events {
					s = append(s, fmt.Sprintf("script %d: %s", e.id, e.out))
				}
				events = nil
				if len(s) == 0 {
					return tn.ToolResult{Output: "(no pending events)"}, nil
				}
				return tn.ToolResult{Output: strings.Join(s, "\n")}, nil
			}})
	var names []string
	for _, t := range o.Tools.Tools() {
		names = append(names, t.Name)
	}
	co := o.Client
	co.SystemPrompt = Prompt + strings.Join(names, ", ")
	return &Client{c: tn.CreateClient(co), front: front}, nil
}

func (c *Client) Run(ctx context.Context, prompt string) (tn.RunResult, error) {
	return c.c.Run(ctx, prompt, c.front)
}

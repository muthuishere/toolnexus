//go:build !windows

// End-to-end, black-box tests for the codemode harness, written from the spec
// (SPEC.md "8D.1 Harness adapters", "8D.2 Process ledger", "8D. Runtime protocol v1";
// openspec/changes/harness-adapter-seam specs harness-adapters, code-runtime-protocol
// and process-ledger) and from CHANGELOG 0.32.0 (REPL + Poll over a long-lived node or
// bun session, ops.<name>, print). The "### codemode" subsection of SPEC.md 8D that
// still says tools.<name>/log/per-call Node is stale and is NOT used here.
//
// Public API only. A scripted model runs behind a real HTTP server speaking the OpenAI
// chat-completions wire format; it decides each next step from what it RECEIVED (the
// previous tool messages and the request's tool list / system prompt), and the tests
// assert on the tool results the loop fed back, so a broken harness fails the run.
package codemode_test

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/coderuntime"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
)

// ---------------------------------------------------------------------------
// subprocess hosts: the test binary re-executes itself as a throwaway host
// ---------------------------------------------------------------------------

func TestMain(m *testing.M) {
	switch os.Getenv("CMDE2E_MODE") {
	case "host":
		hostMain()
	case "warn":
		warnMain()
	}
	os.Exit(m.Run())
}

// hostMain is a host process: opens a real codemode session, runs one script so the
// engine child exists, prints "READY <hostpid> <childpid>" and blocks until killed.
func hostMain() {
	a, err := codemode.New(codemode.Options{Runtime: os.Getenv("CMDE2E_RT"), StateDir: os.Getenv("CMDE2E_STATE"), AcknowledgeTrusted: true})
	if err != nil {
		fmt.Println("ERR", err)
		os.Exit(3)
	}
	tk, _ := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	out := a.Tools(tk)
	var repl tn.Tool
	for _, x := range out.Tools() {
		if x.Name == "REPL" {
			repl = x
		}
	}
	if _, err := repl.Execute(map[string]any{"code": "1+1"}, &tn.ToolContext{Ctx: context.Background(), CallID: "h1"}); err != nil {
		fmt.Println("ERR", err)
		os.Exit(3)
	}
	procs, _ := coderuntime.ListProcs(os.Getenv("CMDE2E_STATE"))
	if len(procs) != 1 {
		fmt.Println("ERR ledger entries", len(procs))
		os.Exit(3)
	}
	fmt.Println("READY", os.Getpid(), procs[0].Pid)
	select {}
}

type stubRT struct{}

func (stubRT) Name() string    { return "node" }
func (stubRT) Version() string { return "99.0.0" }
func (stubRT) Open(context.Context, []coderuntime.Operation, coderuntime.SessionOptions) (coderuntime.Session, error) {
	return nil, errors.New("stub")
}
func (stubRT) Close() error { return nil }

// warnMain constructs adapters and exits; the parent reads stderr.
func warnMain() {
	opts := codemode.Options{CodeRuntime: stubRT{}}
	switch os.Getenv("CMDE2E_WARN") {
	case "ack":
		opts.AcknowledgeTrusted = true
	case "hooks":
		opts.InnerHooks = true
		opts.Hooks = &tn.Hooks{}
	case "twice":
	}
	for i := 0; i < 2; i++ {
		a, err := codemode.New(opts)
		if err != nil {
			fmt.Println("ERR", err)
			os.Exit(3)
		}
		_ = a.Close()
	}
	os.Exit(0)
}

// ---------------------------------------------------------------------------
// engines, processes
// ---------------------------------------------------------------------------

// eachEngine runs fn once per available engine (node, then bun); skips when none.
func eachEngine(t *testing.T, fn func(t *testing.T, rt string)) {
	t.Helper()
	var found []string
	for _, e := range []string{"node", "bun"} {
		if _, err := exec.LookPath(e); err == nil {
			found = append(found, e)
		}
	}
	if len(found) == 0 {
		t.Skip("neither node nor bun on PATH")
	}
	for _, e := range found {
		e := e
		t.Run(e, func(t *testing.T) {
			noKids(t) // registered first, so it runs after every client/adapter Close
			fn(t, e)
		})
	}
}

func needNodeBin(t *testing.T) {
	t.Helper()
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not on PATH")
	}
}

// procAlive is true for a live process; a zombie (exited, not yet reaped) is dead.
func procAlive(pid int) bool {
	b, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat")
	if err != nil {
		return false
	}
	s := string(b)
	i := strings.LastIndexByte(s, ')')
	if i < 0 || i+2 >= len(s) {
		return false
	}
	st := s[i+2]
	return st != 'Z' && st != 'X'
}

func waitDead(pid int, within time.Duration) bool {
	for end := time.Now().Add(within); time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
		if !procAlive(pid) {
			return true
		}
	}
	return !procAlive(pid)
}

// tagged lists live engine children whose argv tag starts with prefix.
func tagged(prefix string) map[int]string {
	out := map[int]string{}
	ents, _ := os.ReadDir("/proc")
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || !procAlive(pid) {
			continue
		}
		b, err := os.ReadFile("/proc/" + e.Name() + "/cmdline")
		if err != nil {
			continue
		}
		for _, a := range strings.Split(string(b), "\x00") {
			if strings.HasPrefix(a, "--toolnexus-proc="+prefix) {
				out[pid] = strings.TrimPrefix(a, "--toolnexus-proc=")
			}
		}
	}
	return out
}

func ourPrefix() string { return fmt.Sprintf("s%d-", os.Getpid()) }

// noKids fails the test when an engine child of this test binary outlives it.
func noKids(t *testing.T) {
	t.Helper()
	t.Cleanup(func() {
		var kids map[int]string
		for end := time.Now().Add(4 * time.Second); time.Now().Before(end); time.Sleep(25 * time.Millisecond) {
			if kids = tagged(ourPrefix()); len(kids) == 0 {
				return
			}
		}
		for pid := range kids {
			_ = syscall.Kill(pid, syscall.SIGKILL)
		}
		t.Errorf("engine children survived the test: %v", kids)
	})
}

func ledgerFiles(t *testing.T, state string) []string {
	t.Helper()
	m, _ := filepath.Glob(filepath.Join(state, "procs", "*.json"))
	sort.Strings(m)
	return m
}

// ---------------------------------------------------------------------------
// the scripted model: a real HTTP server speaking OpenAI chat completions
// ---------------------------------------------------------------------------

type wreq struct {
	M     []map[string]any
	Tools []wtool
	Raw   []byte
	Strm  bool
}

type wtool struct {
	Name   string
	Desc   string
	Params map[string]any
}

func parseReq(raw []byte) *wreq {
	var body struct {
		Messages []map[string]any `json:"messages"`
		Tools    []struct {
			Function struct {
				Name   string         `json:"name"`
				Desc   string         `json:"description"`
				Params map[string]any `json:"parameters"`
			} `json:"function"`
		} `json:"tools"`
		Stream bool `json:"stream"`
	}
	_ = json.Unmarshal(raw, &body)
	r := &wreq{M: body.Messages, Raw: raw, Strm: body.Stream}
	for _, x := range body.Tools {
		r.Tools = append(r.Tools, wtool{x.Function.Name, x.Function.Desc, x.Function.Params})
	}
	return r
}

func (r *wreq) system() string {
	if len(r.M) > 0 && r.M[0]["role"] == "system" {
		s, _ := r.M[0]["content"].(string)
		return s
	}
	return ""
}

// turn is the number of assistant messages so far (= the index of the step to take).
func (r *wreq) turn() int {
	n := 0
	for _, m := range r.M {
		if m["role"] == "assistant" {
			n++
		}
	}
	return n
}

// out is the content of the tool message answering call id ("<absent>" when missing).
func (r *wreq) out(id string) string {
	for _, m := range r.M {
		if m["role"] == "tool" && m["tool_call_id"] == id {
			s, _ := m["content"].(string)
			return s
		}
	}
	return "<absent>"
}

func (r *wreq) toolNames() []string {
	var n []string
	for _, x := range r.Tools {
		n = append(n, x.Name)
	}
	return n
}

type wcall struct{ ID, Name, Args string }
type wstep struct {
	Text  string
	Calls []wcall
}

func jargs(m map[string]any) string { b, _ := json.Marshal(m); return string(b) }
func replC(id, code string) wcall   { return wcall{id, "REPL", jargs(map[string]any{"code": code})} }
func replD(id, code string) wcall {
	return wcall{id, "REPL", jargs(map[string]any{"code": code, "detach": true})}
}
func pollC(id string, a map[string]any) wcall { return wcall{id, "Poll", jargs(a)} }
func do(c ...wcall) wstep                     { return wstep{Calls: c} }
func say(s string) wstep                      { return wstep{Text: s} }

type llm struct {
	srv   *httptest.Server
	mu    sync.Mutex
	reqs  []*wreq
	brain func(*wreq) wstep
	hits  atomic.Int64
}

func newLLM(t *testing.T, brain func(*wreq) wstep) *llm {
	t.Helper()
	l := &llm{brain: brain}
	l.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, hr *http.Request) {
		raw, _ := io.ReadAll(hr.Body)
		r := parseReq(raw)
		l.hits.Add(1)
		l.mu.Lock()
		l.reqs = append(l.reqs, r)
		l.mu.Unlock()
		st := l.brain(r)
		if r.Strm {
			writeSSE(w, st)
			return
		}
		msg := map[string]any{"role": "assistant", "content": st.Text}
		finish := "stop"
		if len(st.Calls) > 0 {
			var tcs []any
			for _, c := range st.Calls {
				tcs = append(tcs, map[string]any{"id": c.ID, "type": "function", "function": map[string]any{"name": c.Name, "arguments": c.Args}})
			}
			msg["content"], msg["tool_calls"], finish = nil, tcs, "tool_calls"
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"choices": []any{map[string]any{"message": msg, "finish_reason": finish}},
			"usage":   map[string]any{"prompt_tokens": 10, "completion_tokens": 5},
		})
	}))
	t.Cleanup(l.srv.Close)
	return l
}

func writeSSE(w http.ResponseWriter, st wstep) {
	w.Header().Set("Content-Type", "text/event-stream")
	send := func(v any) {
		b, _ := json.Marshal(v)
		fmt.Fprintf(w, "data: %s\n\n", b)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
	}
	chunk := func(delta map[string]any, finish any) map[string]any {
		return map[string]any{"choices": []any{map[string]any{"index": 0, "delta": delta, "finish_reason": finish}}}
	}
	if len(st.Calls) > 0 {
		send(chunk(map[string]any{"role": "assistant"}, nil))
		for i, c := range st.Calls {
			send(chunk(map[string]any{"tool_calls": []any{map[string]any{"index": i, "id": c.ID, "type": "function",
				"function": map[string]any{"name": c.Name, "arguments": c.Args}}}}, nil))
		}
		send(chunk(map[string]any{}, "tool_calls"))
	} else {
		send(chunk(map[string]any{"role": "assistant"}, nil))
		for _, part := range strings.SplitAfter(st.Text, " ") {
			if part != "" {
				send(chunk(map[string]any{"content": part}, nil))
			}
		}
		send(chunk(map[string]any{}, "stop"))
	}
	send(map[string]any{"choices": []any{}, "usage": map[string]any{"prompt_tokens": 10, "completion_tokens": 5}})
	fmt.Fprint(w, "data: [DONE]\n\n")
}

// ---------------------------------------------------------------------------
// host tools (the toolkit the model must reach only through ops.*)
// ---------------------------------------------------------------------------

type pcall struct {
	Name  string
	Args  map[string]any
	Start time.Time
	End   time.Time
}

type probe struct {
	mu     sync.Mutex
	calls  []pcall
	inNow  int
	inMax  int
	finish []string // tags in completion order (acme_sleep)
	peek   func() string
}

func (p *probe) enter(name string, a map[string]any) func() {
	p.mu.Lock()
	p.inNow++
	if p.inNow > p.inMax {
		p.inMax = p.inNow
	}
	i := len(p.calls)
	p.calls = append(p.calls, pcall{Name: name, Args: a, Start: time.Now()})
	p.mu.Unlock()
	return func() {
		p.mu.Lock()
		p.inNow--
		p.calls[i].End = time.Now()
		p.mu.Unlock()
	}
}

func (p *probe) count(name string) int {
	p.mu.Lock()
	defer p.mu.Unlock()
	n := 0
	for _, c := range p.calls {
		if c.Name == name {
			n++
		}
	}
	return n
}

func (p *probe) last(name string) map[string]any {
	p.mu.Lock()
	defer p.mu.Unlock()
	for i := len(p.calls) - 1; i >= 0; i-- {
		if p.calls[i].Name == name {
			return p.calls[i].Args
		}
	}
	return nil
}

func num(v any) float64 { f, _ := v.(float64); return f }

func schema(req []string, props map[string]any) tn.JSONSchema {
	return tn.JSONSchema{"type": "object", "required": req, "properties": props}
}

func str() map[string]any { return map[string]any{"type": "string"} }
func nbr() map[string]any { return map[string]any{"type": "number"} }

func examplesSkills(t *testing.T) string {
	t.Helper()
	d, _ := filepath.Abs("../../../examples/skills")
	if _, err := os.Stat(filepath.Join(d, "hello-world", "SKILL.md")); err != nil {
		t.Fatalf("shared fixture examples/skills/hello-world missing: %v", err)
	}
	return d
}

// buildKit: default builtins, the hello-world skill, MCP-sourced tools (no server),
// custom and native tools. Everything the model may only reach as ops.<name>.
func buildKit(t *testing.T, p *probe) *tn.Toolkit {
	t.Helper()
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{SkillsDir: []string{examplesSkills(t)}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tk.Close)
	ro := &tn.ToolHints{ReadOnly: true}
	tk.Register(
		tn.Tool{Name: "files_read_file", Source: tn.SourceMCP, Hints: ro, Description: "Read a file from the project.\nPaths are relative.",
			InputSchema: schema([]string{"path"}, map[string]any{"path": str()}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("files_read_file", a)()
				return tn.ToolResult{Output: "content:" + fmt.Sprint(a["path"])}, nil
			}},
		tn.Tool{Name: "files_write_file", Source: tn.SourceMCP, Description: "Write a file.",
			InputSchema: schema([]string{"path", "content"}, map[string]any{"path": str(), "content": str()}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("files_write_file", a)()
				return tn.ToolResult{Output: "wrote " + fmt.Sprint(a["path"])}, nil
			}},
		tn.Tool{Name: "files_echo", Source: tn.SourceMCP, Description: "Echo the text argument.",
			InputSchema: schema([]string{"text"}, map[string]any{"text": str()}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("files_echo", a)()
				return tn.ToolResult{Output: "echo:" + fmt.Sprint(a["text"])}, nil
			}},
		tn.Tool{Name: "files_fail", Source: tn.SourceMCP, Description: "Always fails.", InputSchema: schema(nil, map[string]any{}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("files_fail", a)()
				return tn.ToolResult{Output: "it broke", IsError: true}, nil
			}},
		tn.Tool{Name: "acme_add", Source: tn.SourceCustom, Description: "Add two numbers.",
			InputSchema: schema([]string{"a", "b"}, map[string]any{"a": nbr(), "b": nbr()}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("acme_add", a)()
				return tn.ToolResult{Output: strconv.FormatFloat(num(a["a"])+num(a["b"]), 'f', -1, 64)}, nil
			}},
		tn.Tool{Name: "acme_sleep", Source: tn.SourceNative, Description: "Sleep ms then return tag.",
			InputSchema: schema([]string{"ms"}, map[string]any{"ms": nbr(), "tag": str()}),
			Execute: func(a map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("acme_sleep", a)()
				select {
				case <-time.After(time.Duration(num(a["ms"])) * time.Millisecond):
				case <-func() <-chan struct{} {
					if tc != nil && tc.Ctx != nil {
						return tc.Ctx.Done()
					}
					return nil
				}():
				}
				p.mu.Lock()
				p.finish = append(p.finish, fmt.Sprint(a["tag"]))
				p.mu.Unlock()
				return tn.ToolResult{Output: fmt.Sprint(a["tag"])}, nil
			}},
		tn.Tool{Name: "acme_mark", Source: tn.SourceCustom, Description: "Record that it ran.", InputSchema: schema(nil, map[string]any{"n": nbr()}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("acme_mark", a)()
				return tn.ToolResult{Output: "marked"}, nil
			}},
		tn.Tool{Name: "acme_peek", Source: tn.SourceCustom, Description: "Host introspection hook.", InputSchema: schema(nil, map[string]any{}),
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				defer p.enter("acme_peek", a)()
				if p.peek != nil {
					return tn.ToolResult{Output: p.peek()}, nil
				}
				return tn.ToolResult{Output: ""}, nil
			}},
	)
	return tk
}

// ---------------------------------------------------------------------------
// the environment: model + toolkit + codemode adapter layered on a real client
// ---------------------------------------------------------------------------

type envCfg struct {
	Opts  codemode.Options
	CO    tn.ClientOptions
	Hooks *tn.Hooks // given to the client AND to Options.Hooks
	// HostTurns keeps ClientOptions.MaxTurns as given (default: 60 so long scripted runs fit).
	HostTurns bool
	// Fast injects a runtime with a short host watchdog (grace 300ms, reply timeout 1s).
	Fast bool
}

type env struct {
	t     *testing.T
	rt    string
	state string
	p     *probe
	tk    *tn.Toolkit
	l     *llm
	h     *codemode.Adapter
	c     *tn.Client
}

const hostPrompt = "HOST-PROMPT: you are the host agent."

func newEnv(t *testing.T, rt string, brain func(*wreq) wstep, mod func(*envCfg)) *env {
	t.Helper()
	cfg := &envCfg{}
	if mod != nil {
		mod(cfg)
	}
	e := &env{t: t, rt: rt, p: &probe{}}
	e.state = cfg.Opts.StateDir
	if e.state == "" {
		e.state = t.TempDir()
	}
	e.tk = buildKit(t, e.p)
	e.l = newLLM(t, brain)
	cfg.Opts.Runtime, cfg.Opts.StateDir = rt, e.state
	if !cfg.Opts.AcknowledgeTrusted {
		cfg.Opts.AcknowledgeTrusted = true
	}
	if cfg.Hooks != nil {
		cfg.CO.Hooks = cfg.Hooks
		if cfg.Opts.Hooks == nil {
			cfg.Opts.Hooks = cfg.Hooks
		}
	}
	if cfg.Fast {
		crt, err := coderuntime.New(rt, coderuntime.Config{StateDir: e.state, WatchdogGrace: 300 * time.Millisecond, ReplyTimeout: time.Second, DefaultTimeout: cfg.Opts.ScriptTimeout})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = crt.Close() })
		cfg.Opts.CodeRuntime = crt
	}
	h, err := codemode.New(cfg.Opts)
	if err != nil {
		t.Fatalf("codemode.New: %v", err)
	}
	e.h = h
	cfg.CO.BaseURL, cfg.CO.Style, cfg.CO.Model, cfg.CO.APIKey = e.l.srv.URL, tn.StyleOpenAI, "scripted", "YOUR_KEY_HERE"
	if cfg.CO.SystemPrompt == "" {
		cfg.CO.SystemPrompt = hostPrompt
	}
	cfg.CO.Retries = 1
	if !cfg.HostTurns {
		cfg.CO.MaxTurns = 60
	}
	e.c = tn.CreateClient(cfg.CO).WithHarness(h)
	t.Cleanup(func() { _ = e.c.Close() })
	return e
}

// run executes one prompt and asserts the run ended "done" with text "fin".
func (e *env) run(prompt string) tn.RunResult {
	e.t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	res, err := e.c.Run(ctx, prompt, e.tk)
	if err != nil {
		e.t.Fatalf("run: %v", err)
	}
	if res.Status != "done" || res.Text != "fin" {
		e.t.Fatalf("run ended status=%q text=%q (limit %q); tool calls: %s", res.Status, res.Text, res.Limit, dump(res.ToolCalls))
	}
	return res
}

func dump(cs []tn.ToolCall) string {
	var b strings.Builder
	for _, c := range cs {
		fmt.Fprintf(&b, "\n  %s(%v) err=%v -> %q", c.Name, c.Args, c.IsError, c.Output)
	}
	return b.String()
}

func eq(t *testing.T, what, got, want string) {
	t.Helper()
	if got != want {
		t.Errorf("%s:\n  got  %q\n  want %q", what, got, want)
	}
}

// outs is the output of every tool call of a run, in order.
func outs(res tn.RunResult) []string {
	var o []string
	for _, c := range res.ToolCalls {
		o = append(o, c.Output)
	}
	return o
}

// script plays a fixed list of calls, one turn each, then answers "fin".
func script(calls ...wcall) func(*wreq) wstep {
	return func(r *wreq) wstep {
		if i := r.turn(); i < len(calls) {
			return do(calls[i])
		}
		return say("fin")
	}
}

// ---------------------------------------------------------------------------
// 1. tool surface and prompt
// ---------------------------------------------------------------------------

func TestE2E_ToolSurface(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		dir := t.TempDir()
		file := filepath.Join(dir, "note.txt")
		_ = os.WriteFile(file, []byte("builtin-read-marker\n"), 0o644)
		brain := func(r *wreq) wstep {
			switch r.turn() {
			case 0:
				return do(replC("c1", fmt.Sprintf(`const rd = await ops.read({path: %q})
const sk = await ops.skill({name: 'hello-world'})
const parts = [rd.includes('builtin-read-marker'), await ops.files_echo({text: 'mcp'}), await ops.acme_add({a: 2, b: 3}), sk.includes('Hello World Skill'), (await ops.glob({pattern: '*.txt', path: %q})).includes('note.txt')]
parts.join('|')`, file, dir)))
			case 1: // the model tries a host tool directly: it is not on the surface
				return do(wcall{"c2", "read", jargs(map[string]any{"path": file})}, wcall{"c3", "acme_add", jargs(map[string]any{"a": 1, "b": 1})}, wcall{"c4", "skill", jargs(map[string]any{"name": "hello-world"})})
			}
			return say("fin")
		}
		e := newEnv(t, rt, brain, nil)
		before := len(e.tk.Tools())
		res := e.run("go")
		o := outs(res)
		eq(t, "script reaching builtin, MCP, custom and skill as ops", o[0], "true|echo:mcp|5|true|true")
		for i, id := range []string{"read", "acme_add", "skill"} {
			if !res.ToolCalls[1+i].IsError {
				t.Errorf("direct call of %s must be an error (it is not a model tool), got %q", id, o[1+i])
			}
		}
		if e.p.count("acme_add") != 1 {
			t.Errorf("acme_add must have run only via ops (1 call), ran %d", e.p.count("acme_add"))
		}
		if len(e.tk.Tools()) != before {
			t.Errorf("the host toolkit was mutated: %d -> %d tools", before, len(e.tk.Tools()))
		}
		e.l.mu.Lock()
		defer e.l.mu.Unlock()
		for i, r := range e.l.reqs {
			if got := strings.Join(r.toolNames(), ","); got != "REPL,Poll" {
				t.Fatalf("request %d: model-visible tools = %s, want exactly REPL,Poll", i, got)
			}
			if !strings.HasPrefix(r.system(), hostPrompt) {
				t.Errorf("request %d: system prompt does not start with the host prompt: %q", i, r.system())
			}
			if strings.Count(r.system(), hostPrompt) != 1 {
				t.Errorf("host prompt must appear once: %q", r.system())
			}
		}
		r0 := e.l.reqs[0]
		for _, kw := range []string{"REPL", "Poll", "ops.", "Promise.all", "detach"} {
			if !strings.Contains(r0.system(), kw) {
				t.Errorf("codemode prompt must mention %q: %q", kw, r0.system())
			}
		}
		// the parameter schemas the spec gives: REPL(code, detach?) and Poll(handle?, wait?)
		for _, x := range r0.Tools {
			props, _ := x.Params["properties"].(map[string]any)
			req, _ := x.Params["required"].([]any)
			ptype := func(k string) any { m, _ := props[k].(map[string]any); return m["type"] }
			switch x.Name {
			case "REPL":
				if len(props) != 2 || ptype("code") != "string" || ptype("detach") != "boolean" || len(req) != 1 || req[0] != "code" {
					t.Errorf("REPL schema = %v", x.Params)
				}
				for _, op := range []string{"ops.read(", "ops.acme_add(", "ops.files_echo(", "ops.skill("} {
					if !strings.Contains(x.Desc, op) {
						t.Errorf("REPL description must list %s: %q", op, x.Desc)
					}
				}
				if strings.Contains(x.Desc, "Paths are relative") {
					t.Errorf("REPL description lists only the first line of an op's description: %q", x.Desc)
				}
			case "Poll":
				if len(props) != 2 || ptype("handle") != "string" || ptype("wait") != "boolean" || len(req) != 0 {
					t.Errorf("Poll schema = %v", x.Params)
				}
			}
		}
	})
}

// With Options.Tools the system prompt itself lists the operations; the host prompt
// is still first and nothing is replaced. A harness-free client shows the full list.
func TestE2E_PromptListsOpsAndPlainClientIsUnchanged(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		p := &probe{}
		kit := buildKit(t, p)
		e := newEnv(t, rt, script(replC("c1", "1")), func(c *envCfg) { c.Opts.Tools = kit })
		e.tk = kit
		e.run("go")
		sys := e.l.reqs[0].system()
		if !strings.HasPrefix(sys, hostPrompt+"\n\n") {
			t.Fatalf("host prompt must be first, then a blank line: %q", sys)
		}
		for _, s := range []string{"- ops.acme_add({a, b})", "- ops.files_read_file({path})", "- ops.skill({name})"} {
			if !strings.Contains(sys, s) {
				t.Errorf("prompt must list %q:\n%s", s, sys)
			}
		}
		if !strings.Contains(sys, "hello-world") {
			t.Errorf("the host toolkit's skills prompt must survive the harness: %q", sys)
		}
		// no harness: byte-identical plain client, the full tool list
		l := newLLM(t, func(r *wreq) wstep { return say("fin") })
		plain := tn.CreateClient(tn.ClientOptions{BaseURL: l.srv.URL, Style: tn.StyleOpenAI, Model: "m", APIKey: "YOUR_KEY_HERE", SystemPrompt: hostPrompt})
		if _, err := plain.Run(context.Background(), "x", kit); err != nil {
			t.Fatal(err)
		}
		names := l.reqs[0].toolNames()
		if len(names) < 10 || !contains(names, "acme_add") || contains(names, "REPL") || contains(names, "Poll") {
			t.Errorf("a client without a harness must keep the plain surface, got %v", names)
		}
		if !strings.HasPrefix(l.reqs[0].system(), hostPrompt) || strings.Contains(l.reqs[0].system(), "REPL") {
			t.Errorf("plain client prompt changed: %q", l.reqs[0].system())
		}
	})
}

func contains(s []string, x string) bool {
	for _, v := range s {
		if v == x {
			return true
		}
	}
	return false
}

// Registering a tool on the host between runs changes the operations, never the
// model-visible tool list; the session keeps its variables.
func TestE2E_ToolkitChangeDoesNotChangeSurface(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		phase := atomic.Int32{}
		brain := func(r *wreq) wstep {
			if phase.Load() == 0 {
				if r.turn() == 0 {
					return do(replC("c1", "const keepme = 41\nawait ops.acme_add({a:1,b:1})"))
				}
				return say("fin")
			}
			if r.turn() == 0 {
				return do(replC("c2", "keepme + 1 + Number(await ops.acme_late({}))"))
			}
			return say("fin")
		}
		e := newEnv(t, rt, brain, nil)
		e.run("one")
		phase.Store(1)
		e.tk.Register(tn.Tool{Name: "acme_late", Source: tn.SourceCustom, Description: "added after the client was built",
			InputSchema: schema(nil, map[string]any{}),
			Execute:     func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { return tn.ToolResult{Output: "100"}, nil }})
		res := e.run("two")
		eq(t, "late tool is an op in the next run, scope survived the operation change", res.ToolCalls[0].Output, "142")
		e.l.mu.Lock()
		defer e.l.mu.Unlock()
		for i, r := range e.l.reqs {
			if got := strings.Join(r.toolNames(), ","); got != "REPL,Poll" {
				t.Errorf("request %d: tools = %s", i, got)
			}
		}
		last := e.l.reqs[len(e.l.reqs)-1]
		for _, x := range last.Tools {
			if x.Name == "REPL" && !strings.Contains(x.Desc, "ops.acme_late(") {
				t.Errorf("REPL description must list the new op: %q", x.Desc)
			}
		}
	})
}

// ---------------------------------------------------------------------------
// 2. session state, results, pre-flight, errors
// ---------------------------------------------------------------------------

func TestE2E_SessionStateAndResults(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		codes := []string{
			"const a = 40\nlet b = 2\nfunction add(x, y) { return x + y }\nclass Box { constructor(v) { this.v = v } }\nvar legacy = 'v'\nnull",
			"add(a, b)",
			"new Box(7).v + b",
			"b = 10\nb",
			"[1, 2, 3].map(x => x * 2)",
			"({k: 'v', n: [1, {z: null}]})",
			"print('p1')\nprint('p2', 3, {x: 1})\n'last'",
			"print('only prints')",
			"const {d1, d2: [d3]} = {d1: 'one', d2: ['three']}\nd1 + d3 + legacy",
			"const a = 1\na + 1", // redeclaration is allowed
			"a",
			"throw new Error('kaboom')",
			"undefinedName",
			"a + ' still here'",
			"await ops.acme_add({a: 1, b: 1})\nawait ops.acme_ad({a: 1, b: 1})", // unknown op: nothing runs
			"await ops.acme_mark({n: 1})\nconst = ;",                            // syntax error: nothing runs
			"await ops.files_fail({})",
			"let caught\ntry { await ops.files_fail({}) } catch (e) { caught = 'caught ' + e.message }\ncaught",
			"await ops.acme_mark({n: 7})\n'ok'",
			"[1,2,3]\n.map(x => x + 1)\n.join('-')",
			"const tpl = `a${`b${1 + 1}`}c`\ntpl",
			"undefined",
			"input",
		}
		var ids []wcall
		for i, c := range codes {
			ids = append(ids, replC(fmt.Sprintf("c%d", i+1), c))
		}
		e := newEnv(t, rt, script(ids...), nil)
		res := e.run("go")
		got := outs(res)
		want := []string{
			"(no output)", "42", "9", "10", "[2,4,6]", `{"k":"v","n":[1,{"z":null}]}`,
			"p1\np2 3 {\"x\":1}\nlast", "only prints", "onethreev", "2", "1",
			"error: kaboom", "error: ReferenceError: undefinedName is not defined", "1 still here",
		}
		for i, w := range want {
			eq(t, fmt.Sprintf("c%d %q", i+1, codes[i]), got[i], w)
		}
		// unknown op: check failed with position and did-you-mean; the first line did not run
		if !strings.HasPrefix(got[14], "error: check failed\n") || !strings.Contains(got[14], "2:") || !strings.Contains(got[14], "acme_ad") || !strings.Contains(got[14], "did you mean acme_add") {
			t.Errorf("unknown op output: %q", got[14])
		}
		if !strings.HasPrefix(got[15], "error: check failed\n") || !regexp.MustCompile(`(?m)^\d+:\d+ `).MatchString(got[15]) {
			t.Errorf("syntax error output (want 'error: check failed' then line:col diagnostics): %q", got[15])
		}
		if n := e.p.count("acme_mark"); n != 1 {
			t.Errorf("acme_mark ran %d times; the failed-check scripts must run nothing (only c19 may) ", n)
		}
		if n := e.p.count("acme_add"); n != 0 {
			t.Errorf("acme_add ran %d times; the unknown-op script must not have executed its first line", n)
		}
		eq(t, "uncaught op failure is error: <tool output>", got[16], "error: it broke")
		eq(t, "caught op failure", got[17], "caught it broke")
		eq(t, "script after failures", got[18], "ok")
		eq(t, "line-continuation chain", got[19], "2-3-4")
		eq(t, "nested template", got[20], "ab2c")
		eq(t, "undefined result prints nothing", got[21], "(no output)")
		eq(t, "input is a defined global (null/undefined when none)", got[22], "(no output)")
		flags := []bool{false, false, false, false, false, false, false, false, false, false, false, true, true, false, true, true, true}
		for i, f := range flags {
			if res.ToolCalls[i].IsError != f {
				t.Errorf("c%d IsError = %v want %v (%q)", i+1, res.ToolCalls[i].IsError, f, res.ToolCalls[i].Output)
			}
		}
	})
}

// ---------------------------------------------------------------------------
// 3. fan-out
// ---------------------------------------------------------------------------

func TestE2E_FanOutRunsInParallelAndKeepsOrder(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		codes := []wcall{
			replC("c1", `const t0 = Date.now()
const r = await Promise.all([1, 2, 3, 4].map(i => ops.acme_sleep({ms: 400, tag: 't' + i})))
print(r.join(','))
Date.now() - t0 < 1100`),
			replC("c2", `const r = await Promise.all([['A', 300], ['B', 40], ['C', 150]].map(([tag, ms]) => ops.acme_sleep({ms, tag})))
r.join('')`),
			replC("c3", `const seq = []
for (const i of [1, 2, 3]) seq.push(await ops.acme_sleep({ms: 120, tag: 's' + i}))
seq.join(',')`),
			replC("c4", `const r = await Promise.all([ops.acme_add({a: 1, b: 2}), ops.files_echo({text: 'x'}), (async () => (await ops.acme_add({a: 10, b: 20})) * 2)()])
JSON.stringify(r)`),
		}
		e := newEnv(t, rt, script(codes...), nil)
		res := e.run("go")
		o := outs(res)
		eq(t, "4 parallel sleeps: ordered results + under the serial time", o[0], "t1,t2,t3,t4\ntrue")
		eq(t, "results come back in argument order, not finish order", o[1], "ABC")
		eq(t, "sequential control", o[2], "s1,s2,s3")
		eq(t, "mixed fan-out", o[3], `["3","echo:x",60]`)
		e.p.mu.Lock()
		defer e.p.mu.Unlock()
		if e.p.inMax < 4 {
			t.Errorf("host saw at most %d inner calls in flight, want >= 4 (Promise.all must be concurrent end to end)", e.p.inMax)
		}
		if got := strings.Join(e.p.finish[4:7], ""); got != "BCA" {
			t.Errorf("completion order of the 300/40/150ms sleeps = %q, want BCA (they overlap)", got)
		}
	})
}

// ---------------------------------------------------------------------------
// 4. detach + Poll
// ---------------------------------------------------------------------------

var detachedRE = regexp.MustCompile(`^script (\S+) detached; call Poll$`)

func TestE2E_DetachAndPoll(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		var h1, h2, h3 string
		brain := func(r *wreq) wstep {
			switch r.turn() {
			case 0:
				return do(pollC("c0", map[string]any{})) // nothing detached yet
			case 1:
				return do(replD("c1", "print('start')\nawait ops.acme_sleep({ms: 700, tag: 'slow'})\nprint('end')\n'late'"))
			case 2:
				if m := detachedRE.FindStringSubmatch(r.out("c1")); m != nil {
					h1 = m[1]
				}
				// the REPL turn came back at once; the script is still running
				return do(pollC("c2", map[string]any{"wait": false}))
			case 3:
				return do(pollC("c3", map[string]any{"handle": h1})) // waits for that one
			case 4:
				return do(pollC("c4", map[string]any{})) // collected already
			case 5:
				return do(pollC("c5", map[string]any{"handle": h1})) // finished runs stay pollable
			case 6:
				return do(replD("c6", "1 + 1"), replD("c7", "await ops.acme_sleep({ms: 150, tag: 'two'})\nthrow new Error('detached boom')"))
			case 7:
				h2, h3 = handleOf(r.out("c6")), handleOf(r.out("c7"))
				return do(pollC("c8", map[string]any{}))
			case 8:
				return do(pollC("c9", map[string]any{"handle": "does-not-exist"}))
			}
			return say("fin")
		}
		e := newEnv(t, rt, brain, nil)
		start := time.Now()
		res := e.run("go")
		o := outs(res)
		eq(t, "Poll with nothing detached", o[0], "(no pending events)")
		if !detachedRE.MatchString(o[1]) {
			t.Fatalf("detach reply must be 'script <n> detached; call Poll', got %q", o[1])
		}
		if time.Since(start) > 25*time.Second {
			t.Errorf("too slow")
		}
		if !strings.HasPrefix(o[2], "script "+h1+" (running)") && o[2] != "(no pending events)" {
			t.Errorf("wait:false while running should show the running script or nothing, got %q", o[2])
		}
		if strings.Contains(o[2], "late") {
			t.Errorf("wait:false must not wait for completion: %q", o[2])
		}
		want := "script " + h1 + ": "
		if !strings.HasPrefix(o[3], want) || !strings.HasSuffix(o[3], "late") || !strings.Contains(o[3], "end") {
			t.Errorf("Poll(handle) = %q, want %q... ending in the script's value (events then value)", o[3], want)
		}
		if !strings.Contains(o[2]+o[3], "start") {
			t.Errorf("the print before the detach point must reach the model through a poll: %q / %q", o[2], o[3])
		}
		eq(t, "Poll after collection (no handle)", o[4], "(no pending events)")
		if !strings.HasPrefix(o[5], "script "+h1) || !strings.Contains(o[5], "late") {
			t.Errorf("a finished run must stay pollable by handle, got %q", o[5])
		}
		if h2 == "" || h3 == "" || h2 == h3 || h2 == h1 {
			t.Fatalf("handles must be distinct: %q %q %q", h1, h2, h3)
		}
		lines := strings.Split(o[8], "\n")
		if len(lines) != 2 || lines[0] != "script "+h2+": 2" || lines[1] != "script "+h3+": error: detached boom" {
			t.Errorf("Poll with no handle returns one line per detached script, in order: %q", o[8])
		}
		if !strings.HasPrefix(o[9], "script does-not-exist: error") {
			t.Errorf("polling an unknown handle: %q", o[9])
		}
	})
}

func handleOf(s string) string {
	if m := detachedRE.FindStringSubmatch(s); m != nil {
		return m[1]
	}
	return ""
}

// ---------------------------------------------------------------------------
// 5. InnerHooks
// ---------------------------------------------------------------------------

type hev struct {
	Phase, Name, ID, Parent string
	Args                    map[string]any
	Hints                   *tn.ToolHints
	Out                     string
}

type hrec struct {
	mu     sync.Mutex
	ev     []hev
	before func(tn.BeforeToolEvent) *tn.ToolOverride
	after  func(tn.AfterToolEvent) *tn.ToolOverride
}

func (h *hrec) hooks(tag string) *tn.Hooks {
	return &tn.Hooks{
		BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			h.mu.Lock()
			h.ev = append(h.ev, hev{"before" + tag, ev.Name, ev.ID, ev.ParentID, ev.Args, ev.Hints, ""})
			h.mu.Unlock()
			if h.before != nil {
				return h.before(ev), nil
			}
			return nil, nil
		},
		AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			h.mu.Lock()
			h.ev = append(h.ev, hev{"after" + tag, ev.Name, ev.ID, ev.ParentID, ev.Args, nil, ev.Result.Output})
			h.mu.Unlock()
			if h.after != nil {
				return h.after(ev), nil
			}
			return nil, nil
		},
	}
}

func (h *hrec) of(phase string) []hev {
	h.mu.Lock()
	defer h.mu.Unlock()
	var o []hev
	for _, e := range h.ev {
		if e.Phase == phase {
			o = append(o, e)
		}
	}
	return o
}

func TestE2E_InnerHooksOffByDefault(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		h := &hrec{}
		denyAll := func(ev tn.BeforeToolEvent) *tn.ToolOverride {
			if ev.Name != "REPL" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "SHOULD NOT BE REACHED", IsError: true}}
			}
			return nil
		}
		h.before = denyAll
		e := newEnv(t, rt, script(replC("c1", "await ops.files_write_file({path: '/w', content: 'x'}) + '|' + await ops.acme_add({a: 1, b: 2})")),
			func(c *envCfg) { c.Hooks = h.hooks("") })
		res := e.run("go")
		eq(t, "inner calls ran straight on the toolkit, no gate", res.ToolCalls[0].Output, "wrote /w|3")
		for _, ev := range h.ev {
			if ev.Name != "REPL" {
				t.Errorf("hook fired for inner op %s with InnerHooks off", ev.Name)
			}
		}
		if len(h.of("before")) != 1 || len(h.of("after")) != 1 {
			t.Errorf("the outer REPL call must pass the hooks exactly once: %+v", h.ev)
		}
		if h.ev[0].Parent != "" {
			t.Errorf("outer call has no ParentID, got %q", h.ev[0].Parent)
		}
	})
}

func TestE2E_InnerHooksOn(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		h := &hrec{}
		h.before = func(ev tn.BeforeToolEvent) *tn.ToolOverride {
			switch ev.Name {
			case "files_write_file":
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "policy: no writes", IsError: true}}
			case "acme_add":
				return &tn.ToolOverride{Args: map[string]any{"a": float64(100), "b": float64(1)}}
			}
			return nil
		}
		h.after = func(ev tn.AfterToolEvent) *tn.ToolOverride {
			if ev.Name == "files_read_file" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "[redacted]"}}
			}
			return nil
		}
		code1 := `const rd = await ops.files_read_file({path: '/secret'})
const sum = await ops.acme_add({a: 1, b: 2})
let w
try { await ops.files_write_file({path: '/w', content: 'x'}); w = 'wrote' } catch (e) { w = 'denied:' + e.message }
[rd, sum, w].join(' | ')`
		code2 := `const rs = await Promise.all([ops.files_echo({text: 'p'}), ops.files_echo({text: 'q'}), ops.files_echo({text: 'r'})])
rs.join(',')`
		e := newEnv(t, rt, script(replC("call_7", code1), replC("call_8", code2)),
			func(c *envCfg) { c.Hooks = h.hooks(""); c.Opts.InnerHooks = true })
		res := e.run("go")
		o := outs(res)
		eq(t, "gate + arg rewrite + result rewrite honoured inside the script", o[0], "[redacted] | 101 | denied:policy: no writes")
		eq(t, "fan-out through hooks", o[1], "echo:p,echo:q,echo:r")
		if e.p.count("files_write_file") != 0 {
			t.Errorf("a BeforeTool deny must stop the inner call; the tool ran")
		}
		if a := e.p.last("acme_add"); num(a["a"]) != 100 || num(a["b"]) != 1 {
			t.Errorf("the rewritten args must reach the tool, got %v", a)
		}
		ids := map[string]bool{}
		idRE := regexp.MustCompile(`^(call_[78])\.(\d+)$`)
		inner := 0
		for _, ev := range h.of("before") {
			if ev.Name == "REPL" {
				if ev.Parent != "" {
					t.Errorf("REPL's own event must have no ParentID: %+v", ev)
				}
				continue
			}
			inner++
			m := idRE.FindStringSubmatch(ev.ID)
			if m == nil || m[1] != ev.Parent {
				t.Errorf("inner id/parent = %q/%q, want <REPL call id>.<n> with ParentID = that REPL call id", ev.ID, ev.Parent)
			}
			if ids[ev.ID] {
				t.Errorf("inner call id %q reused", ev.ID)
			}
			ids[ev.ID] = true
			if ev.Name == "files_read_file" && (ev.Hints == nil || !ev.Hints.ReadOnly) {
				t.Errorf("inner BeforeToolEvent must carry the tool's Hints for permission gates: %+v", ev)
			}
		}
		if inner != 3+3 {
			t.Errorf("BeforeTool fired %d times for inner calls, want 6 (3 + 3)", inner)
		}
		// AfterTool fires for each inner call that ran (a denied call does not reach it), same id and parent
		afters := 0
		for _, ev := range h.of("after") {
			if ev.Name == "REPL" {
				continue
			}
			afters++
			if !ids[ev.ID] || !strings.HasPrefix(ev.ID, ev.Parent+".") {
				t.Errorf("AfterTool event %+v does not pair with a BeforeTool id", ev)
			}
		}
		if afters != 5 {
			t.Errorf("AfterTool fired %d times for inner calls, want 5 (the denied write is answered by the gate)", afters)
		}
		if !(len(h.of("before")) == 8 && len(h.of("after")) == 7) {
			t.Errorf("before/after totals = %d/%d, want 8 (2 REPL + 6) / 7 (2 REPL + 5)", len(h.of("before")), len(h.of("after")))
		}
	})
}

func TestE2E_InnerHooksGateTheOuterREPLToo(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		h := &hrec{}
		h.before = func(ev tn.BeforeToolEvent) *tn.ToolOverride {
			if ev.Name == "REPL" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "REPL denied by host", IsError: true}}
			}
			return nil
		}
		e := newEnv(t, rt, script(replC("c1", "await ops.acme_mark({})")), func(c *envCfg) { c.Hooks = h.hooks("") })
		res := e.run("go")
		eq(t, "denied outer call", res.ToolCalls[0].Output, "REPL denied by host")
		if e.p.count("acme_mark") != 0 {
			t.Error("the script ran although the REPL call was denied")
		}
		if n := len(ledgerFiles(t, e.state)); n != 0 {
			t.Errorf("a denied REPL must not even spawn an engine child; ledger has %d entries", n)
		}
	})
}

// InnerHooks=true with no Hooks must not crash; inner calls run directly.
func TestE2E_InnerHooksWithoutHooks(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		e := newEnv(t, rt, script(replC("c1", "await ops.acme_add({a: 4, b: 5})")), func(c *envCfg) { c.Opts.InnerHooks = true })
		eq(t, "no hooks", e.run("go").ToolCalls[0].Output, "9")
	})
}

type orderHarness struct{ log *[]string }

func (o orderHarness) Tools(b *tn.Toolkit) *tn.Toolkit      { return b }
func (o orderHarness) Prompt(b string) string               { return b + "\n\nSECOND-HARNESS" }
func (o orderHarness) ClientOverrides() *tn.ClientOverrides { return nil }
func (o orderHarness) Close() error                         { return nil }
func (o orderHarness) Hooks() *tn.Hooks {
	return &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		*o.log = append(*o.log, "harness:"+ev.Name)
		return nil, nil
	}}
}

func TestE2E_HostHooksChainHostFirst(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		var order []string
		var mu sync.Mutex
		host := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			mu.Lock()
			order = append(order, "host:"+ev.Name)
			mu.Unlock()
			return nil, nil
		}}
		e := newEnv(t, rt, script(replC("c1", "'x'")), func(c *envCfg) { c.CO.Hooks = host })
		e.c = e.c.WithHarness(orderHarness{&order})
		e.run("go")
		eq(t, "hook order for the REPL call", strings.Join(order, ","), "host:REPL,harness:REPL")
		if sys := e.l.reqs[0].system(); !strings.HasPrefix(sys, hostPrompt) || !(strings.Index(sys, "REPL") > len(hostPrompt) && strings.Index(sys, "REPL") < strings.Index(sys, "SECOND-HARNESS")) {
			t.Errorf("prompts must layer host -> codemode -> second harness: %q", sys)
		}
	})
}

// ---------------------------------------------------------------------------
// 6. errors, limits, cleanup
// ---------------------------------------------------------------------------

func TestE2E_AsyncTimeoutKeepsSessionAndKillsNothingElse(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		e := newEnv(t, rt, script(
			replC("c1", "const keep = 5\nnull"),
			replC("c2", "try { await new Promise(r => setTimeout(r, 30000)) } finally { print('finally ran') }\nawait ops.acme_mark({})"),
			replC("c3", "keep + 1"),
		), func(c *envCfg) { c.Opts.ScriptTimeout = 600 * time.Millisecond })
		start := time.Now()
		o := outs(e.run("go"))
		if time.Since(start) > 15*time.Second {
			t.Errorf("run took %s", time.Since(start))
		}
		eq(t, "timeout message", o[1], "error: script timed out")
		eq(t, "variables survive an engine-side timeout", o[2], "6")
		time.Sleep(200 * time.Millisecond)
		if e.p.count("acme_mark") != 0 {
			t.Error("a timed-out script must stop for good (uncatchable)")
		}
	})
}

// needProc skips a test that observes processes and sockets through Linux's /proc.
func needProc(t *testing.T) {
	t.Helper()
	if _, err := os.Stat("/proc/self/stat"); err != nil {
		t.Skip("reads /proc (Linux only)")
	}
}

func TestE2E_SyncLoopIsKilledByHostWatchdog(t *testing.T) {
	needProc(t)
	eachEngine(t, func(t *testing.T, rt string) {
		var pid1 int
		e := newEnv(t, rt, script(
			replC("c1", "const keep = 1\nawait ops.acme_peek({})"),
			replC("c2", "while (true) {}"),
			replC("c3", "typeof keep"),
			replC("c4", "const fresh = 2\nfresh"),
		), func(c *envCfg) { c.Opts.ScriptTimeout = 500 * time.Millisecond; c.Fast = true })
		e.p.peek = func() string {
			if ps, _ := coderuntime.ListProcs(e.state); len(ps) == 1 {
				pid1 = ps[0].Pid
			}
			return "x"
		}
		start := time.Now()
		res := e.run("go")
		took := time.Since(start)
		o := outs(res)
		if !strings.HasPrefix(o[1], "error: script timed out") || !strings.Contains(o[1], "session state was lost") || !res.ToolCalls[1].IsError {
			t.Errorf("sync loop: %q", o[1])
		}
		if took > 12*time.Second {
			t.Errorf("watchdog took %s", took)
		}
		if pid1 == 0 || !waitDead(pid1, 3*time.Second) {
			t.Errorf("the child running the infinite loop (pid %d) is still alive", pid1)
		}
		eq(t, "state is gone after a lost session (typeof of an undeclared name throws, a documented limit)", o[2], "error: ReferenceError: keep is not defined")
		eq(t, "the next call opens a fresh session", o[3], "2")
		if len(tagged(ourPrefix())) != 1 {
			t.Errorf("exactly one live child expected after recovery, got %v", tagged(ourPrefix()))
		}
	})
}

func TestE2E_CancellingTheRunStopsTheScriptButNotTheSession(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		ctx, cancel := context.WithCancel(context.Background())
		var phase atomic.Int32
		brain := func(r *wreq) wstep {
			if phase.Load() == 0 {
				switch r.turn() {
				case 0:
					return do(replC("c1", "const survivor = 7\nnull"))
				case 1:
					time.AfterFunc(300*time.Millisecond, cancel)
					return do(replC("c2", "try { await new Promise(r => setTimeout(r, 900)) } catch (e) { print('caught') }\nawait ops.acme_mark({n: 1})\n'after'"))
				}
				return say("fin")
			}
			if r.turn() == 0 {
				return do(replC("c3", "survivor"))
			}
			return say("fin")
		}
		e := newEnv(t, rt, brain, nil)
		start := time.Now()
		_, err := e.c.Run(ctx, "go", e.tk)
		if time.Since(start) > 5*time.Second {
			t.Errorf("cancel took %s to take effect", time.Since(start))
		}
		if err == nil {
			t.Log("run returned without error after cancel")
		}
		time.Sleep(1000 * time.Millisecond) // past the point where the script would have resumed
		if e.p.count("acme_mark") != 0 {
			t.Error("the cancelled script kept running: acme_mark was called after the cancel")
		}
		phase.Store(1)
		res := e.run("again")
		eq(t, "the session (and its variables) survives a cancelled run", res.ToolCalls[0].Output, "7")
	})
}

func TestE2E_CloseKillsChildRemovesLedgerAndIsIdempotent(t *testing.T) {
	needProc(t)
	eachEngine(t, func(t *testing.T, rt string) {
		e := newEnv(t, rt, script(replC("c1", "const x = 1\nawait ops.acme_peek({})"), replD("c2", "await new Promise(() => {})")), nil)
		var pid int
		e.p.peek = func() string {
			ps, _ := coderuntime.ListProcs(e.state)
			if len(ps) == 1 {
				pid = ps[0].Pid
			}
			return "peeked"
		}
		e.run("go")
		if n := len(ledgerFiles(t, e.state)); n != 1 {
			t.Fatalf("ledger entries while the session is open = %d, want 1", n)
		}
		if !procAlive(pid) {
			t.Fatalf("engine child %d should be alive before Close", pid)
		}
		if err := e.h.Close(); err != nil {
			t.Fatalf("Close: %v", err)
		}
		if err := e.h.Close(); err != nil {
			t.Fatalf("second Close must be a no-op, got %v", err)
		}
		if err := e.c.Close(); err != nil {
			t.Fatalf("client Close after harness Close: %v", err)
		}
		if !waitDead(pid, 3*time.Second) {
			t.Errorf("engine child %d outlived Close (a detached never-ending script was running)", pid)
		}
		if n := len(ledgerFiles(t, e.state)); n != 0 {
			t.Errorf("ledger entry must be removed on clean close, %d left", n)
		}
		// after Close the harness refuses work without spawning anything
		var repl tn.Tool
		for _, x := range e.h.Tools(e.tk).Tools() {
			if x.Name == "REPL" {
				repl = x
			}
		}
		r, err := repl.Execute(map[string]any{"code": "1"}, &tn.ToolContext{Ctx: context.Background(), CallID: "z"})
		if err != nil || !r.IsError || !strings.Contains(r.Output, "closed") {
			t.Errorf("REPL after Close = %+v, %v", r, err)
		}
		if len(tagged(ourPrefix())) != 0 {
			t.Errorf("children after Close: %v", tagged(ourPrefix()))
		}
	})
}

func TestE2E_CancelDuringSyncLoopThenCloseLeavesNoChild(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		ctx, cancel := context.WithCancel(context.Background())
		e := newEnv(t, rt, script(replC("c1", "while (true) {}")), func(c *envCfg) { c.Opts.ScriptTimeout = 30 * time.Second; c.Fast = true })
		time.AfterFunc(400*time.Millisecond, cancel)
		start := time.Now()
		_, _ = e.c.Run(ctx, "go", e.tk)
		if d := time.Since(start); d > 14*time.Second {
			t.Errorf("a cancelled run stuck in a sync loop took %s to return", d)
		}
		_ = e.c.Close()
		if !waitUntilNoKids(5 * time.Second) {
			t.Errorf("child survived Close after a sync-loop cancel: %v", tagged(ourPrefix()))
		}
	})
}

func waitUntilNoKids(d time.Duration) bool {
	for end := time.Now().Add(d); time.Now().Before(end); time.Sleep(25 * time.Millisecond) {
		if len(tagged(ourPrefix())) == 0 {
			return true
		}
	}
	return len(tagged(ourPrefix())) == 0
}

func fakeBin(t *testing.T, dir, name, versionOut string) string {
	t.Helper()
	p := filepath.Join(dir, name)
	body := "#!/bin/sh\necho " + versionOut + "\n"
	if err := os.WriteFile(p, []byte(body), 0o755); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestE2E_MissingOrOldRuntimeIsAConstructionError(t *testing.T) {
	dir := t.TempDir()
	state := t.TempDir()
	// unknown runtime name
	if _, err := codemode.New(codemode.Options{Runtime: "nope-binary", StateDir: state, AcknowledgeTrusted: true}); err == nil || !strings.Contains(err.Error(), "nope-binary") {
		t.Errorf("unknown runtime must fail naming it, got %v", err)
	}
	// a runtime that is not on PATH (empty PATH)
	t.Setenv("PATH", dir)
	for _, rt := range []string{"node", "bun", "auto", ""} {
		_, err := codemode.New(codemode.Options{Runtime: rt, StateDir: state, AcknowledgeTrusted: true})
		var ue *coderuntime.RuntimeUnavailableError
		if !errors.As(err, &ue) || ue.Reason != "missing" {
			t.Errorf("runtime %q with no engine on PATH: want *RuntimeUnavailableError{missing}, got %T %v", rt, err, err)
			continue
		}
		want := rt
		if rt == "" {
			want = "auto"
		}
		if ue.Runtime != want || !strings.Contains(err.Error(), want) {
			t.Errorf("error must name the runtime %q: %v", want, err)
		}
	}
	// too old / unusable (fake binaries on PATH)
	old := fakeBin(t, dir, "oldnode", "v10.2.0")
	_, err := codemode.New(codemode.Options{Runtime: "node", Node: old, StateDir: state, AcknowledgeTrusted: true})
	var ue *coderuntime.RuntimeUnavailableError
	if !errors.As(err, &ue) || ue.Reason != "too-old" || ue.Runtime != "node" || ue.Version != "10.2.0" || ue.Min != "18.0.0" {
		t.Errorf("too-old node: %T %+v", err, err)
	}
	oldBun := fakeBin(t, dir, "oldbun", "1.0.0")
	_, err = codemode.New(codemode.Options{Runtime: "bun", Node: oldBun, StateDir: state, AcknowledgeTrusted: true})
	if !errors.As(err, &ue) || ue.Reason != "too-old" || ue.Runtime != "bun" {
		t.Errorf("too-old bun: %T %v", err, err)
	}
	junk := fakeBin(t, dir, "junk", "not-a-version")
	if _, err = codemode.New(codemode.Options{Runtime: "node", Node: junk, StateDir: state, AcknowledgeTrusted: true}); !errors.As(err, &ue) || ue.Reason != "broken" {
		t.Errorf("unparsable version: %T %v", err, err)
	}
	// by name through the registry: fails at client creation, before any model call
	hits := int64(0)
	l := newLLM(t, func(*wreq) wstep { return say("fin") })
	_, err = tn.CreateClientE(tn.ClientOptions{BaseURL: l.srv.URL, Style: tn.StyleOpenAI, Model: "m", APIKey: "YOUR_KEY_HERE",
		HarnessName: "codemode", HarnessConfig: codemode.Options{Runtime: "node", StateDir: state, AcknowledgeTrusted: true}})
	if !errors.As(err, &ue) || l.hits.Load() != hits {
		t.Errorf("CreateClientE with a missing engine: err=%v hits=%d", err, l.hits.Load())
	}
	if len(ledgerFiles(t, state)) != 0 {
		t.Error("nothing should have been spawned or recorded")
	}
}

// ---------------------------------------------------------------------------
// 7. process ledger
// ---------------------------------------------------------------------------

func sha256hex(b []byte) string { h := sha256.Sum256(b); return hex.EncodeToString(h[:]) }

func TestE2E_LedgerEntryAndEmbeddedDriver(t *testing.T) {
	needProc(t)
	eachEngine(t, func(t *testing.T, rt string) {
		// no StateDir option: the default location must honour XDG_STATE_HOME
		xdg := t.TempDir()
		t.Setenv("XDG_STATE_HOME", xdg)
		t.Setenv("TOOLNEXUS_STATE_DIR", "")
		var snap string
		start := time.Now().UTC().Add(-2 * time.Second)
		e := newEnv(t, rt, script(replC("c1", "await ops.acme_peek({})\nawait ops.acme_peek({})"), replC("c2", "1")), func(c *envCfg) { c.Opts.StateDir = filepath.Join(xdg, "toolnexus") })
		procsDir := filepath.Join(xdg, "toolnexus", "procs")
		e.p.peek = func() string {
			// runs while the first script is executing: the entry must already exist
			fs, _ := filepath.Glob(filepath.Join(procsDir, "*.json"))
			if len(fs) == 1 {
				b, _ := os.ReadFile(fs[0])
				snap = string(b)
			}
			return "x"
		}
		e.run("go")
		if snap == "" {
			t.Fatalf("no ledger file under %s while a script was running", procsDir)
		}
		var ent map[string]any
		if err := json.Unmarshal([]byte(snap), &ent); err != nil {
			t.Fatalf("ledger file is not JSON: %v\n%s", err, snap)
		}
		for _, k := range []string{"pid", "startedAt", "procStart", "hostPid", "hostStartedAt", "runtime", "runtimeVersion", "sessionId", "lastSeenAt"} {
			if v, ok := ent[k]; !ok || v == "" || v == nil {
				t.Errorf("ledger entry misses %q: %s", k, snap)
			}
		}
		pid := int(num(ent["pid"]))
		if !procAlive(pid) || int(num(ent["hostPid"])) != os.Getpid() || ent["runtime"] != rt {
			t.Errorf("entry does not describe this host/child: %s", snap)
		}
		if got, want := fmt.Sprint(ent["procStart"]), psStart(t, pid); got != want {
			t.Errorf("procStart must be the child's OS start time (what ReapStale compares), got %q, ps says %q", got, want)
		}
		if got, want := fmt.Sprint(ent["hostStartedAt"]), psStart(t, os.Getpid()); got != want {
			t.Errorf("hostStartedAt must be this process's OS start time, got %q, ps says %q", got, want)
		}
		for _, k := range []string{"startedAt", "lastSeenAt"} {
			ts, err := time.Parse(time.RFC3339, fmt.Sprint(ent[k]))
			if err != nil || !strings.HasSuffix(fmt.Sprint(ent[k]), "Z") || ts.Before(start) {
				t.Errorf("%s must be a UTC RFC 3339 time, got %v (%v)", k, ent[k], err)
			}
		}
		if ent["runtimeVersion"] != e.h.Runtime().Version() {
			t.Errorf("runtimeVersion %v != resolved engine version %s", ent["runtimeVersion"], e.h.Runtime().Version())
		}
		sid := fmt.Sprint(ent["sessionId"])
		// identifiable: argv tag and TOOLNEXUS_PROC
		cl, _ := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
		if !strings.Contains(string(cl), "--toolnexus-proc="+sid) {
			t.Errorf("child argv lacks the tag for session %s: %q", sid, cl)
		}
		env, _ := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
		if !strings.Contains(string(env), "TOOLNEXUS_PROC="+sid+"\x00") {
			t.Errorf("child environment lacks TOOLNEXUS_PROC=%s", sid)
		}
		// the driver the engine really runs is byte-identical to the shared standard
		std, err := os.ReadFile("../../../conformance/code-runtime/driver.mjs")
		if err != nil {
			t.Fatalf("shared driver: %v", err)
		}
		if !strings.Contains(string(cl), "driver-"+sha256hex(std)+".mjs") {
			t.Errorf("engine runs a driver other than sha256(conformance/code-runtime/driver.mjs)=%s: %q", sha256hex(std), cl)
		}
		onDisk, err := os.ReadFile(filepath.Join(xdg, "toolnexus", "driver-"+sha256hex(std)+".mjs"))
		if err != nil || !bytes.Equal(onDisk, std) {
			t.Errorf("driver copy in the state dir differs from the standard (%v)", err)
		}
		if coderuntime.DriverSHA256() != sha256hex(std) || !bytes.Equal(coderuntime.DriverSource(), std) {
			t.Error("embedded driver is not byte-identical to conformance/code-runtime/driver.mjs")
		}
		_ = e.c.Close()
		if n := len(ledgerFiles(t, filepath.Join(xdg, "toolnexus"))); n != 0 {
			t.Errorf("ledger entry not removed on clean close (%d left)", n)
		}
		if !waitDead(pid, 3*time.Second) {
			t.Error("child alive after Close")
		}
	})
}

// psStart is the start time exactly as the ledger records it (ps lstart, UTC RFC 3339).
func psStart(t *testing.T, pid int) string {
	t.Helper()
	cmd := exec.Command("ps", "-o", "lstart=", "-p", strconv.Itoa(pid))
	cmd.Env = append(os.Environ(), "LC_ALL=C", "LANG=C")
	b, err := cmd.Output()
	if err != nil {
		t.Skipf("ps unavailable: %v", err)
	}
	ts, err := time.ParseInLocation("Mon Jan 2 15:04:05 2006", strings.Join(strings.Fields(string(b)), " "), time.Local)
	if err != nil {
		t.Skipf("ps output not parseable: %v", err)
	}
	return ts.UTC().Format(time.RFC3339)
}

// orphan starts a long sleep reparented to init (like a child whose host died).
func orphan(t *testing.T) int {
	t.Helper()
	out, err := exec.Command("sh", "-c", "sleep 600 >/dev/null 2>&1 & echo $!").Output()
	if err != nil {
		t.Skipf("no sh: %v", err)
	}
	pid, _ := strconv.Atoi(strings.TrimSpace(string(out)))
	t.Cleanup(func() { _ = syscall.Kill(pid, syscall.SIGKILL) })
	return pid
}

func deadPid(t *testing.T) int {
	t.Helper()
	c := exec.Command("true")
	if err := c.Run(); err != nil {
		t.Skip("no true")
	}
	return c.Process.Pid
}

func plant(t *testing.T, state, session string, e coderuntime.Entry) string {
	t.Helper()
	e.SessionID = session
	if e.StartedAt == "" {
		e.StartedAt = time.Now().UTC().Format(time.RFC3339)
	}
	if e.LastSeenAt == "" {
		e.LastSeenAt = e.StartedAt
	}
	if e.Runtime == "" {
		e.Runtime, e.RuntimeVersion = "node", "22.0.0"
	}
	if err := os.MkdirAll(filepath.Join(state, "procs"), 0o755); err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(e)
	p := filepath.Join(state, "procs", session+".json")
	if err := os.WriteFile(p, b, 0o644); err != nil {
		t.Fatal(err)
	}
	return p
}

func exists(p string) bool { _, err := os.Stat(p); return err == nil }

func TestE2E_ReapStaleOnlyKillsOnStartTimeMatch(t *testing.T) {
	needProc(t)
	state := t.TempDir()
	dead := deadPid(t)

	// 1. host dead, procStart matches: killed, entry removed
	victim := orphan(t)
	f1 := plant(t, state, "match", coderuntime.Entry{Pid: victim, ProcStart: psStart(t, victim), HostPid: dead})
	// 2. host dead, pid now belongs to someone else (procStart differs): nothing killed, entry removed
	bystander := orphan(t)
	f2 := plant(t, state, "reused", coderuntime.Entry{Pid: bystander, ProcStart: "2001-02-03T04:05:06Z", HostPid: dead})
	// 3. host dead, unverifiable (no procStart): never killed
	unknown := orphan(t)
	f3 := plant(t, state, "unverifiable", coderuntime.Entry{Pid: unknown, ProcStart: "", HostPid: dead})

	// dry run lists, kills nothing, removes nothing
	dry, err := coderuntime.ReapStale(state, 0, true)
	if err != nil {
		t.Fatal(err)
	}
	act := map[string]string{}
	for _, r := range dry {
		act[r.SessionID] = r.Action
	}
	if act["match"] != "would-kill" || act["reused"] != "would-remove" || act["unverifiable"] != "would-remove" {
		t.Errorf("dry-run actions = %v", act)
	}
	if !procAlive(victim) || !procAlive(bystander) || !procAlive(unknown) || !exists(f1) || !exists(f2) || !exists(f3) {
		t.Fatal("a dry run must neither kill nor delete")
	}
	if l, _ := coderuntime.ListProcs(state); len(l) != 3 {
		t.Errorf("ListProcs sees %d entries, want 3", len(l))
	}

	res, err := coderuntime.ReapStale(state, 0, false)
	if err != nil {
		t.Fatal(err)
	}
	act = map[string]string{}
	for _, r := range res {
		act[r.SessionID] = r.Action
	}
	if act["match"] != "killed" || act["reused"] != "removed" || act["unverifiable"] != "removed" {
		t.Errorf("reap actions = %v", act)
	}
	if !waitDead(victim, 5*time.Second) {
		t.Error("the orphan whose start time matched was not killed")
	}
	if !procAlive(bystander) || !procAlive(unknown) {
		t.Error("a process whose pid was reused (or could not be verified) was killed")
	}
	if exists(f1) || exists(f2) || exists(f3) {
		t.Error("every handled entry must be removed")
	}
}

func TestE2E_ReapStaleHostRules(t *testing.T) {
	needProc(t)
	state := t.TempDir()
	// a live host that is not us: a sleeping process with a recorded start time
	hostProc := exec.Command("sleep", "600")
	if err := hostProc.Start(); err != nil {
		t.Skip(err)
	}
	t.Cleanup(func() { _ = hostProc.Process.Kill(); _, _ = hostProc.Process.Wait() })
	hostStart := psStart(t, hostProc.Process.Pid)
	old := time.Now().Add(-2 * time.Hour).UTC().Format(time.RFC3339)
	fresh := time.Now().UTC().Format(time.RFC3339)

	c1, c2, c3 := orphan(t), orphan(t), orphan(t)
	plant(t, state, "stale-live-host", coderuntime.Entry{Pid: c1, ProcStart: psStart(t, c1), HostPid: hostProc.Process.Pid, HostStartedAt: hostStart, LastSeenAt: old})
	plant(t, state, "fresh-live-host", coderuntime.Entry{Pid: c2, ProcStart: psStart(t, c2), HostPid: hostProc.Process.Pid, HostStartedAt: hostStart, LastSeenAt: fresh})
	// this very host, ancient lastSeenAt: still never reaped
	plant(t, state, "current-host", coderuntime.Entry{Pid: c3, ProcStart: psStart(t, c3), HostPid: os.Getpid(), HostStartedAt: psStart(t, os.Getpid()), LastSeenAt: old})

	// a live host is left alone by the default (dead hosts only) sweep
	if res, _ := coderuntime.ReapStale(state, 0, false); len(res) != 0 {
		t.Fatalf("dead-hosts-only sweep touched live hosts: %+v", res)
	}
	res, _ := coderuntime.ReapStale(state, time.Hour, false)
	act := map[string]string{}
	for _, r := range res {
		act[r.SessionID] = r.Action
	}
	if act["stale-live-host"] != "killed" || len(act) != 1 {
		t.Errorf("olderThan sweep = %v, want only stale-live-host killed", act)
	}
	if !waitDead(c1, 5*time.Second) {
		t.Error("child of a host that has not been seen for over the bound survived")
	}
	if !procAlive(c2) || !procAlive(c3) {
		t.Error("a fresh live host's child, or the current host's child, was killed")
	}
	if res, _ := coderuntime.ReapStale(state, time.Nanosecond, false); len(res) != 1 || res[0].SessionID != "fresh-live-host" {
		t.Errorf("even with a tiny bound the current host must be skipped: %+v", res)
	}
	if !procAlive(c3) || !exists(filepath.Join(state, "procs", "current-host.json")) {
		t.Error("the current host's entry or child was touched")
	}
}

func TestE2E_QuietSweepAtCreation(t *testing.T) {
	needNodeBin(t)
	state := t.TempDir()
	victim := orphan(t)
	f := plant(t, state, "left-by-dead-host", coderuntime.Entry{Pid: victim, ProcStart: psStart(t, victim), HostPid: deadPid(t)})
	a, err := codemode.New(codemode.Options{Runtime: "node", StateDir: state, AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	if !waitDead(victim, 5*time.Second) || exists(f) {
		t.Error("codemode.New must sweep children of dead hosts at creation")
	}
}

// The host is SIGKILLed (no cleanup runs): the engine must exit on its own because
// its stdin closes, and the stale ledger entry must then be collectable.
func TestE2E_KilledHostLeavesNoOrphan(t *testing.T) {
	needProc(t)
	eachEngine(t, func(t *testing.T, rt string) {
		state := t.TempDir()
		cmd := exec.Command(os.Args[0], "-test.run=^$")
		cmd.Env = append(os.Environ(), "CMDE2E_MODE=host", "CMDE2E_RT="+rt, "CMDE2E_STATE="+state)
		out, _ := cmd.StdoutPipe()
		var errb bytes.Buffer
		cmd.Stderr = &errb
		if err := cmd.Start(); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = cmd.Process.Kill(); _ = cmd.Wait() })
		line, _ := bufio.NewReader(out).ReadString('\n')
		f := strings.Fields(line)
		if len(f) != 3 || f[0] != "READY" {
			t.Fatalf("host did not come up: %q stderr=%s", line, errb.String())
		}
		child, _ := strconv.Atoi(f[2])
		if !procAlive(child) || len(ledgerFiles(t, state)) != 1 {
			t.Fatalf("setup: child alive=%v ledger=%d", procAlive(child), len(ledgerFiles(t, state)))
		}
		_ = cmd.Process.Signal(syscall.SIGKILL)
		_ = cmd.Wait()
		if !waitDead(child, 6*time.Second) {
			_ = syscall.Kill(child, syscall.SIGKILL)
			t.Fatalf("engine child %d survived its host being SIGKILLed (it must exit when stdin closes)", child)
		}
		if n := len(ledgerFiles(t, state)); n != 1 {
			t.Errorf("a killed host cannot clean up: expected its stale entry to remain, ledger=%d", n)
		}
		res, err := coderuntime.ReapStale(state, 0, false)
		// "removed" normally; "killed" when init has not yet reaped the exited child (a zombie still
		// answers kill -0) which is harmless and common in containers
		if err != nil || len(res) != 1 || (res[0].Action != "removed" && res[0].Action != "killed") {
			t.Errorf("stale entry of a dead host whose child already exited: want removed (or killed on an unreaped zombie), got %+v %v", res, err)
		}
		if n := len(ledgerFiles(t, state)); n != 0 {
			t.Errorf("ledger not empty after reaping: %d", n)
		}
	})
}

// ---------------------------------------------------------------------------
// 8. concurrency and isolation
// ---------------------------------------------------------------------------

func TestE2E_TwoHostsDoNotShareVariables(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		var wg sync.WaitGroup
		results := make([][]string, 2)
		barrier := make(chan struct{})
		var arrived atomic.Int32
		for i, who := range []string{"A", "B"} {
			i, who := i, who
			wg.Add(1)
			go func() {
				defer wg.Done()
				brain := func(r *wreq) wstep {
					switch r.turn() {
					case 0:
						return do(replC("c1", fmt.Sprintf("const who = %q\nconst only%s = 'yes'\nfunction me() { return who }\nawait ops.acme_sleep({ms: 100, tag: who})", who, who)))
					case 1:
						if arrived.Add(1) == 2 {
							close(barrier)
						}
						<-barrier // both have declared before either reads
						return do(replC("c2", "const seen = k => { try { return eval(k) } catch (e) { return 'none' } }\nme() + '/' + seen('onlyA') + '/' + seen('onlyB')"))
					}
					return say("fin")
				}
				e := newEnv(t, rt, brain, nil)
				results[i] = outs(e.run("go"))
			}()
		}
		wg.Wait()
		want := map[string]string{"A": "A/yes/none", "B": "B/none/yes"}
		for i, who := range []string{"A", "B"} {
			if len(results[i]) < 2 || results[i][1] != want[who] {
				t.Errorf("host %s saw %v, want %q: variables leaked between sessions", who, results[i], want[who])
			}
		}
	})
}

// Parallel tool calls in one model message: REPL is not concurrency-safe, so they run
// one after another in order and share the session.
func TestE2E_ParallelREPLCallsInOneMessageAreSerialised(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		brain := func(r *wreq) wstep {
			if r.turn() == 0 {
				return do(replC("c1", "const z = 5\nnull"), replC("c2", "z + 1"), replC("c3", "z = z * 10\nz"))
			}
			return say("fin")
		}
		e := newEnv(t, rt, brain, nil)
		o := outs(e.run("go"))
		eq(t, "c1", o[0], "(no output)")
		eq(t, "c2 sees c1's declaration", o[1], "6")
		eq(t, "c3 sees c1 and mutates", o[2], "50")
	})
}

// Many goroutines call one adapter's REPL tool at once (public Tool.Execute): each gets
// its own correct answer, nothing panics or deadlocks (run under -race).
func TestE2E_ConcurrentREPLCallsOnOneAdapter(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		p := &probe{}
		tk := buildKit(t, p)
		h := &hrec{}
		a, err := codemode.New(codemode.Options{Runtime: rt, StateDir: t.TempDir(), AcknowledgeTrusted: true, InnerHooks: true, Hooks: h.hooks("")})
		if err != nil {
			t.Fatal(err)
		}
		defer a.Close()
		var repl tn.Tool
		for _, x := range a.Tools(tk).Tools() {
			if x.Name == "REPL" {
				repl = x
			}
		}
		const n = 8
		got := make([]string, n)
		var wg sync.WaitGroup
		for i := 0; i < n; i++ {
			i := i
			wg.Add(1)
			go func() {
				defer wg.Done()
				r, err := repl.Execute(map[string]any{"code": fmt.Sprintf("String(await ops.acme_add({a: %d, b: 1000}))", i)}, &tn.ToolContext{Ctx: context.Background(), CallID: fmt.Sprintf("k%d", i)})
				if err != nil {
					got[i] = "ERR " + err.Error()
					return
				}
				got[i] = r.Output
			}()
		}
		wg.Wait()
		for i := 0; i < n; i++ {
			if got[i] != strconv.Itoa(1000+i) {
				t.Errorf("call %d got %q, want %d", i, got[i], 1000+i)
			}
		}
		// every inner call is attributed to the REPL call that made it
		seen := map[string]bool{}
		for _, ev := range h.of("before") {
			var i int
			if _, err := fmt.Sscanf(ev.Parent, "k%d", &i); err != nil || num(ev.Args["a"]) != float64(i) {
				t.Errorf("inner call %+v attributed to the wrong REPL call", ev)
			}
			seen[ev.ID] = true
		}
		if len(seen) != n {
			t.Errorf("want %d distinct inner ids, got %d", n, len(seen))
		}
	})
}

// ---------------------------------------------------------------------------
// 9. trusted mode warning (one-time, process-wide: observed in a child process)
// ---------------------------------------------------------------------------

func warnRun(t *testing.T, mode string) string {
	t.Helper()
	cmd := exec.Command(os.Args[0], "-test.run=^$")
	cmd.Env = append(os.Environ(), "CMDE2E_MODE=warn", "CMDE2E_WARN="+mode)
	var eb bytes.Buffer
	cmd.Stderr = &eb
	if err := cmd.Run(); err != nil {
		t.Fatalf("warn process: %v %s", err, eb.String())
	}
	return eb.String()
}

func TestE2E_TrustedModeWarning(t *testing.T) {
	off := warnRun(t, "twice")
	if strings.Count(off, "trusted mode") != 1 {
		t.Fatalf("the warning must print exactly once per process, got:\n%s", off)
	}
	for _, s := range []string{"codemode", "node/bun", "full authority", "do not pass BeforeTool/AfterTool", "InnerHooks", "AcknowledgeTrusted"} {
		if !strings.Contains(off, s) {
			t.Errorf("warning (InnerHooks off) must say %q:\n%s", s, off)
		}
	}
	on := warnRun(t, "hooks")
	if strings.Count(on, "trusted mode") != 1 || !strings.Contains(on, "pass BeforeTool/AfterTool (InnerHooks)") || strings.Contains(on, "do not pass") {
		t.Errorf("warning with InnerHooks on must say the inner calls DO pass the hooks:\n%s", on)
	}
	if ack := warnRun(t, "ack"); strings.TrimSpace(ack) != "" {
		t.Errorf("AcknowledgeTrusted must silence the warning, got:\n%s", ack)
	}
}

// ---------------------------------------------------------------------------
// 10. streaming
// ---------------------------------------------------------------------------

func TestE2E_StreamingEmitsTextAndToolEvents(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		brain := script(replC("c1", "print('streamed'); await ops.acme_add({a: 20, b: 22})"))
		e := newEnv(t, rt, func(r *wreq) wstep {
			if !r.Strm {
				t.Errorf("Stream must request an SSE response")
			}
			if r.turn() == 1 {
				return say("the answer is 42")
			}
			return brain(r)
		}, nil)
		ch, err := e.c.Stream(context.Background(), "go", e.tk)
		if err != nil {
			t.Fatal(err)
		}
		var text strings.Builder
		var types []string
		var callName, result string
		for ev := range ch {
			types = append(types, ev.Type)
			switch ev.Type {
			case "text":
				text.WriteString(ev.Delta)
			case "tool_call":
				callName = ev.Name
			case "tool_result":
				result = ev.Output
			case "error":
				t.Fatalf("stream error event: %v", ev)
			}
		}
		eq(t, "streamed text", text.String(), "the answer is 42")
		eq(t, "tool_call event names the REPL", callName, "REPL")
		eq(t, "tool_result event carries the script output", result, "streamed\n42")
		if types[len(types)-1] != "done" {
			t.Errorf("stream must end with done: %v", types)
		}
		for _, r := range e.l.reqs {
			if got := strings.Join(r.toolNames(), ","); got != "REPL,Poll" {
				t.Errorf("streamed request tools = %s", got)
			}
		}
	})
}

// ---------------------------------------------------------------------------
// 11. host adoption
// ---------------------------------------------------------------------------

func TestE2E_HostBudgetsAndHooksSurvive(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		endless := func(r *wreq) wstep { return do(replC(fmt.Sprintf("c%d", r.turn()), "1")) }
		var llmCalls atomic.Int32
		host := &tn.Hooks{BeforeLLM: func(context.Context, tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
			llmCalls.Add(1)
			return nil, nil
		}}
		// the host's MaxTurns wins over the harness suggestion
		e := newEnv(t, rt, endless, func(c *envCfg) { c.CO.MaxTurns = 2; c.HostTurns = true; c.Opts.MaxTurns = 9; c.CO.Hooks = host })
		res, err := e.c.Run(context.Background(), "go", e.tk)
		if err != nil {
			t.Fatal(err)
		}
		if res.Status != "incomplete" || res.Limit != "maxTurns" || res.Turns != 2 || llmCalls.Load() != 2 {
			t.Errorf("host MaxTurns 2 must win over Options.MaxTurns 9: status=%q limit=%q turns=%d beforeLLM=%d", res.Status, res.Limit, res.Turns, llmCalls.Load())
		}
		// the harness's MaxTurns applies only when the host left it at 0
		e2 := newEnv(t, rt, endless, func(c *envCfg) { c.Opts.MaxTurns = 3; c.HostTurns = true })
		res, err = e2.c.Run(context.Background(), "go", e2.tk)
		if err != nil || res.Turns != 3 || res.Status != "incomplete" {
			t.Errorf("Options.MaxTurns 3 as default: %+v %v", res, err)
		}
	})
}

func TestE2E_InProcessClient(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		p := &probe{}
		tk := buildKit(t, p)
		h, err := codemode.New(codemode.Options{Runtime: rt, StateDir: t.TempDir(), AcknowledgeTrusted: true})
		if err != nil {
			t.Fatal(err)
		}
		var sys string
		var names []string
		gen := func(req tn.InProcessRequest) (tn.InProcessResponse, error) {
			b, _ := json.Marshal(map[string]any{"messages": req.Messages, "tools": req.Tools})
			r := parseReq(b)
			sys, names = r.system(), r.toolNames()
			if r.turn() == 0 {
				return tn.InProcessResponse{ToolCalls: []tn.InProcessToolCall{{ID: "ip1", Name: "REPL", Arguments: map[string]any{"code": "await ops.acme_add({a: 3, b: 4})"}}}}, nil
			}
			return tn.InProcessResponse{Content: "got " + r.out("ip1")}, nil
		}
		c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "inproc", Generate: gen, SystemPrompt: hostPrompt}).WithHarness(h)
		defer c.Close()
		res, err := c.Run(context.Background(), "go", tk)
		if err != nil || res.Text != "got 7" || res.Status != "done" {
			t.Fatalf("in-process: %+v %v", res, err)
		}
		if strings.Join(names, ",") != "REPL,Poll" || !strings.HasPrefix(sys, hostPrompt) || !strings.Contains(sys, "ops.") {
			t.Errorf("in-process request: tools=%v system=%q", names, sys)
		}
	})
}

func TestE2E_RegistryAndNamedHarness(t *testing.T) {
	found := false
	for _, hi := range tn.Harnesses() {
		if hi.Name == "codemode" {
			found = hi.API == 1 && tn.HarnessAPI == 1
		}
	}
	if !found {
		t.Errorf("tn.Harnesses() must list codemode with harnessApi 1: %+v", tn.Harnesses())
	}
	_, err := tn.CreateClientE(tn.ClientOptions{BaseURL: "http://x.invalid", APIKey: "YOUR_KEY_HERE", HarnessName: "nope-harness"})
	var ue *tn.UnknownHarnessError
	if !errors.As(err, &ue) || !strings.Contains(err.Error(), "nope-harness") || !strings.Contains(err.Error(), "codemode") {
		t.Errorf("unknown harness must fail naming it (and what is registered): %v", err)
	}
	if err := tn.RegisterHarness("future-style", 2, func(any) (tn.Harness, error) { return nil, nil }); err == nil {
		t.Error("a harness built for another harnessApi must be refused")
	} else {
		var ae *tn.HarnessAPIError
		if !errors.As(err, &ae) {
			t.Errorf("want *HarnessAPIError, got %T", err)
		}
	}
	if _, err := tn.CreateClientE(tn.ClientOptions{BaseURL: "http://x.invalid", APIKey: "YOUR_KEY_HERE", HarnessName: "codemode", HarnessConfig: 42}); err == nil || !strings.Contains(err.Error(), "codemode.Options") {
		t.Errorf("a config of the wrong type must be refused: %v", err)
	}
	eachEngine(t, func(t *testing.T, rt string) {
		var sys string
		var names []string
		l := newLLM(t, func(r *wreq) wstep {
			sys, names = r.system(), r.toolNames()
			if r.turn() == 0 {
				return do(replC("n1", "2 * 21"))
			}
			return say("fin")
		})
		c, err := tn.CreateClientE(tn.ClientOptions{BaseURL: l.srv.URL, Style: tn.StyleOpenAI, Model: "m", APIKey: "YOUR_KEY_HERE", SystemPrompt: hostPrompt,
			HarnessName: "codemode", HarnessConfig: &codemode.Options{Runtime: rt, StateDir: t.TempDir(), AcknowledgeTrusted: true}})
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		tk := buildKit(t, &probe{})
		res, err := c.Run(context.Background(), "go", tk)
		if err != nil || res.Text != "fin" || res.ToolCalls[0].Output != "42" {
			t.Fatalf("named harness run: %+v %v", res, err)
		}
		if strings.Join(names, ",") != "REPL,Poll" || !strings.HasPrefix(sys, hostPrompt) {
			t.Errorf("named harness: tools=%v sys=%q", names, sys)
		}
	})
}

// ---------------------------------------------------------------------------
// 12. protocol v1 through the public runtime: the shared conformance cases
// ---------------------------------------------------------------------------

func jsonEq(a, b any) bool {
	ab, _ := json.Marshal(a)
	bb, _ := json.Marshal(b)
	var x, y any
	_ = json.Unmarshal(ab, &x)
	_ = json.Unmarshal(bb, &y)
	return reflect.DeepEqual(x, y)
}

// match is the runner's subset matcher: objects by key, arrays element-wise with equal
// length, and the operators $any, $absent, $re and $type.
func match(exp, act any, path string) string {
	switch e := exp.(type) {
	case map[string]any:
		if _, ok := e["$any"]; ok {
			if act == nil {
				return path + ": expected a value"
			}
			return ""
		}
		if _, ok := e["$absent"]; ok {
			if act != nil {
				return path + ": expected absent"
			}
			return ""
		}
		if re, ok := e["$re"].(string); ok {
			s, _ := act.(string)
			if !regexp.MustCompile(re).MatchString(s) {
				return fmt.Sprintf("%s: %q !~ /%s/", path, s, re)
			}
			return ""
		}
		if ty, ok := e["$type"].(string); ok {
			if ty == "string" {
				if _, ok := act.(string); !ok {
					return path + ": not a string"
				}
			}
			return ""
		}
		am, ok := act.(map[string]any)
		if !ok {
			return path + ": expected object"
		}
		for k, v := range e {
			if m := match(v, am[k], path+"."+k); m != "" {
				return m
			}
		}
		return ""
	case []any:
		aa, ok := act.([]any)
		if !ok || len(aa) != len(e) {
			return fmt.Sprintf("%s: expected array of %d, got %v", path, len(e), act)
		}
		for i := range e {
			if m := match(e[i], aa[i], fmt.Sprintf("%s[%d]", path, i)); m != "" {
				return m
			}
		}
		return ""
	}
	if !jsonEq(exp, act) {
		return fmt.Sprintf("%s: expected %v, got %v", path, exp, act)
	}
	return ""
}

func TestE2E_SharedConformanceCasesThroughPublicRuntime(t *testing.T) {
	files, _ := filepath.Glob("../../../conformance/code-runtime/cases/*.json")
	if len(files) < 40 {
		t.Fatalf("expected the 42 shared cases, found %d", len(files))
	}
	eachEngine(t, func(t *testing.T, rt string) {
		replayed, skipped := 0, 0
		for _, f := range files {
			raw, _ := os.ReadFile(f)
			var kc struct {
				Name  string                    `json:"name"`
				Kind  string                    `json:"kind"`
				Ops   []map[string]any          `json:"ops"`
				Stubs map[string]map[string]any `json:"stubs"`
				Steps []map[string]any          `json:"steps"`
				Lim   any                       `json:"limits"`
			}
			if err := json.Unmarshal(raw, &kc); err != nil {
				t.Fatal(err)
			}
			if !replayable(kc.Steps) || kc.Kind != "" || kc.Lim != nil {
				skipped++
				continue
			}
			replayed++
			name := strings.TrimSuffix(filepath.Base(f), ".json")
			t.Run(name, func(t *testing.T) { replayCase(t, rt, kc.Ops, kc.Stubs, kc.Steps) })
		}
		t.Logf("%s: replayed %d shared cases through coderuntime.Session.Run, %d need protocol-level access (detach_ms, timeouts, cancel, stdin) and are covered by TestSharedConformance + the tests in this file", rt, replayed, skipped)
		if replayed < 15 {
			t.Errorf("only %d cases were replayable", replayed)
		}
	})
}

func replayable(steps []map[string]any) bool {
	for _, s := range steps {
		if req, ok := s["req"].(map[string]any); ok {
			p, _ := req["params"].(map[string]any)
			if req["method"] != "run" || s["async"] != nil || s["timeout_ms"] != nil {
				return false
			}
			for _, k := range []string{"detach_ms", "timeout_ms", "limits"} {
				if _, ok := p[k]; ok {
					return false
				}
			}
			continue
		}
		for k := range s {
			if k != "expect_calls_include" && k != "expect_calls" && k != "expect_logs" && k != "expect_logs_include" {
				return false
			}
		}
	}
	return true
}

func replayCase(t *testing.T, rt string, opsDef []map[string]any, stubs map[string]map[string]any, steps []map[string]any) {
	r, err := coderuntime.New(rt, coderuntime.Config{StateDir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	var mu sync.Mutex
	var calls []any
	var logs []any
	var sid string
	var ops []coderuntime.Operation
	for _, od := range opsDef {
		name, _ := od["name"].(string)
		st := stubs[name]
		wait, _ := od["waiting"].(bool)
		ops = append(ops, coderuntime.Operation{Name: name, Waiting: wait, Handler: func(_ context.Context, ci coderuntime.CallInfo, args map[string]any) (any, error) {
			mu.Lock()
			calls = append(calls, map[string]any{"name": ci.Name, "session": "s1", "args": args})
			mu.Unlock()
			if d, ok := st["delay_ms"].(float64); ok {
				time.Sleep(time.Duration(d) * time.Millisecond)
			}
			if e, ok := st["error"].(string); ok {
				return nil, errors.New(e)
			}
			if echo, _ := st["echo"].(bool); echo {
				return args, nil
			}
			if f, ok := st["format"].(string); ok {
				for k, v := range args {
					f = strings.ReplaceAll(f, "{"+k+"}", fmt.Sprint(v))
				}
				return f, nil
			}
			return st["result"], nil
		}})
	}
	s, err := r.Open(context.Background(), ops, coderuntime.SessionOptions{ID: "s-" + strconv.Itoa(os.Getpid()) + "-" + strings.ReplaceAll(t.Name(), "/", "_"), OnLog: func(_, text string) {
		mu.Lock()
		logs = append(logs, text)
		mu.Unlock()
	}})
	if err != nil {
		t.Fatal(err)
	}
	sid = s.ID()
	_ = sid
	for n, st := range steps {
		at := fmt.Sprintf("step %d", n+1)
		if req, ok := st["req"].(map[string]any); ok {
			p := req["params"].(map[string]any)
			res, err := s.Run(context.Background(), p["src"].(string), coderuntime.RunOptions{Input: p["input"], Timeout: 10 * time.Second})
			if err != nil {
				t.Fatalf("%s: %v", at, err)
			}
			exp, _ := st["expect"].(map[string]any)
			act := map[string]any{"ok": res.Status == "done", "events": toAny(res.Events)}
			if res.Status == "done" {
				act["result"] = res.Value
			} else if res.Status == "check" {
				act["error"] = "check failed"
				var d []any
				for _, x := range res.Diagnostics {
					d = append(d, map[string]any{"line": float64(x.Line), "kind": kindOf(x.Message)})
				}
				act["diagnostics"] = d
			} else {
				act["error"] = res.Error
			}
			// a missing "result" in the actual is JSON null
			if _, ok := act["result"]; !ok {
				act["result"] = nil
			}
			norm := map[string]any{}
			for k, v := range exp {
				switch k {
				case "status", "detached", "handle":
					continue
				}
				norm[k] = v
			}
			if k, ok := norm["diagnostics"].([]any); ok { // Diagnostic has no Kind; compare line only
				var ks []any
				for _, d := range k {
					dm := d.(map[string]any)
					ks = append(ks, map[string]any{"line": dm["line"]})
				}
				norm["diagnostics"] = ks
				var as []any
				for _, d := range act["diagnostics"].([]any) {
					as = append(as, map[string]any{"line": d.(map[string]any)["line"]})
				}
				act["diagnostics"] = as
			}
			if m := match(norm, act, "$"); m != "" {
				t.Fatalf("%s (%q): %s\n  got %+v", at, p["src"], m, res)
			}
			continue
		}
		mu.Lock()
		if want, ok := st["expect_calls_include"].([]any); ok {
			for _, c := range want {
				cm := c.(map[string]any)
				delete(cm, "run")
				cm["session"] = "s1"
				found := false
				for _, a := range calls {
					if match(cm, a, "$") == "" {
						found = true
					}
				}
				if !found {
					t.Errorf("%s: no call matches %v; calls=%v", at, c, calls)
				}
			}
		}
		if want, ok := st["expect_calls"].([]any); ok && len(want) == 0 && len(calls) != 0 {
			t.Errorf("%s: expected no host calls, got %v", at, calls)
		}
		if want, ok := st["expect_logs_include"].([]any); ok {
			for _, w := range want {
				hit := false
				for _, l := range logs {
					hit = hit || l == w
				}
				if !hit {
					t.Errorf("%s: log %v missing in %v", at, w, logs)
				}
			}
		}
		mu.Unlock()
	}
}

func toAny(s []string) []any {
	o := []any{}
	for _, x := range s {
		o = append(o, x)
	}
	return o
}

func kindOf(msg string) string {
	if strings.HasPrefix(msg, "unknown operation") {
		return "unknown-op"
	}
	return "syntax"
}

// Direct protocol features that the harness does not expose but the runtime must keep:
// vars, reset, per-call waiting (pause clock), limits, the engine version.
func TestE2E_RuntimeProtocolFeatures(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		r, err := coderuntime.New(rt, coderuntime.Config{StateDir: t.TempDir()})
		if err != nil {
			t.Fatal(err)
		}
		defer r.Close()
		if r.Name() != rt || coderuntime.ProtocolVersion != 1 || !regexp.MustCompile(`^\d+\.\d+\.\d+$`).MatchString(r.Version()) {
			t.Errorf("version/capabilities: %s %s protocol %d", r.Name(), r.Version(), coderuntime.ProtocolVersion)
		}
		ops := []coderuntime.Operation{
			{Name: "ping", Handler: func(context.Context, coderuntime.CallInfo, map[string]any) (any, error) { return "pong", nil }},
			{Name: "ask", Waiting: true, Handler: func(context.Context, coderuntime.CallInfo, map[string]any) (any, error) {
				time.Sleep(900 * time.Millisecond)
				return "answer", nil
			}},
		}
		s, err := r.Open(context.Background(), ops, coderuntime.SessionOptions{})
		if err != nil {
			t.Fatal(err)
		}
		ctx := context.Background()
		if _, err := s.Run(ctx, "const n = 42\nconst o = {a: [1, 2]}\nfunction f() {}\nclass K {}\nnull", coderuntime.RunOptions{}); err != nil {
			t.Fatal(err)
		}
		vars, err := s.Vars(ctx)
		if err != nil {
			t.Fatal(err)
		}
		var names []string
		for _, v := range vars {
			names = append(names, v.Name+":"+fmt.Sprint(v.Info["type"]))
		}
		eq(t, "session.vars (sorted, typed)", strings.Join(names, ","), "K:class,f:function,n:number,o:object")
		// the clock pauses during a waiting call: 400ms budget, 900ms waiting call
		res, err := s.Run(ctx, "await ops.ask({})", coderuntime.RunOptions{Timeout: 400 * time.Millisecond})
		if err != nil || res.Status != "done" || res.Value != "answer" {
			t.Errorf("pause clock: %+v %v", res, err)
		}
		res, _ = s.Run(ctx, "await ops.ping({})\nawait ops.ping({})\nawait ops.ping({})", coderuntime.RunOptions{Limits: map[string]int{"max_calls": 2}})
		if res.Status != "limit" {
			t.Errorf("max_calls=2 with three calls: %+v", res)
		}
		if err := s.Reset(ctx); err != nil {
			t.Fatal(err)
		}
		if res, _ = s.Run(ctx, "(() => { try { n; return 'present' } catch (e) { return 'gone' } })()", coderuntime.RunOptions{}); res.Value != "gone" {
			t.Errorf("reset must empty the scope: %+v", res)
		}
		// check runs nothing, hints at the nearest op
		ds, err := s.Check(ctx, "await ops.pong({})")
		if err != nil || len(ds) != 1 || ds[0].Hint != "ping" || ds[0].Line != 1 {
			t.Errorf("check: %+v %v", ds, err)
		}
	})
}

// ---------------------------------------------------------------------------
// 13. claims made by the docs pages (codemode.mdx, migrate-codemode.mdx)
// ---------------------------------------------------------------------------

// The pause clock (SPEC protocol v1 "Calls"): a call flagged waiting pauses the run's
// timeout. The harness never flags an op by itself, so a script opts in per call.
func TestE2E_PauseClockIsPerCallOptIn(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		e := newEnv(t, rt, script(
			replC("c1", "await ops.acme_sleep({ms: 1000, tag: 'slow'})\n'unpaused finished'"),
			replC("c2", "await ops.acme_sleep({ms: 1000, tag: 'paused'}, {waiting: true})\n'paused finished'"),
		), func(c *envCfg) { c.Opts.ScriptTimeout = 400 * time.Millisecond; c.Fast = true })
		o := outs(e.run("go"))
		if !strings.HasPrefix(o[0], "error: script timed out") {
			t.Errorf("a 1s call under a 400ms limit must time out: %q", o[0])
		}
		eq(t, "the same call flagged {waiting:true} does not burn the budget", o[1], "paused finished")
	})
}

func TestE2E_MigrationPageClaims(t *testing.T) {
	eachEngine(t, func(t *testing.T, rt string) {
		var metrics []tn.MetricEvent
		var mu sync.Mutex
		codes := []wcall{
			replC("c1", "await tools.acme_add({a: 1, b: 2})"),
			replC("c2", "log('x')"),
			replC("c3", "console.log('via console')\nprint('via print')\n'last-expr'"),
			replC("c4", "(await ops.acme_add({a: 1, b: 2})) + '|' + (await ops['acme_add']({a: 2, b: 2})) + '|' + (await call('acme_add', {a: 3, b: 3})) + '|' + (await ops.acme.dot({}))"),
			replC("c5", "await ops.acme_add({a: 5, b: 5})"),
		}
		e := newEnv(t, rt, script(codes...), func(c *envCfg) {
			c.CO.OnMetric = func(ev tn.MetricEvent) { mu.Lock(); metrics = append(metrics, ev); mu.Unlock() }
		})
		e.tk.Register(tn.Tool{Name: "acme.dot", Source: tn.SourceCustom, Description: "dotted name", InputSchema: schema(nil, map[string]any{}),
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "dotted"}, nil
			}})
		o := outs(e.run("go"))
		eq(t, "legacy tools.x", o[0], "error: ReferenceError: tools is not defined")
		eq(t, "legacy log()", o[1], "error: ReferenceError: log is not defined")
		eq(t, "console.log is not what the model reads back", o[2], "via print\nlast-expr")
		eq(t, "ops.name, ops[\"name\"], call(name), ops.a.b", o[3], "3|4|6|dotted")
		mu.Lock()
		defer mu.Unlock()
		for _, m := range metrics {
			if m.Event == "tool" && m.Tool != "REPL" && m.Tool != "Poll" {
				t.Errorf("inner ops calls are documented as emitting no tool metric, saw %+v", m)
			}
		}
	})
}

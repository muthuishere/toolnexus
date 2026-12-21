//go:build !windows

// End-to-end, black-box tests for the freehand harness, written from the spec
// (openspec/changes/archive/2026-12-21-freehand-minimal-default, SPEC.md "### freehand") and from how
// Microsoft's FreeHand works: one shell tool, MCP and skills reached THROUGH the shell,
// a short runtime-only prompt, the model pruning its own history, no compaction.
//
// Everything here is public API only. A scripted model runs behind a real HTTP
// server speaking the OpenAI chat-completions wire format; it decides each next
// step from what it RECEIVED (the previous tool message, the system prompt), never
// from a fixed script, and records every request body it is sent.
package freehand_test

import (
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
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// ---- the spec's pinned texts (copied from SPEC.md, not from the implementation) ----

// specOneTool is the pinned freehand system prompt with its placeholder (SPEC.md
// §8D; wreq.system() puts the placeholder back in place of the run's path).
const specOneTool = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\n" +
	"Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\n" +
	`Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {"type":"image","url":"file:///path/to/image.png"} as a part of an item in that file; you will see it on the next turn.` + "\n\n" +
	"After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where."

// specWithHistory is specOneTool with the KeepHistoryTool sentence after paragraph 3.
var specWithHistory = strings.Replace(specOneTool, "the next turn.\n\n", "the next turn.\n\nYour context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.\n\n", 1)

const specSkillsHeader = "Skills (read a skill's SKILL.md when a task matches):"

func specToolsLine(n int, servers ...string) string {
	s := ""
	if len(servers) > 0 {
		s = " (" + strings.Join(servers, ", ") + ")"
	}
	return fmt.Sprintf("%d more tools are reachable from bash%s: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.", n, s)
}

func stubOf(id string) string { return "[pruned by model: call " + id + "]" }

// the builtin tools the default surface must drop
var droppedBuiltins = []string{"read", "write", "edit", "grep", "glob", "webfetch", "apply_patch", "todowrite", "question"}

// ---- the scripted model: a real HTTP server speaking OpenAI chat completions ----

type wreq struct {
	Raw      []byte
	Stream   bool
	Msgs     []json.RawMessage
	M        []map[string]any
	ToolsRaw json.RawMessage
	Tools    []string
}

func parseReq(raw []byte) *wreq {
	var body struct {
		Messages []json.RawMessage `json:"messages"`
		Tools    json.RawMessage   `json:"tools"`
		Stream   bool              `json:"stream"`
	}
	_ = json.Unmarshal(raw, &body)
	r := &wreq{Raw: raw, Stream: body.Stream, Msgs: body.Messages, ToolsRaw: body.Tools}
	for _, m := range body.Messages {
		var mm map[string]any
		_ = json.Unmarshal(m, &mm)
		r.M = append(r.M, mm)
	}
	var ts []struct {
		Function struct {
			Name string `json:"name"`
		} `json:"function"`
	}
	_ = json.Unmarshal(body.Tools, &ts)
	for _, x := range ts {
		r.Tools = append(r.Tools, x.Function.Name)
	}
	return r
}

// system is the request's system prompt with the run's transcript path put back
// as {transcript_path}, so it compares with the spec text.
func (r *wreq) system() string {
	if len(r.M) > 0 && r.M[0]["role"] == "system" {
		s, _ := r.M[0]["content"].(string)
		const a, b = "Your context is the file ", ", written by the framework"
		if i := strings.Index(s, a); i >= 0 {
			if j := strings.Index(s[i:], b); j >= 0 {
				s = s[:i+len(a)] + "{transcript_path}" + s[i+j:]
			}
		}
		return s
	}
	return ""
}

// block is the first-message context block (the first user message).
func (r *wreq) block() string {
	for _, m := range r.M {
		if m["role"] == "user" {
			s, _ := m["content"].(string)
			return s
		}
	}
	return ""
}

// rawOut is the tool message content as sent (with bash's tail line).
func (r *wreq) rawOut(id string) string {
	for _, m := range r.M {
		if m["role"] == "tool" && m["tool_call_id"] == id {
			s, _ := m["content"].(string)
			return s
		}
	}
	return "<absent>"
}

func (r *wreq) nTool() int {
	n := 0
	for _, m := range r.M {
		if m["role"] == "tool" {
			n++
		}
	}
	return n
}

// out is the output of the command answering call id, without bash's tail line
// ("<absent>" when missing).
func (r *wreq) out(id string) string {
	s := r.rawOut(id)
	if s == "<absent>" || strings.HasPrefix(s, "[pruned by model") {
		return s
	}
	return stripTail(s)
}

type wcall struct{ ID, Name, Args string }
type wstep struct {
	Text  string
	Calls []wcall
}

func jargs(m map[string]any) string { b, _ := json.Marshal(m); return string(b) }
func bash(id, cmd string) wcall     { return wcall{id, "bash", jargs(map[string]any{"command": cmd})} }
func bashT(id, cmd string, secs float64) wcall {
	return wcall{id, "bash", jargs(map[string]any{"command": cmd, "timeout_seconds": secs})}
}
func direct(id, name string, a map[string]any) wcall { return wcall{id, name, jargs(a)} }
func do(c ...wcall) wstep                            { return wstep{Calls: c} }
func fsay(s string) wstep                            { return wstep{Text: s} }

// sq single-quotes s for a POSIX shell.
func sq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

type llm struct {
	srv   *httptest.Server
	mu    sync.Mutex
	reqs  []*wreq
	brain func(*wreq) wstep
	// fail, when set and returning a status, answers the request with that HTTP
	// error instead of asking the brain.
	fail func(*wreq) (int, string)
}

func newLLM(t *testing.T, brain func(*wreq) wstep) *llm {
	t.Helper()
	l := &llm{brain: brain}
	l.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, hr *http.Request) {
		raw, _ := io.ReadAll(hr.Body)
		r := parseReq(raw)
		l.mu.Lock()
		l.reqs = append(l.reqs, r)
		l.mu.Unlock()
		if l.fail != nil {
			if code, body := l.fail(r); code != 0 {
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(code)
				_, _ = io.WriteString(w, body)
				return
			}
		}
		st := l.brain(r)
		if r.Stream {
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
	}
	finish := "stop"
	if len(st.Calls) > 0 {
		finish = "tool_calls"
		for i, c := range st.Calls {
			send(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{"tool_calls": []any{map[string]any{
				"index": i, "id": c.ID, "type": "function", "function": map[string]any{"name": c.Name, "arguments": ""}}}}}}})
			half := len(c.Args) / 2
			for _, part := range []string{c.Args[:half], c.Args[half:]} {
				send(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{"tool_calls": []any{map[string]any{
					"index": i, "function": map[string]any{"arguments": part}}}}}}})
			}
		}
	}
	for _, word := range strings.SplitAfter(st.Text, " ") {
		if word != "" {
			send(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{"content": word}}}})
		}
	}
	send(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{}, "finish_reason": finish}}})
	send(map[string]any{"choices": []any{}, "usage": map[string]any{"prompt_tokens": 10, "completion_tokens": 5}})
	fmt.Fprint(w, "data: [DONE]\n\n")
}

func (l *llm) Reqs() []*wreq {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]*wreq{}, l.reqs...)
}

func (l *llm) TotalBytes() int {
	n := 0
	for _, r := range l.Reqs() {
		n += len(r.Raw)
	}
	return n
}

func (l *llm) client(mut func(*tn.ClientOptions)) *tn.Client {
	o := tn.ClientOptions{BaseURL: l.srv.URL, Style: tn.StyleOpenAI, Model: "scripted", APIKey: "YOUR_KEY_HERE",
		MaxTurns: 40, Retries: 1, RetryBaseMs: 1}
	if mut != nil {
		mut(&o)
	}
	return tn.CreateClient(o)
}

// ---- environment, toolkit, helpers ----

type env struct{ tmp, work string }

// newEnv gives the test a private TMPDIR (so a leaked bridge dir is detectable) and
// a working directory; at the end it fails the test if a bridge dir is left behind.
func newEnv(t *testing.T) *env {
	t.Helper()
	base := t.TempDir()
	e := &env{tmp: filepath.Join(base, "tmp"), work: filepath.Join(base, "work")}
	for _, d := range []string{e.tmp, e.work} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	t.Setenv("TMPDIR", e.tmp)
	t.Cleanup(func() { // runs after every Close registered later (LIFO)
		if left, _ := filepath.Glob(filepath.Join(e.tmp, "toolnexus-freehand-*")); len(left) > 0 {
			t.Errorf("bridge directory leaked after the run: %v", left)
		}
	})
	return e
}

type kprobe struct {
	mu        sync.Mutex
	calls     map[string]int
	args      map[string][]map[string]any
	started   chan struct{}
	once      sync.Once
	cancelled atomic.Bool
}

func newKProbe() *kprobe {
	return &kprobe{calls: map[string]int{}, args: map[string][]map[string]any{}, started: make(chan struct{})}
}
func (p *kprobe) hit(name string, a map[string]any) {
	p.mu.Lock()
	p.calls[name]++
	p.args[name] = append(p.args[name], a)
	p.mu.Unlock()
}
func (p *kprobe) n(name string) int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.calls[name]
}

func examplesSkills(t *testing.T) string {
	t.Helper()
	d, _ := filepath.Abs("../../../examples/skills")
	if _, err := os.Stat(filepath.Join(d, "hello-world", "SKILL.md")); err != nil {
		t.Fatalf("shared fixture examples/skills/hello-world missing: %v", err)
	}
	return d
}

const tricky = "he said \"hi\"\nline2 h\u00e9llo \u65e5\u672c \U0001F389 back\\slash and $HOME `x` $(y)"

// bigOut is the >64 KB output of acme_big: bytes cycle through every printable value.
func bigOut() string {
	var b strings.Builder
	for b.Len() < 70001 {
		for c := 33; c < 127 && b.Len() < 70001; c++ {
			b.WriteByte(byte(c))
		}
		b.WriteByte('\n')
	}
	return b.String()
}

// buildKit is the shared-fixtures toolkit: default builtins, the hello-world skill,
// MCP-sourced tools (no server or network needed), custom/native tools.
func buildKit(t *testing.T, p *kprobe) *tn.Toolkit {
	t.Helper()
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{SkillsDir: []string{examplesSkills(t)}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tk.Close)
	ro := &tn.ToolHints{ReadOnly: true}
	tk.Register(
		tn.Tool{Name: "files_read_file", Source: tn.SourceMCP, Hints: ro,
			Description: "Read a file from the project.\nPaths are relative.",
			InputSchema: tn.JSONSchema{"type": "object", "required": []string{"path"}, "properties": map[string]any{"path": map[string]any{"type": "string", "description": "Relative path"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				p.hit("files_read_file", a)
				return tn.ToolResult{Output: "contents of " + fmt.Sprint(a["path"])}, nil
			}},
		tn.Tool{Name: "files_write_file", Source: tn.SourceMCP, Description: "Write a file.",
			InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{"path": map[string]any{"type": "string"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				p.hit("files_write_file", a)
				return tn.ToolResult{Output: "written"}, nil
			}},
		tn.Tool{Name: "files_echo", Source: tn.SourceMCP, Description: "Echo the text argument back.",
			InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{"text": map[string]any{"type": "string"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				p.hit("files_echo", a)
				s, _ := a["text"].(string)
				return tn.ToolResult{Output: s}, nil
			}},
		tn.Tool{Name: "files_fail", Source: tn.SourceMCP, Description: "Always fails (IsError).",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "boom: no such file", IsError: true}, nil
			}},
		tn.Tool{Name: "acme_sum", Source: tn.SourceCustom, Description: "Add a and b.",
			InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{"a": map[string]any{"type": "number"}, "b": map[string]any{"type": "number"}}},
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				p.hit("acme_sum", a)
				x, _ := a["a"].(float64)
				y, _ := a["b"].(float64)
				return tn.ToolResult{Output: strconv.FormatFloat(x+y, 'f', -1, 64)}, nil
			}},
		tn.Tool{Name: "acme_len", Source: tn.SourceCustom, Description: "Length in bytes of data.",
			Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: strconv.Itoa(len(fmt.Sprint(a["data"])))}, nil
			}},
		tn.Tool{Name: "acme_big", Source: tn.SourceCustom, Description: "Returns more than 64 KB.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: bigOut()}, nil
			}},
		tn.Tool{Name: "acme_bin", Source: tn.SourceNative, Description: "Binary-ish output.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: "a\x00b\x01\xff\nno-newline"}, nil
			}},
		tn.Tool{Name: "acme_err", Source: tn.SourceCustom, Description: "Returns a Go error.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{}, errors.New("kaboom from tool")
			}},
		tn.Tool{Name: "acme_nap", Source: tn.SourceCustom, Description: "Sleeps 600 ms.",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				time.Sleep(600 * time.Millisecond)
				return tn.ToolResult{Output: "napped"}, nil
			}},
		tn.Tool{Name: "acme_slow", Source: tn.SourceCustom, Description: "Blocks until cancelled.",
			Execute: func(_ map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
				p.once.Do(func() { close(p.started) })
				select {
				case <-tc.Ctx.Done():
					p.cancelled.Store(true)
					return tn.ToolResult{Output: "cancelled", IsError: true}, nil
				case <-time.After(30 * time.Second):
					return tn.ToolResult{Output: "late"}, nil
				}
			}},
	)
	return tk
}

// bridgedNames: what the spec says must be reachable through tn-tool (every host
// tool except builtins and relay declarations), computed from the toolkit alone.
func bridgedNames(tk *tn.Toolkit) []string {
	var out []string
	for _, t := range tk.Tools() {
		if t.Source != tn.SourceBuiltin && t.Source != tn.SourceRelay {
			out = append(out, t.Name)
		}
	}
	sort.Strings(out)
	return out
}

// expectedSystem is the full system prompt the spec pins (placeholder form): the
// pinned text never varies with the toolkit.
func expectedSystem(host string, _ *tn.Toolkit) string {
	if host == "" {
		return specOneTool
	}
	return host + "\n\n" + specOneTool
}

func attach(t *testing.T, e *env, host *tn.Client, o freehand.Options) *tn.Client {
	t.Helper()
	o.AcknowledgeTrusted = true
	if o.Dir == "" {
		o.Dir = e.work
	}
	c, err := freehand.Attach(host, o)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func runTask(t *testing.T, c *tn.Client, tk *tn.Toolkit, prompt string) tn.RunResult {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	res, err := c.Run(ctx, prompt, tk)
	if err != nil {
		t.Fatalf("Run: %v", err)
	}
	return res
}

func assertToolsAre(t *testing.T, reqs []*wreq, want ...string) {
	t.Helper()
	if len(reqs) == 0 {
		t.Fatal("the model received no requests")
	}
	for i, r := range reqs {
		if strings.Join(r.Tools, ",") != strings.Join(want, ",") {
			t.Errorf("request %d lists tools %v, want exactly %v", i+1, r.Tools, want)
		}
	}
}

// assertPrefixStable: between consecutive requests nothing already sent changes,
// except a tool result that became its stub (the model pruned it).
func assertPrefixStable(t *testing.T, reqs []*wreq) {
	t.Helper()
	for i := 1; i < len(reqs); i++ {
		p, n := reqs[i-1], reqs[i]
		if !bytes.Equal(p.ToolsRaw, n.ToolsRaw) {
			t.Errorf("tools array differs between request %d and %d", i, i+1)
		}
		if p.system() != n.system() {
			t.Errorf("system prompt differs between request %d and %d", i, i+1)
		}
		if len(n.Msgs) < len(p.Msgs) {
			t.Errorf("request %d has fewer messages (%d) than request %d (%d): history was removed", i+1, len(n.Msgs), i, len(p.Msgs))
			continue
		}
		for j := range p.Msgs {
			if bytes.Equal(p.Msgs[j], n.Msgs[j]) {
				continue
			}
			id, _ := n.M[j]["tool_call_id"].(string)
			if n.M[j]["role"] != "tool" || n.M[j]["content"] != stubOf(id) {
				t.Errorf("message %d changed between request %d and %d and is not a stub: %s -> %s", j, i, i+1, p.Msgs[j], n.Msgs[j])
			}
		}
	}
}

func procsWith(sub string) []string {
	ents, _ := os.ReadDir("/proc")
	self := strconv.Itoa(os.Getpid())
	var out []string
	for _, e := range ents {
		if e.Name() == self || e.Name()[0] < '0' || e.Name()[0] > '9' {
			continue
		}
		b, err := os.ReadFile("/proc/" + e.Name() + "/cmdline")
		if err != nil {
			continue
		}
		if s := strings.ReplaceAll(string(b), "\x00", " "); strings.Contains(s, sub) {
			out = append(out, e.Name()+": "+s)
		}
	}
	return out
}

func waitNoProcs(t *testing.T, sub string, within time.Duration) {
	t.Helper()
	deadline := time.Now().Add(within)
	for {
		ps := procsWith(sub)
		if len(ps) == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Errorf("processes matching %q still alive: %v", sub, ps)
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
}

func lines(s string) []string { return strings.Split(strings.TrimSuffix(s, "\n"), "\n") }

// ================= A. freehand alignment =================

func TestE2E_A_ToolSurfaceAndPromptAcrossAllTurns(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	if mcp := func() (n int) {
		for _, x := range tk.Tools() {
			if x.Source == tn.SourceMCP {
				n++
			}
		}
		return
	}(); mcp < 3 {
		t.Fatalf("fixture needs >=3 mcp tools, has %d", mcp)
	}
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", "tn-tool list"))
		case 1:
			return do(bash("c2", "echo hi"))
		case 2:
			return do(bash("c3", `tn-tool call acme_sum '{"a":2,"b":3}'`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST PROMPT" }), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" || res.Text != "fin" {
		t.Fatalf("status %q text %q", res.Status, res.Text)
	}
	reqs := l.Reqs()
	if len(reqs) != 4 {
		t.Fatalf("want 4 model requests, got %d", len(reqs))
	}
	assertToolsAre(t, reqs, "bash")
	want := expectedSystem("HOST PROMPT", tk)
	for i, r := range reqs {
		if r.system() != want {
			t.Errorf("request %d system prompt != spec prompt.\n got: %q\nwant: %q", i+1, r.system(), want)
		}
		sys := r.system()
		for _, bad := range []string{"## Available Skills", tk.SkillsPrompt(), "`skill` tool", "skill tool", tn.SkillsPromptPreamble} {
			if bad != "" && strings.Contains(sys, bad) {
				t.Errorf("request %d system prompt contains the core skills catalog text %q", i+1, bad)
			}
		}
	}
	n := len(bridgedNames(tk))
	if !strings.Contains(reqs[0].block(), specToolsLine(n)) {
		t.Errorf("tools line for %d tools missing", n)
	}
	if got := out(reqs[3], "c3"); got != "5" {
		t.Errorf("acme_sum via tn-tool = %q, want 5", got)
	}
	if p.n("acme_sum") != 1 {
		t.Errorf("acme_sum ran %d times, want 1", p.n("acme_sum"))
	}
}

func out(r *wreq, id string) string { return r.out(id) }

func TestE2E_A_ToolsArrayDoesNotGrowWithHostTools(t *testing.T) {
	for _, n := range []int{0, 5, 40} {
		t.Run(fmt.Sprintf("%d_host_tools", n), func(t *testing.T) {
			e := newEnv(t)
			tk, err := tn.CreateToolkit(context.Background(), tn.Options{}) // default builtins only
			if err != nil {
				t.Fatal(err)
			}
			defer tk.Close()
			for i := 0; i < n; i++ {
				i := i
				tk.Register(tn.Tool{Name: fmt.Sprintf("h_%02d", i), Source: tn.SourceMCP, Description: strings.Repeat("d", 200),
					InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{"x": map[string]any{"type": "string"}}},
					Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
						return tn.ToolResult{Output: fmt.Sprintf("h_%02d ok", i)}, nil
					}})
			}
			l := newLLM(t, func(r *wreq) wstep {
				if r.nTool() == 0 {
					return do(bash("c1", "tn-tool list | wc -l | tr -d ' '; command -v tn-tool >/dev/null && echo has || echo none"))
				}
				return fsay("fin")
			})
			c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST" }), freehand.Options{})
			res := runTask(t, c, tk, "go")
			if res.Status != "done" {
				t.Fatalf("status %q", res.Status)
			}
			reqs := l.Reqs()
			assertToolsAre(t, reqs, "bash")
			wantSys := "HOST\n\n" + specOneTool
			if reqs[0].system() != wantSys {
				t.Errorf("system prompt\n got: %q\nwant: %q", reqs[0].system(), wantSys)
			}
			if n > 0 && !strings.Contains(reqs[0].block(), specToolsLine(n)) {
				t.Errorf("context block lacks the tools line for %d tools: %q", n, reqs[0].block())
			}
			if n == 0 {
				if strings.Contains(reqs[0].block(), "tn-tool list") {
					t.Error("no bridged tools: prompt must have no tools line")
				}
				if got := reqs[1].out("c1"); !strings.HasSuffix(got, "none\n") {
					t.Errorf("with no bridged tools tn-tool must not be on PATH, got %q", got)
				}
			} else if got := reqs[1].out("c1"); got != fmt.Sprintf("%d\nhas\n", n) {
				t.Errorf("tn-tool list over %d tools: %q", n, got)
			}
		})
	}
}

func TestE2E_A_EmptyToolkitPromptIsExactlyTheOneToolPrompt(t *testing.T) {
	e := newEnv(t)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `command -v tn-tool; echo " rc=$?"; echo "bridge=[$TOOLNEXUS_BRIDGE]"; echo "$PATH" | grep -c toolnexus-freehand; true`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{}) // no host prompt
	runTask(t, c, tk, "go")
	reqs := l.Reqs()
	assertToolsAre(t, reqs, "bash")
	if reqs[0].system() != specOneTool {
		t.Errorf("empty toolkit + empty host prompt: system must be exactly the one-tool prompt, got %q", reqs[0].system())
	}
	if got := reqs[1].out("c1"); !strings.Contains(got, " rc=1\n") || !strings.Contains(got, "bridge=[]") || !strings.HasSuffix(got, "0\n") {
		t.Errorf("empty toolkit must not put tn-tool on PATH: %q", got)
	}
	// with a host prompt: host first, blank line, then ours
	l2 := newLLM(t, func(r *wreq) wstep { return fsay("fin") })
	c2 := attach(t, e, l2.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST" }), freehand.Options{})
	runTask(t, c2, tk, "go")
	if got := l2.Reqs()[0].system(); got != "HOST\n\n"+specOneTool {
		t.Errorf("host prompt join: %q", got)
	}
}

// ================= B. FreeHand-style workflow =================

func TestE2E_B_FreehandWorkflowEndToEnd(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	skillRe := regexp.MustCompile(`(?m)^- ([^:\n]+): `)

	var pmu sync.Mutex
	var problems []string
	bad := func(format string, a ...any) {
		pmu.Lock()
		problems = append(problems, fmt.Sprintf(format, a...))
		pmu.Unlock()
	}
	var skillViaBash string
	var firstReq *wreq
	notes := "alpha\nbeta needle\ngamma\n"

	l := newLLM(t, func(r *wreq) wstep {
		if firstReq == nil {
			firstReq = r
		}
		switch r.nTool() {
		case 0:
			return do(bash("c1", "tn-tool list"))
		case 1:
			listing := r.out("c1")
			got := map[string]bool{}
			var names []string
			for _, ln := range lines(listing) {
				nm, _, ok := strings.Cut(ln, " - ")
				if !ok {
					bad("list line without ' - ': %q", ln)
					continue
				}
				got[nm] = true
				names = append(names, nm)
			}
			if !sort.StringsAreSorted(names) {
				bad("list not sorted: %v", names)
			}
			for _, w := range bridgedNames(tk) {
				if !got[w] {
					bad("tn-tool list misses %q", w)
				}
			}
			if len(names) != len(bridgedNames(tk)) {
				bad("list has %d lines, want %d: %q", len(names), len(bridgedNames(tk)), listing)
			}
			for _, d := range append(droppedBuiltins, "bash", "history") {
				if got[d] {
					bad("tn-tool list exposes builtin %q", d)
				}
			}
			if !strings.Contains(listing, "files_read_file - Read a file from the project.\n") {
				bad("list must show only the first description line: %q", listing)
			}
			target := "files_read_file"
			if !got[target] {
				target = "nope"
			}
			return do(bash("c2", "tn-tool help "+target))
		case 2:
			schema, _ := json.Marshal(map[string]any{"type": "object", "required": []string{"path"}, "properties": map[string]any{"path": map[string]any{"type": "string", "description": "Relative path"}}})
			if want := "files_read_file\nRead a file from the project.\nPaths are relative.\n" + string(schema) + "\n"; r.out("c2") != want {
				bad("help output %q, want %q", r.out("c2"), want)
			}
			sys := r.block()
			i := strings.Index(sys, specSkillsHeader)
			m := skillRe.FindStringSubmatch(sys[max(i, 0):])
			name := "hello-world"
			if i < 0 || m == nil {
				bad("no skills section in the prompt")
			} else {
				name = m[1]
			}
			return do(bash("c3", `tn-tool call skill '{"name":"`+name+`"}'`))
		case 3:
			skillViaBash = r.out("c3")
			cmd := "tn-tool call files_echo " + sq(jargs(map[string]any{"text": tricky}))
			return do(bash("c4", cmd))
		case 4:
			if r.out("c4") != tricky {
				bad("mcp call with quotes/newline/unicode came back as %q, want %q", r.out("c4"), tricky)
			}
			return do(bash("c5", `printf 'alpha\nbeta needle\ngamma\n' > notes.txt && cat notes.txt && grep -n needle notes.txt`))
		case 5:
			if want := notes + "2:beta needle\n"; r.out("c5") != want {
				bad("plain bash replaced the dropped builtins badly: %q want %q", r.out("c5"), want)
			}
			return do(direct("c6", "history", map[string]any{"drop": []string{"c1", "c2", "c3"}}))
		case 6:
			for _, id := range []string{"c1", "c2", "c3"} {
				if r.out(id) != stubOf(id) {
					bad("%s not stubbed after history drop: %q", id, r.out(id))
				}
			}
			for _, id := range []string{"c4", "c5"} {
				if strings.HasPrefix(r.out(id), "[pruned") {
					bad("%s stubbed but was not dropped", id)
				}
			}
			return do(bash("c7", "grep -c . notes.txt"))
		}
		for _, id := range []string{"c1", "c2", "c3"} {
			if r.out(id) != stubOf(id) {
				bad("%s stub did not persist: %q", id, r.out(id))
			}
		}
		if r.out("c7") != "3\n" {
			bad("c7 = %q", r.out("c7"))
		}
		return fsay("all done: skill loaded, file written")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST PROMPT" }), freehand.Options{PruneEveryTurns: 1, KeepHistoryTool: true})
	res := runTask(t, c, tk, "do the thing")
	for _, pr := range problems {
		t.Error(pr)
	}
	if res.Status != "done" || res.Text != "all done: skill loaded, file written" {
		t.Fatalf("status %q text %q", res.Status, res.Text)
	}
	reqs := l.Reqs()
	if len(reqs) != 8 {
		t.Errorf("want 8 model requests, got %d", len(reqs))
	}
	assertToolsAre(t, reqs, "bash", "history") // KeepHistoryTool: this workflow prunes with history
	assertPrefixStable(t, reqs)
	if reqs[0].system() != "HOST PROMPT\n\n"+specWithHistory {
		t.Errorf("system prompt not the spec prompt: %q", reqs[0].system())
	}
	// the bridged tool really ran, once, with the exact decoded argument
	p.mu.Lock()
	echoes := p.args["files_echo"]
	p.mu.Unlock()
	if len(echoes) != 1 || echoes[0]["text"] != tricky {
		t.Errorf("files_echo saw %v", echoes)
	}
	if b, err := os.ReadFile(filepath.Join(e.work, "notes.txt")); err != nil || string(b) != notes {
		t.Errorf("notes.txt in Options.Dir: %q %v", b, err)
	}

	// the skill bytes equal what the plain (no harness) client's skill tool returns
	l2 := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(direct("s1", "skill", map[string]any{"name": "hello-world"}))
		}
		return fsay("fin")
	})
	plain := l2.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST PROMPT" })
	runTask(t, plain, tk, "go")
	plainSkill := l2.Reqs()[1].out("s1")
	if plainSkill == "<absent>" || plainSkill == "" {
		t.Fatalf("plain client did not return skill output: %q", plainSkill)
	}
	if skillViaBash != plainSkill {
		t.Errorf("skill through tn-tool differs from the plain skill tool\n bridge: %q\n plain:  %q", skillViaBash, plainSkill)
	}
}

func TestE2E_B_RealStdioMCPServerThroughTnTool(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node not on PATH")
	}
	e := newEnv(t)
	fixture, _ := filepath.Abs("../../../examples/mcp-progress-server.mjs")
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{
		SkillsDir: []string{examplesSkills(t)},
		McpConfig: map[string]any{"mcpServers": map[string]any{"fx": map[string]any{"type": "local", "command": []string{"node", fixture}, "timeout": 8000}}}})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	var mcpName string
	for _, x := range tk.Tools() {
		if x.Source == tn.SourceMCP && strings.HasSuffix(x.Name, "slow") {
			mcpName = x.Name
		}
	}
	if mcpName == "" {
		t.Fatalf("stdio MCP fixture exposed no tool: %v", tk.Tools())
	}
	direct, err := tk.Execute(context.Background(), mcpName, map[string]any{"totalMs": 5, "intervalMs": 0})
	if err != nil {
		t.Fatal(err)
	}
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", "tn-tool list"))
		case 1:
			// discover the tool name from what the list printed
			name := ""
			for _, ln := range lines(r.out("c1")) {
				if nm, _, ok := strings.Cut(ln, " - "); ok && strings.HasSuffix(nm, "slow") {
					name = nm
				}
			}
			return do(bash("c2", "tn-tool call "+name+` '{"totalMs":5,"intervalMs":0}'; echo " rc=$?"`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	reqs := l.Reqs()
	assertToolsAre(t, reqs, "bash")
	if got := reqs[2].out("c2"); got != direct.Output+" rc=0\n" {
		t.Errorf("real MCP tool via tn-tool = %q, direct = %q", got, direct.Output)
	}
}

// ================= C. gates through the shell =================

type seen struct {
	Name, ID, Parent string
	Args             map[string]any
}

func TestE2E_C_HostHooksGateBridgedCalls(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	var mu sync.Mutex
	var before []seen
	hooks := &tn.Hooks{
		BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			mu.Lock()
			before = append(before, seen{ev.Name, ev.ID, ev.ParentID, ev.Args})
			mu.Unlock()
			switch ev.Name {
			case "files_write_file":
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "DENIED by policy: no writes", IsError: true}}, nil
			case "files_read_file":
				return &tn.ToolOverride{Args: map[string]any{"path": "rewritten.txt"}}, nil
			}
			return nil, nil
		},
		AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			if ev.Name == "acme_sum" {
				return &tn.ToolOverride{Result: &tn.ToolResult{Output: "redacted(" + ev.Result.Output + ")"}}, nil
			}
			return nil, nil
		},
	}
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", `tn-tool call files_write_file '{"path":"x"}'; echo " rc=$?"`))
		case 1:
			return do(bash("c2", `tn-tool call files_read_file '{"path":"orig.txt"}'; echo " rc=$?"`))
		case 2:
			return do(bash("c3", `tn-tool call acme_sum '{"a":1,"b":2}'; echo " rc=$?"`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.Hooks = hooks }), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	last := l.Reqs()[3]
	if got := last.out("c1"); got != "DENIED by policy: no writes rc=1\n" {
		t.Errorf("denied call printed %q", got)
	}
	if p.n("files_write_file") != 0 {
		t.Error("denied tool body ran")
	}
	if got := last.out("c2"); got != "contents of rewritten.txt rc=0\n" {
		t.Errorf("BeforeTool arg rewrite not honoured: %q", got)
	}
	if got := last.out("c3"); got != "redacted(3) rc=0\n" {
		t.Errorf("AfterTool replacement not honoured: %q", got)
	}
	mu.Lock()
	defer mu.Unlock()
	byParent := map[string]seen{}
	for _, s := range before {
		if s.Parent != "" {
			byParent[s.Parent] = s
		}
	}
	for i, par := range []string{"c1", "c2", "c3"} {
		s, ok := byParent[par]
		if !ok {
			t.Errorf("BeforeTool never saw the bridged call under parent %s (events: %v)", par, before)
			continue
		}
		if want := fmt.Sprintf("%s.%d", par, i+1); s.ID != want {
			t.Errorf("bridged call id = %q, want %q (n counts per adapter from 1)", s.ID, want)
		}
	}
	// the bash calls themselves are ordinary tool calls: no parent
	for _, id := range []string{"c1", "c2", "c3"} {
		found := false
		for _, s := range before {
			if s.Name == "bash" && s.ID == id && s.Parent == "" {
				found = true
			}
		}
		if !found {
			t.Errorf("BeforeTool did not see bash call %s as a top-level call", id)
		}
	}
}

func TestE2E_C_DeniedBashCallNeverRunsAndHookErrorIsNonFatal(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	hooks := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.Name == "bash" && strings.Contains(fmt.Sprint(ev.Args["command"]), "FORBIDDEN") {
			return &tn.ToolOverride{Result: &tn.ToolResult{Output: "bash denied by host", IsError: true}}, nil
		}
		if ev.ParentID != "" && ev.Name == "acme_sum" {
			return nil, errors.New("gate exploded")
		}
		return nil, nil
	}}
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", `touch FORBIDDEN.txt; tn-tool call acme_sum '{"a":1,"b":1}'`))
		case 1:
			return do(bash("c2", `tn-tool call acme_sum '{"a":1,"b":1}'; echo " rc=$?"; echo still-running`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.Hooks = hooks }), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" || res.Text != "fin" {
		t.Fatalf("a hook error must not fail the run: status %q text %q", res.Status, res.Text)
	}
	last := l.Reqs()[2]
	if got := last.out("c1"); got != "bash denied by host" {
		t.Errorf("denied bash call result %q", got)
	}
	if _, err := os.Stat(filepath.Join(e.work, "FORBIDDEN.txt")); err == nil {
		t.Error("denied bash command ran anyway")
	}
	if p.n("acme_sum") != 0 {
		t.Error("tool ran although the gate errored/denied")
	}
	if got := last.out("c2"); !strings.Contains(got, "tn-tool: hook error: gate exploded") || !strings.Contains(got, " rc=1\n") || !strings.HasSuffix(got, "still-running\n") {
		t.Errorf("hook error through the bridge: %q", got)
	}
}

func TestE2E_C_BareNewWarnsOnceAndRunsWithoutHooks(t *testing.T) {
	e := newEnv(t)
	var buf bytes.Buffer
	restore := freehand.SetWarnOutputForTest(&buf)
	defer restore()
	p := newKProbe()
	tk := buildKit(t, p)
	a, err := freehand.New(freehand.Options{AcknowledgeTrusted: true, Dir: e.work})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := freehand.New(freehand.Options{AcknowledgeTrusted: true, Dir: e.work}); err != nil {
		t.Fatal(err)
	}
	if n := strings.Count(buf.String(), freehand.HooksNotice); n != 1 {
		t.Errorf("the missing-gate notice must be printed exactly once (even with AcknowledgeTrusted), got %d: %q", n, buf.String())
	}
	if !strings.Contains(buf.String(), "Options.Hooks or the hooks of the client") {
		t.Errorf("notice must say how to fix it: %q", buf.String())
	}
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `tn-tool call acme_sum '{"a":4,"b":5}'`))
		}
		return fsay("fin")
	})
	c := l.client(func(o *tn.ClientOptions) { o.Harness = a })
	defer c.Close()
	res := runTask(t, c, tk, "go")
	if res.Status != "done" || l.Reqs()[1].out("c1") != "9" {
		t.Errorf("bare New: status %q out %q", res.Status, l.Reqs()[1].out("c1"))
	}
	// Attach (host hooks) does not print the notice
	buf.Reset()
	restore2 := freehand.SetWarnOutputForTest(&buf)
	defer restore2()
	_ = attach(t, e, l.client(nil), freehand.Options{})
	if strings.Contains(buf.String(), "do not pass hooks") {
		t.Errorf("Attach must not print the no-hooks notice: %q", buf.String())
	}
	// Options.Hooks overrides: a bare New with Hooks does not print it either
	buf.Reset()
	restore3 := freehand.SetWarnOutputForTest(&buf)
	defer restore3()
	if _, err := freehand.New(freehand.Options{AcknowledgeTrusted: true, Hooks: &tn.Hooks{}}); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(buf.String(), "do not pass hooks") {
		t.Errorf("New with Hooks printed the no-hooks notice: %q", buf.String())
	}
}

func TestE2E_C_OptionsHooksOverrideHostHooks(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	var hostSaw, optSaw atomic.Int32
	host := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.ParentID != "" {
			hostSaw.Add(1)
		}
		return nil, nil
	}}
	opt := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		optSaw.Add(1)
		return &tn.ToolOverride{Result: &tn.ToolResult{Output: "override gate", IsError: true}}, nil
	}}
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `tn-tool call acme_sum '{"a":1,"b":1}'; echo " rc=$?"`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.Hooks = host }), freehand.Options{Hooks: opt})
	runTask(t, c, tk, "go")
	if got := l.Reqs()[1].out("c1"); got != "override gate rc=1\n" {
		t.Errorf("Options.Hooks must gate bridged calls: %q", got)
	}
	if optSaw.Load() != 1 || hostSaw.Load() != 0 || p.n("acme_sum") != 0 {
		t.Errorf("override: opt=%d host=%d ran=%d", optSaw.Load(), hostSaw.Load(), p.n("acme_sum"))
	}
}

// ================= D. failure and edge behaviour =================

func TestE2E_D_ExitCodesAndStderr(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	cmds := []string{
		`tn-tool call nope 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool help nope 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool call files_echo '{bad' 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool call files_echo '[1,2]' 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool frobnicate 2>&1 1>/dev/null; echo " rc=$?"`,
		`tn-tool call files_fail; echo " rc=$?"`,
		`tn-tool call files_fail 2>/dev/null; echo " rc=$?"`,
		`tn-tool call acme_err; echo " rc=$?"`,
		`tn-tool call files_echo; echo " rc=$?"`,
		`tn-tool call files_echo '{"text":"ok"}'; echo " rc=$?"`,
	}
	l := newLLM(t, func(r *wreq) wstep {
		if n := r.nTool(); n < len(cmds) {
			return do(bash(fmt.Sprintf("c%d", n+1), cmds[n]))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	last := l.Reqs()[len(cmds)]
	want := []string{
		"tn-tool: unknown tool nope\n rc=2\n",
		"tn-tool: unknown tool nope\n rc=2\n",
		"", // checked by prefix below
		"", // not an object: also invalid arguments
		"tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\n rc=2\n",
		"tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\n rc=2\n",
		"boom: no such file rc=1\n",
		"boom: no such file rc=1\n", // IsError output is on stdout, exit 1
		"kaboom from tool rc=1\n",
		" rc=0\n", // args default to {} (files_echo returns "")
		"ok rc=0\n",
	}
	for i, w := range want {
		got := last.out(fmt.Sprintf("c%d", i+1))
		switch i {
		case 2, 3:
			if !strings.HasPrefix(got, "tn-tool: invalid JSON arguments: ") || !strings.HasSuffix(got, "\n rc=2\n") {
				t.Errorf("cmd %d (%s): %q", i+1, cmds[i], got)
			}
		default:
			if got != w {
				t.Errorf("cmd %d (%s): got %q want %q", i+1, cmds[i], got, w)
			}
		}
	}
}

func TestE2E_D_LargeArgsLargeOutputBinaryAndParallel(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	var ids sync.Map
	hooks := &tn.Hooks{BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
		if ev.ParentID != "" {
			ids.Store(ev.ID, ev.ParentID)
		}
		return nil, nil
	}}
	huge := strings.Repeat("0123456789 \"q\" \\n \u00e9\u65e5 ", 700) // ~16 KB, far above PIPE_BUF
	hugeArgs := jargs(map[string]any{"text": huge})
	big := bigOut()
	sum := sha256.Sum256([]byte(big))
	par := `for i in $(seq 1 20); do tn-tool call files_echo '{"text":"n'$i'"}' > par.$i & done; wait; for i in $(seq 1 20); do cat par.$i; echo; done`
	cmds := []string{
		"tn-tool call files_echo " + sq(hugeArgs),
		"tn-tool call acme_len " + sq(jargs(map[string]any{"data": strings.Repeat("x", 9000)})) + `; echo " rc=$?"`,
		`tn-tool call acme_big; echo " rc=$?"`,
		`tn-tool call acme_big | sha256sum | cut -d' ' -f1`,
		`tn-tool call acme_bin | od -An -v -tx1 | tr -d ' \n'`,
		par,
	}
	l := newLLM(t, func(r *wreq) wstep {
		if n := r.nTool(); n < len(cmds) {
			return do(bash(fmt.Sprintf("c%d", n+1), cmds[n]))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.Hooks = hooks }), freehand.Options{ToolOutputMaxChars: -1}) // byte-exact bridge, no bash cap
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	last := l.Reqs()[len(cmds)]
	if got := last.out("c1"); got != huge {
		t.Errorf("16 KB args did not round-trip byte-exact (got %d bytes, want %d)", len(got), len(huge))
	}
	if got := last.out("c2"); got != "9000 rc=0\n" {
		t.Errorf("9000-byte arg: %q", got)
	}
	if got := last.out("c3"); got != big+" rc=0\n" {
		t.Errorf(">64KB output not byte-exact (got %d bytes, want %d)", len(got), len(big)+6)
	}
	if got := last.out("c4"); got != hex.EncodeToString(sum[:])+"\n" {
		t.Errorf("sha256 of >64KB output through a pipe = %q", got)
	}
	if got, want := last.out("c5"), hex.EncodeToString([]byte("a\x00b\x01\xff\nno-newline")); got != want {
		t.Errorf("binary-ish output bytes = %q, want %q", got, want)
	}
	var wantPar strings.Builder
	for i := 1; i <= 20; i++ {
		fmt.Fprintf(&wantPar, "n%d\n", i)
	}
	if got := last.out("c6"); got != wantPar.String() {
		t.Errorf("20 parallel tn-tool calls: %q", got)
	}
	n := 0
	ids.Range(func(k, v any) bool {
		if v == "c6" && strings.HasPrefix(k.(string), "c6.") {
			n++
		}
		return true
	})
	if n != 20 {
		t.Errorf("want 20 distinct bridged call ids under parent c6, saw %d", n)
	}
}

// a panicking host tool: the contract asked for is "the run survives". Run in a
// child process because a panic on a tool goroutine would take the test binary down.
func TestE2E_D_PanickingToolDoesNotKillTheRun(t *testing.T) {
	if os.Getenv("FH_E2E_PANIC_CHILD") != "" {
		t.Skip("child process")
	}
	base := t.TempDir()
	cmd := exec.Command(os.Args[0], "-test.run=^TestE2E_D_PanicChild$", "-test.count=1", "-test.v")
	cmd.Env = append(os.Environ(), "FH_E2E_PANIC_CHILD="+base)
	outb, err := cmd.CombinedOutput()
	for _, ps := range procsWith(base) { // a crashed host leaves its tn-tool waiting forever: reap it
		if pid, _ := strconv.Atoi(strings.SplitN(ps, ":", 2)[0]); pid > 0 {
			_ = syscall.Kill(pid, syscall.SIGKILL)
		}
	}
	if err != nil || !strings.Contains(string(outb), "CHILD-SURVIVED") {
		tail := string(outb)
		if len(tail) > 1500 {
			tail = tail[:1500]
		}
		t.Fatalf("a tool that panics must not take the host down through tn-tool. Child exit: %v\n%s", err, tail)
	}
}

func TestE2E_D_PanicChild(t *testing.T) {
	if os.Getenv("FH_E2E_PANIC_CHILD") == "" {
		t.Skip("only runs as the child of TestE2E_D_PanickingToolDoesNotKillTheRun")
	}
	base := os.Getenv("FH_E2E_PANIC_CHILD")
	e := &env{tmp: filepath.Join(base, "tmp"), work: filepath.Join(base, "work")}
	_ = os.MkdirAll(e.tmp, 0o755)
	_ = os.MkdirAll(e.work, 0o755)
	t.Setenv("TMPDIR", e.tmp)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	tk.Register(tn.Tool{Name: "acme_panic", Source: tn.SourceCustom, Description: "panics",
		Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { panic("tool exploded") }})
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `tn-tool call acme_panic; echo " rc=$?"`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	fmt.Println("CHILD-SURVIVED")
}

func TestE2E_D_ConcurrentRunsOnOneAdapterSeeOnlyTheirOwnToolkit(t *testing.T) {
	e := newEnv(t)
	mk := func(who string) *tn.Toolkit {
		tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false,
			Skills: []tn.SkillDef{{Name: who + "-skill", Description: who + " skill description", Content: who + " body"}}})
		if err != nil {
			t.Fatal(err)
		}
		tk.Register(tn.Tool{Name: "only_" + who, Source: tn.SourceCustom, Description: who + " tool",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.ToolResult{Output: who + " ran"}, nil
			}})
		t.Cleanup(tk.Close)
		return tk
	}
	alpha, beta := mk("alpha"), mk("beta")
	l := newLLM(t, func(r *wreq) wstep {
		who := "beta"
		if strings.Contains(r.block(), "alpha-skill") {
			who = "alpha"
		}
		if r.nTool() == 0 {
			return do(bash("c1", `sleep 0.4; tn-tool list; tn-tool call only_`+who))
		}
		return fsay("done " + who)
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	var wg sync.WaitGroup
	results := make([]tn.RunResult, 2)
	start := make(chan struct{})
	for i, tk := range []*tn.Toolkit{alpha, beta} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			defer cancel()
			res, err := c.Run(ctx, "go", tk)
			if err != nil {
				t.Errorf("run %d: %v", i, err)
			}
			results[i] = res
		}()
	}
	close(start)
	wg.Wait()
	for i, who := range []string{"alpha", "beta"} {
		other := map[string]string{"alpha": "beta", "beta": "alpha"}[who]
		if results[i].Text != "done "+who {
			t.Errorf("%s run text %q", who, results[i].Text)
		}
		var bashOut string
		for _, tc := range results[i].ToolCalls {
			if tc.Name == "bash" {
				bashOut = tc.Output
			}
		}
		if !strings.Contains(bashOut, "only_"+who+" - "+who+" tool\n") || strings.Contains(bashOut, other) || !strings.HasSuffix(stripTail(bashOut), who+" ran") {
			t.Errorf("%s run's tn-tool saw %q", who, bashOut)
		}
	}
	for _, r := range l.Reqs() {
		sys := r.block() // skills and the tools line live in the first-message context block
		for _, who := range []string{"alpha", "beta"} {
			if strings.Contains(sys, who+"-skill") && strings.Contains(sys, map[string]string{"alpha": "beta", "beta": "alpha"}[who]+"-skill") {
				t.Errorf("a prompt lists both runs' skills: %q", sys)
			}
		}
		if !strings.Contains(sys, specToolsLine(2)) {
			t.Errorf("prompt of a run with 2 bridged tools: %q", sys)
		}
	}
}

// ================= E. lifecycle and cancellation =================

// needProc skips a test that observes processes and sockets through Linux's /proc.
func needProc(t *testing.T) {
	t.Helper()
	if _, err := os.Stat("/proc/self/stat"); err != nil {
		t.Skip("reads /proc (Linux only)")
	}
}

func TestE2E_E_CancelKillsBridgedCallAndProcessGroup(t *testing.T) {
	needProc(t)
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `sleep 7311 & tn-tool call acme_slow '{}'; echo after`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := c.Run(ctx, "go", tk); done <- err }()
	select {
	case <-p.started:
	case <-time.After(15 * time.Second):
		t.Fatal("the bridged tool never started")
	}
	if len(procsWith("sleep 7311")) == 0 {
		t.Error("expected the background sleep to be running before cancel")
	}
	t0 := time.Now()
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatalf("Run did not return within 3s of cancel")
	}
	t.Logf("Run returned %v after cancel", time.Since(t0))
	deadline := time.Now().Add(2 * time.Second)
	for !p.cancelled.Load() && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if !p.cancelled.Load() {
		t.Error("the in-flight bridged tool's context was never cancelled")
	}
	waitNoProcs(t, "sleep 7311", 3*time.Second)
	waitNoProcs(t, e.tmp, 3*time.Second)
}

func TestE2E_E_CloseDuringInFlightCallIsPromptIdempotentAndRemovesBridge(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	a, err := freehand.New(freehand.Options{AcknowledgeTrusted: true, Dir: e.work, Hooks: &tn.Hooks{}})
	if err != nil {
		t.Fatal(err)
	}
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(bash("c1", `tn-tool call acme_slow '{}'; echo " rc=$?"`))
		}
		return fsay("fin")
	})
	c := l.client(nil).WithHarness(a)
	done := make(chan tn.RunResult, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		r, _ := c.Run(ctx, "go", tk)
		done <- r
	}()
	select {
	case <-p.started:
	case <-time.After(15 * time.Second):
		t.Fatal("the bridged tool never started")
	}
	dir := a.BridgeDir()
	if dir == "" {
		t.Fatal("BridgeDir empty while a run with bridged tools is active")
	}
	if _, err := os.Stat(dir); err != nil {
		t.Fatalf("bridge dir missing during run: %v", err)
	}
	t0 := time.Now()
	if err := c.Close(); err != nil {
		t.Errorf("Close: %v", err)
	}
	if d := time.Since(t0); d > 3*time.Second {
		t.Errorf("Close took %v with a call in flight", d)
	}
	if err := c.Close(); err != nil {
		t.Errorf("second Close: %v", err)
	}
	if err := a.Close(); err != nil {
		t.Errorf("adapter Close after client Close: %v", err)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Errorf("bridge dir %s still exists after Close (err=%v)", dir, err)
	}
	if a.BridgeDir() != "" {
		t.Error("BridgeDir not empty after Close")
	}
	if !p.cancelled.Load() {
		// the cancellation is asynchronous; give it a moment
		time.Sleep(300 * time.Millisecond)
		if !p.cancelled.Load() {
			t.Error("Close did not cancel the in-flight bridged call")
		}
	}
	select {
	case res := <-done:
		if got := res.Text; got != "fin" && got != "" {
			t.Errorf("unexpected final text %q", got)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the run never returned after Close")
	}
	waitNoProcs(t, e.tmp, 3*time.Second)
}

func TestE2E_E_TenRunsLeaveNoGoroutinesDirsOrProcesses(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	for i := 0; i < 10; i++ {
		i := i
		if i%3 == 0 { // some runs are cancelled mid-call
			pp := newKProbe()
			ptk := buildKit(t, pp)
			l := newLLM(t, func(r *wreq) wstep {
				if r.nTool() == 0 {
					return do(bash("c1", `sleep 7312 & tn-tool call acme_slow '{}'`))
				}
				return fsay("fin")
			})
			c := attach(t, e, l.client(nil), freehand.Options{})
			ctx, cancel := context.WithCancel(context.Background())
			done := make(chan struct{})
			go func() { _, _ = c.Run(ctx, "go", ptk); close(done) }()
			select {
			case <-pp.started:
			case <-time.After(15 * time.Second):
				t.Fatal("slow tool never started")
			}
			cancel()
			<-done
			_ = c.Close()
			continue
		}
		l := newLLM(t, func(r *wreq) wstep {
			if r.nTool() == 0 {
				return do(bash("c1", `tn-tool call files_echo '{"text":"x"}'; echo " ok"`))
			}
			return fsay("fin")
		})
		c := attach(t, e, l.client(nil), freehand.Options{})
		if res := runTask(t, c, tk, "go"); res.Status != "done" {
			t.Fatalf("run %d status %q", i, res.Status)
		}
		_ = c.Close()
	}
	http.DefaultTransport.(*http.Transport).CloseIdleConnections()
	waitNoProcs(t, "sleep 7312", 3*time.Second)
	waitNoProcs(t, e.tmp, 3*time.Second)
	deadline := time.Now().Add(5 * time.Second)
	var leaked string
	for {
		buf := make([]byte, 1<<20)
		buf = buf[:runtime.Stack(buf, true)]
		leaked = ""
		for _, g := range strings.Split(string(buf), "\n\n") {
			if strings.Contains(g, "harness/freehand.(*bridge)") || strings.Contains(g, "harness/freehand.writeReply") {
				leaked += g + "\n\n"
			}
		}
		if leaked == "" || time.Now().After(deadline) {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if leaked != "" {
		t.Errorf("freehand bridge goroutines leaked after 10 runs:\n%s", leaked)
	}
}

func TestE2E_E_TimeoutKillsRunawayCommandAndAppendsExitNote(t *testing.T) {
	e := newEnv(t)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bashT("c1", `sleep 7313 & echo started; sleep 30; echo late`, 1))
		case 1:
			return do(bash("c2", `echo fine; exit 3`))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{})
	t0 := time.Now()
	res := runTask(t, c, tk, "go")
	if d := time.Since(t0); d > 8*time.Second {
		t.Errorf("a 1 s timeout took %v", d)
	}
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	last := l.Reqs()[2]
	if got := last.rawOut("c1"); got != "started\n\n[killed after 1s timeout]" {
		t.Errorf("timed-out command result %q", got)
	}
	if got := last.rawOut("c2"); !regexp.MustCompile(`^fine\n\n\[exit 3, \d+\.\ds\]$`).MatchString(got) {
		t.Errorf("non-zero exit tail line %q", got)
	}
	waitNoProcs(t, "sleep 7313", 3*time.Second)
}

// ================= F. KeepTools and legacy =================

func TestE2E_F_KeepToolsKeepsEverythingAndAddsBashAndHistory(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(direct("c1", "files_echo", map[string]any{"text": "native call"}))
		case 1:
			return do(bash("c2", `command -v tn-tool >/dev/null && echo bridge || echo nobridge`))
		}
		return fsay("fin")
	})
	var a *freehand.Adapter
	a, err := freehand.New(freehand.Options{AcknowledgeTrusted: true, KeepTools: true, Dir: e.work, Hooks: &tn.Hooks{}})
	if err != nil {
		t.Fatal(err)
	}
	c := l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST" }).WithHarness(a)
	defer c.Close()
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	reqs := l.Reqs()
	want := map[string]bool{"history": true}
	for _, x := range tk.Tools() {
		want[x.Name] = true
	}
	for i, r := range reqs {
		got := map[string]bool{}
		for _, n := range r.Tools {
			if got[n] {
				t.Errorf("request %d lists %q twice", i+1, n)
			}
			got[n] = true
		}
		if len(got) != len(want) {
			t.Errorf("request %d: %d tools, want %d (every host tool + history)", i+1, len(got), len(want))
		}
		for n := range want {
			if !got[n] {
				t.Errorf("request %d misses tool %q under KeepTools", i+1, n)
			}
		}
	}
	sys := reqs[0].system()
	if !strings.HasPrefix(sys, "HOST\n\n") || !strings.Contains(sys, "You also have bash") || strings.Contains(sys, specOneTool) {
		t.Errorf("KeepTools prompt should be host + the adapter prompt (0.32), got %q", sys)
	}
	if !strings.Contains(sys, tk.SkillsPrompt()) {
		t.Errorf("KeepTools sends the core skills catalog as without a harness: %q", sys)
	}
	if strings.Contains(sys, "tn-tool") {
		t.Errorf("KeepTools must not advertise tn-tool: %q", sys)
	}
	if got := reqs[1].out("c1"); got != "native call" {
		t.Errorf("native host tool call under KeepTools: %q", got)
	}
	if got := reqs[2].out("c2"); got != "nobridge\n" {
		t.Errorf("KeepTools must have no tn-tool bridge: %q", got)
	}
	if a.BridgeDir() != "" {
		t.Error("KeepTools created a bridge dir")
	}
}

func TestE2E_F_HideOtherBuiltinsUnderKeepToolsDropsBuiltinsOnly(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	l := newLLM(t, func(r *wreq) wstep { return fsay("fin") })
	c := attach(t, e, l.client(nil), freehand.Options{KeepTools: true, HideOtherBuiltins: true})
	runTask(t, c, tk, "go")
	got := map[string]bool{}
	for _, n := range l.Reqs()[0].Tools {
		got[n] = true
	}
	for _, d := range droppedBuiltins {
		if got[d] {
			t.Errorf("builtin %q survived HideOtherBuiltins", d)
		}
	}
	for _, n := range append(bridgedNames(tk), "bash", "history") {
		if !got[n] {
			t.Errorf("non-builtin %q was dropped by HideOtherBuiltins", n)
		}
	}
	if len(got) != len(bridgedNames(tk))+2 {
		t.Errorf("tools %v", l.Reqs()[0].Tools)
	}
}

func TestE2E_F_PlainClientWithoutHarnessIsUnchanged(t *testing.T) {
	newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	l := newLLM(t, func(r *wreq) wstep {
		if r.nTool() == 0 {
			return do(direct("c1", "skill", map[string]any{"name": "hello-world"}))
		}
		return fsay("fin")
	})
	c := l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST" })
	res := runTask(t, c, tk, "go")
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	reqs := l.Reqs()
	var names []string
	for _, x := range tk.Tools() {
		names = append(names, x.Name)
	}
	assertToolsAre(t, reqs, names...)
	for _, must := range []string{"read", "write", "edit", "skill", "bash", "files_echo"} {
		found := false
		for _, n := range reqs[0].Tools {
			found = found || n == must
		}
		if !found {
			t.Errorf("plain client lost tool %q", must)
		}
	}
	if sys := reqs[0].system(); sys != "HOST\n\n"+tk.SkillsPrompt() || !strings.Contains(sys, "## Available Skills") || strings.Contains(sys, "tn-tool") {
		t.Errorf("plain client system prompt changed: %q", sys)
	}
}

func TestE2E_F_DeprecatedStandaloneClientRunsAndHistoryAcceptsDropAndPrune(t *testing.T) {
	newEnv(t)
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", "echo one"))
		case 1:
			return do(bash("c2", "echo two"))
		case 2:
			return do(direct("c3", "history", map[string]any{"drop": []string{"c1"}}))
		case 3:
			return do(bash("c4", "echo three"))
		case 4:
			return do(direct("c5", "history", map[string]any{"prune": true}))
		case 5:
			return do(bash("c6", "echo four"))
		}
		return fsay("legacy ok")
	})
	c, err := freehand.NewClient(freehand.Options{AcknowledgeTrusted: true,
		Client: tn.ClientOptions{BaseURL: l.srv.URL, Style: tn.StyleOpenAI, Model: "m", APIKey: "YOUR_KEY_HERE", MaxTurns: 30}})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	res, err := c.Run(ctx, "go")
	if err != nil || res.Text != "legacy ok" || res.Status != "done" {
		t.Fatalf("res %+v err %v", res, err)
	}
	reqs := l.Reqs()
	assertToolsAre(t, reqs, "bash", "history") // the deprecated client keeps its history tool
	if got := reqs[0].system(); got != specWithHistory {
		t.Errorf("stand-alone client prompt on an empty toolkit: %q", got)
	}
	after3 := reqs[3] // first request after history{drop:[c1]}
	if after3.out("c1") != stubOf("c1") || after3.out("c2") != "two\n" {
		t.Errorf("drop: c1=%q c2=%q", after3.out("c1"), after3.out("c2"))
	}
	after5 := reqs[5] // first request after history{prune:true}
	for _, id := range []string{"c1", "c2", "c3", "c4"} {
		if after5.out(id) != stubOf(id) {
			t.Errorf("prune:true left %s = %q", id, after5.out(id))
		}
	}
	if strings.HasPrefix(after5.out("c5"), "[pruned") {
		t.Errorf("prune:true must keep the last two messages (the history call and its result): %q", after5.out("c5"))
	}
	assertPrefixStable(t, reqs)
}

func TestE2E_F_DefaultPruneBatchesNotImmediately(t *testing.T) {
	e := newEnv(t)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	l := newLLM(t, func(r *wreq) wstep {
		switch n := r.nTool(); {
		case n == 0:
			return do(bash("c1", "echo one"))
		case n == 1:
			return do(direct("c2", "history", map[string]any{"drop": []string{"c1"}}))
		case n < 9:
			return do(bash(fmt.Sprintf("c%d", n+1), "echo more"))
		}
		return fsay("fin")
	})
	c := attach(t, e, l.client(nil), freehand.Options{KeepHistoryTool: true}) // PruneEveryTurns default (4)
	runTask(t, c, tk, "go")
	reqs := l.Reqs()
	if reqs[2].out("c1") == stubOf("c1") {
		t.Error("history drop is applied in batches, not on the very next request")
	}
	stubbedAt := -1
	for i, r := range reqs {
		if r.out("c1") == stubOf("c1") {
			stubbedAt = i
			break
		}
	}
	if stubbedAt < 0 || stubbedAt > 2+4 {
		t.Errorf("drop never applied within a batch window (first stubbed request index %d of %d)", stubbedAt, len(reqs))
	}
	assertPrefixStable(t, reqs)
}

func TestE2E_F_NoCompactionByDefaultKeepHostCompactionOptsBackIn(t *testing.T) {
	e := newEnv(t)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{Builtins: false})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	for _, keep := range []bool{false, true} {
		var compacted atomic.Int32
		l := newLLM(t, func(r *wreq) wstep { return fsay("fin") })
		l.fail = func(r *wreq) (int, string) { // the first request overflows the context window
			if len(l.Reqs()) == 1 {
				return 400, `{"error":{"code":"context_length_exceeded","message":"maximum context length exceeded"}}`
			}
			return 0, ""
		}
		host := l.client(func(o *tn.ClientOptions) {
			o.SystemPrompt = "HOST"
			o.CompactOnOverflow = func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
				compacted.Add(1)
				return &tn.LLMOverride{Messages: ev.Messages[1:]}, nil
			}
		})
		c := attach(t, e, host, freehand.Options{KeepHostCompaction: keep})
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		res, err := c.Run(ctx, "go", tk)
		cancel()
		// SPEC §8D: the host's reactive overflow compaction stays as the last resort,
		// with or without KeepHostCompaction. Go has no threshold compaction, so
		// in Go KeepHostCompaction differs only in keeping stop recovery on.
		if err != nil || res.Text != "fin" || compacted.Load() != 1 {
			t.Errorf("keep=%v: err %v text %q compactions %d", keep, err, res.Text, compacted.Load())
		}
	}
}

// ================= G. security properties =================

func TestE2E_G_BridgeDirIsPrivateNoListenerNoNetworkTools(t *testing.T) {
	needProc(t)
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	// listeners are the listening TCP sockets THIS process holds (the host side
	// of the harness): /proc/net/tcp is system-wide, and under go test ./...
	// other packages' test servers come and go meanwhile.
	listeners := func() string {
		mine := map[string]bool{}
		fds, _ := os.ReadDir("/proc/self/fd")
		for _, fd := range fds {
			if l, err := os.Readlink("/proc/self/fd/" + fd.Name()); err == nil && strings.HasPrefix(l, "socket:[") {
				mine[strings.TrimSuffix(strings.TrimPrefix(l, "socket:["), "]")] = true
			}
		}
		var all []string
		for _, f := range []string{"/proc/net/tcp", "/proc/net/tcp6"} {
			b, _ := os.ReadFile(f)
			for _, ln := range strings.Split(string(b), "\n")[1:] {
				if fs := strings.Fields(ln); len(fs) > 9 && fs[3] == "0A" && mine[fs[9]] {
					all = append(all, f+" "+fs[1]+" "+fs[9])
				}
			}
		}
		sort.Strings(all)
		return strings.Join(all, "\n")
	}
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", `tn-tool call acme_nap & sleep 0.25; stat -c '%a %F %n' "$TOOLNEXUS_BRIDGE" "$TOOLNEXUS_BRIDGE"/*; wait; cat /proc/net/tcp /proc/net/tcp6 | awk '$4=="0A"{print FILENAME" "$2" "$10}' | sort`))
		case 1:
			return do(bash("c2", `cat "$TOOLNEXUS_BRIDGE/tn-tool"`))
		}
		return fsay("fin")
	})
	before := listeners() // after the test server is up: only the harness may add listeners
	c := attach(t, e, l.client(nil), freehand.Options{})
	runTask(t, c, tk, "go")
	reqs := l.Reqs()
	out1 := reqs[1].out("c1")
	sawDir, sawReply := false, false
	for _, ln := range strings.Split(out1, "\n") {
		f := strings.Fields(ln)
		if len(f) < 3 || len(f[0]) != 3 || f[0][0] < '0' || f[0][0] > '7' {
			continue
		}
		mode, _ := strconv.ParseUint(f[0], 8, 32)
		if mode&0o077 != 0 {
			t.Errorf("bridge entry accessible to group/other: %q", ln)
		}
		if strings.HasSuffix(f[len(f)-1], "toolnexus-freehand-") || strings.Contains(ln, "directory") {
			sawDir = true
			if f[0] != "700" {
				t.Errorf("bridge dir mode %s, want 700: %q", f[0], ln)
			}
		}
		if strings.Contains(ln, "/r.") {
			sawReply = true
			if !strings.Contains(ln, "fifo") {
				t.Errorf("reply endpoint is not a FIFO: %q", ln)
			}
		}
	}
	if !sawDir {
		t.Errorf("did not observe the bridge dir mode: %q", out1)
	}
	if !sawReply {
		t.Logf("note: the in-flight reply FIFO was not observed (timing): %q", out1)
	}
	// no new listening TCP socket opened while the bridge is active
	after := listeners()
	for _, ln := range strings.Split(after, "\n") {
		if ln != "" && !strings.Contains(before, ln) {
			t.Errorf("a new listening TCP socket appeared during a bridged run: %q", ln)
		}
	}
	script := reqs[2].out("c2")
	if !strings.HasPrefix(script, "#!/bin/sh") {
		t.Errorf("tn-tool is not a POSIX sh script: %.40q", script)
	}
	if re := regexp.MustCompile(`(^|[^A-Za-z0-9_-])(nc|ncat|curl|wget|socat|python3?|perl|ruby|node)([^A-Za-z0-9_-]|$)|/dev/tcp|/dev/udp`); re.MatchString(script) {
		t.Errorf("tn-tool script uses a network or interpreter tool: %q", re.FindString(script))
	}
}

func TestE2E_G_TmpdirWithSpacesAndDoubleSlashes(t *testing.T) {
	base := t.TempDir()
	for name, mk := range map[string]func() string{
		"spaces":       func() string { return filepath.Join(base, "my tmp dir", "with  spaces") },
		"double_slash": func() string { return base + "//dbl//slash//" },
		"quote_chars":  func() string { return filepath.Join(base, "it's a \"tmp\" $dir") },
	} {
		t.Run(name, func(t *testing.T) {
			dir := mk()
			if err := os.MkdirAll(dir, 0o755); err != nil {
				t.Fatal(err)
			}
			t.Setenv("TMPDIR", dir)
			work := t.TempDir()
			p := newKProbe()
			tk := buildKit(t, p)
			l := newLLM(t, func(r *wreq) wstep {
				if r.nTool() == 0 {
					return do(bash("c1", `tn-tool call acme_sum '{"a":20,"b":22}'; echo " rc=$?"; tn-tool list | head -1`))
				}
				return fsay("fin")
			})
			host := l.client(nil)
			c, err := freehand.Attach(host, freehand.Options{AcknowledgeTrusted: true, Dir: work})
			if err != nil {
				t.Fatal(err)
			}
			res := runTask(t, c, tk, "go")
			if res.Status != "done" {
				t.Fatalf("status %q", res.Status)
			}
			got := l.Reqs()[1].out("c1")
			if !strings.HasPrefix(got, "42 rc=0\n") || !strings.Contains(got, "acme_big - ") {
				t.Errorf("TMPDIR=%q: tn-tool did not work: %q", dir, got)
			}
			_ = c.Close()
			if left, _ := filepath.Glob(filepath.Join(dir, "toolnexus-freehand-*")); len(left) > 0 {
				t.Errorf("bridge dir leaked: %v", left)
			}
		})
	}
}

// ================= H. request-size claim =================

func TestE2E_H_RequestBytesAgainstPlainAndKeepTools(t *testing.T) {
	task := func(mode string) func(*wreq) wstep {
		return func(r *wreq) wstep {
			switch r.nTool() {
			case 0:
				if mode == "freehand" {
					return do(bash("c1", `tn-tool call skill '{"name":"hello-world"}'`))
				}
				return do(direct("c1", "skill", map[string]any{"name": "hello-world"}))
			case 1:
				if mode == "freehand" {
					return do(bash("c2", `tn-tool call files_read_file '{"path":"a.txt"}'`))
				}
				return do(direct("c2", "files_read_file", map[string]any{"path": "a.txt"}))
			case 2:
				if mode == "freehand" {
					return do(bash("c3", `tn-tool call files_read_file '{"path":"b.txt"}'`))
				}
				return do(direct("c3", "files_read_file", map[string]any{"path": "b.txt"}))
			}
			return fsay("fin")
		}
	}
	measure := func(mode string, o *freehand.Options) (total int, tools int, n int) {
		e := newEnv(t)
		p := newKProbe()
		tk := buildKit(t, p)
		// a realistic MCP surface: a dozen more server tools with real descriptions and schemas
		for i := 0; i < 12; i++ {
			tk.Register(tn.Tool{Name: fmt.Sprintf("srv_tool_%02d", i), Source: tn.SourceMCP,
				Description: "Query the upstream service for records matching a filter; returns JSON rows with the requested fields, paginated by cursor.",
				InputSchema: tn.JSONSchema{"type": "object", "required": []string{"query"}, "properties": map[string]any{
					"query":  map[string]any{"type": "string", "description": "Filter expression"},
					"limit":  map[string]any{"type": "number", "description": "Max rows"},
					"cursor": map[string]any{"type": "string", "description": "Pagination cursor"}}},
				Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { return tn.ToolResult{Output: "[]"}, nil }})
		}
		l := newLLM(t, task(mode))
		c := l.client(func(co *tn.ClientOptions) { co.SystemPrompt = "You are a helpful agent." })
		if o != nil {
			c = attach(t, e, c, *o)
		}
		res := runTask(t, c, tk, "read both files and summarise")
		if res.Status != "done" {
			t.Fatalf("%s: status %q", mode, res.Status)
		}
		for _, r := range l.Reqs() {
			tools += len(r.ToolsRaw)
		}
		return l.TotalBytes(), tools, len(l.Reqs())
	}
	fh, fhTools, n1 := measure("freehand", &freehand.Options{})
	plain, plainTools, n2 := measure("direct", nil)
	keep, keepTools, n3 := measure("direct", &freehand.Options{KeepTools: true})
	t.Logf("request bytes over %d/%d/%d turns: freehand=%d (tools %d), plain=%d (tools %d), KeepTools=%d (tools %d); ratios %.2f and %.2f",
		n1, n2, n3, fh, fhTools, plain, plainTools, keep, keepTools, float64(fh)/float64(plain), float64(fh)/float64(keep))
	if n1 != n2 || n2 != n3 {
		t.Errorf("the scripted task took different turn counts: %d %d %d", n1, n2, n3)
	}
	if float64(fh) >= 0.4*float64(plain) {
		t.Errorf("freehand request bytes %d are not < 40%% of the plain client's %d", fh, plain)
	}
	if float64(fh) >= 0.4*float64(keep) {
		t.Errorf("freehand request bytes %d are not < 40%% of KeepTools' %d", fh, keep)
	}
}

// ================= Stream =================

func TestE2E_Stream_FreehandOverSSE(t *testing.T) {
	e := newEnv(t)
	p := newKProbe()
	tk := buildKit(t, p)
	l := newLLM(t, func(r *wreq) wstep {
		switch r.nTool() {
		case 0:
			return do(bash("c1", "tn-tool call files_echo "+sq(jargs(map[string]any{"text": tricky}))))
		}
		return fsay("streamed answer with several words")
	})
	c := attach(t, e, l.client(func(o *tn.ClientOptions) { o.SystemPrompt = "HOST" }), freehand.Options{})
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	ch, err := c.Stream(ctx, "go", tk)
	if err != nil {
		t.Fatal(err)
	}
	var text strings.Builder
	var toolCalls, toolResults []tn.StreamEvent
	var done *tn.RunResult
	for ev := range ch {
		switch ev.Type {
		case "text":
			text.WriteString(ev.Delta)
		case "tool_call":
			toolCalls = append(toolCalls, ev)
		case "tool_result":
			toolResults = append(toolResults, ev)
		case "error":
			t.Fatalf("stream error: %v", ev.Err)
		case "done":
			done = ev.Result
		}
	}
	if done == nil || done.Status != "done" {
		t.Fatalf("no done event / status: %+v", done)
	}
	if text.String() != "streamed answer with several words" || done.Text != text.String() {
		t.Errorf("streamed text %q / final %q", text.String(), done.Text)
	}
	if len(toolCalls) != 1 || toolCalls[0].Name != "bash" || toolCalls[0].ID != "c1" {
		t.Errorf("tool_call events: %+v", toolCalls)
	}
	if len(toolResults) != 1 || stripTail(toolResults[0].Output) != tricky || toolResults[0].IsError {
		t.Errorf("tool_result events: %+v", toolResults)
	}
	assertToolsAre(t, l.Reqs(), "bash")
	if sys := l.Reqs()[0].system(); sys != expectedSystem("HOST", tk) {
		t.Errorf("streamed run system prompt: %q", sys)
	}
}

// ================= live model (opt-in) =================

// TestE2E_Live runs a tiny real task through freehand against OpenRouter. It never
// runs in the hermetic suite: it needs TOOLNEXUS_LIVE=1 and OPENROUTER_API_KEY (read
// from the environment at the point of use, never logged).
func TestE2E_Live_FreehandRealModel(t *testing.T) {
	key := os.Getenv("OPENROUTER_API_KEY")
	if key == "" || os.Getenv("TOOLNEXUS_LIVE") != "1" {
		t.Skip("set TOOLNEXUS_LIVE=1 and OPENROUTER_API_KEY to run the live freehand scenario")
	}
	model := os.Getenv("OPENROUTER_MODEL")
	if model == "" {
		model = "openai/gpt-4o-mini"
	}
	e := newEnv(t)
	tk, err := tn.CreateToolkit(context.Background(), tn.Options{SkillsDir: []string{examplesSkills(t)}})
	if err != nil {
		t.Fatal(err)
	}
	defer tk.Close()
	host := tn.CreateClient(tn.ClientOptions{BaseURL: "https://openrouter.ai/api/v1", Style: tn.StyleOpenAI, Model: model, APIKey: key, Retries: 2, MaxTurns: 12})
	c := attach(t, e, host, freehand.Options{})
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	res, err := c.Run(ctx, "Using the shell, create a file hello.txt containing the word hi. Then read the hello-world skill and tell me the first line of its body.", tk)
	if err != nil {
		t.Fatal(err)
	}
	if res.Status != "done" {
		t.Fatalf("status %q", res.Status)
	}
	if b, err := os.ReadFile(filepath.Join(e.work, "hello.txt")); err != nil || !strings.Contains(strings.ToLower(string(b)), "hi") {
		t.Errorf("hello.txt: %q %v", b, err)
	}
	if !strings.Contains(strings.ToLower(res.Text), "hello world") {
		t.Errorf("answer does not mention the skill's first line: %q", res.Text)
	}
	t.Logf("live answer: %s (%d tool calls, %d turns)", res.Text, res.ToolCallCount, res.Turns)
}

// harnessbench: a measured, hermetic comparison of the three harness styles
// (standard tools, freehand, codemode) against an in-process mock OpenAI-compatible
// server. No network, no real key, no real model.
//
// What it measures: the bytes of every request the client sends (split into system
// prompt, tool definitions and messages), the number of requests (turns) and the
// cumulative bytes, for a SCRIPTED trajectory per variant. The trajectories are
// written in this file and are the "model" here: they show the cost of the
// mechanics (prefix size, transcript growth, pruning, fan-out), not how well any
// real model would behave. See docs/benchmarks/harness-styles/README.md.
//
//	go run ./examples/harnessbench -out ../docs/benchmarks/harness-styles   (needs node or bun on PATH)
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"

	toolnexus "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

const hostPrompt = "You are a careful assistant for an engineering team. Answer briefly."

// ---- mock model ------------------------------------------------------------

type call struct{ name, args string }
type reply struct {
	text  string
	calls []call
}
type msgs = []map[string]any

// plan is the scripted "model": given the request number (1-based) and the
// transcript the client sent, it returns the reply.
type plan func(n int, m msgs) reply

// ReqStat is one request as the server received it.
type ReqStat struct {
	N             int      `json:"n"`
	BodyBytes     int      `json:"bodyBytes"`
	SystemBytes   int      `json:"systemBytes"`
	ToolsBytes    int      `json:"toolsBytes"`
	MessagesBytes int      `json:"messagesBytes"`
	NumTools      int      `json:"numTools"`
	ToolNames     []string `json:"toolNames"`
	Tokens        int      `json:"tokens,omitempty"`
}

type mock struct {
	mu     sync.Mutex
	plan   plan
	reqs   []ReqStat
	bodies [][]byte
}

func (s *mock) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	defer func() {
		if e := recover(); e != nil {
			log.Fatalf("scripted plan panicked: %v", e)
		}
	}()
	raw, _ := io.ReadAll(r.Body)
	var env struct {
		Messages json.RawMessage `json:"messages"`
		Tools    json.RawMessage `json:"tools"`
	}
	_ = json.Unmarshal(raw, &env)
	var m msgs
	_ = json.Unmarshal(env.Messages, &m)
	var tools []struct {
		Function struct {
			Name string `json:"name"`
		} `json:"function"`
	}
	_ = json.Unmarshal(env.Tools, &tools)
	st := ReqStat{BodyBytes: len(raw), ToolsBytes: len(env.Tools), MessagesBytes: len(env.Messages), NumTools: len(tools)}
	if len(env.Tools) == 0 || string(env.Tools) == "null" {
		st.ToolsBytes = 0
	}
	for _, t := range tools {
		st.ToolNames = append(st.ToolNames, t.Function.Name)
	}
	for _, x := range m {
		if x["role"] == "system" {
			c, _ := x["content"].(string)
			st.SystemBytes = len(c)
			break
		}
	}
	s.mu.Lock()
	st.N = len(s.reqs) + 1
	s.reqs = append(s.reqs, st)
	s.bodies = append(s.bodies, raw)
	rep := s.plan(st.N, m)
	s.mu.Unlock()

	msg := map[string]any{"role": "assistant", "content": rep.text}
	finish := "stop"
	if len(rep.calls) > 0 {
		var tcs []any
		for i, c := range rep.calls {
			tcs = append(tcs, map[string]any{"id": fmt.Sprintf("call_%d_%d", st.N, i+1), "type": "function",
				"function": map[string]any{"name": c.name, "arguments": c.args}})
		}
		msg["tool_calls"] = tcs
		finish = "tool_calls"
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"id": "mock", "object": "chat.completion", "model": "mock",
		"choices": []any{map[string]any{"index": 0, "message": msg, "finish_reason": finish}}})
}

// toolResults lists the tool messages of the transcript in order.
func toolResults(m msgs) []map[string]any {
	var out []map[string]any
	for _, x := range m {
		if x["role"] == "tool" {
			out = append(out, x)
		}
	}
	return out
}

// shq single-quotes s for a POSIX shell.
func shq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

func lastResult(m msgs) string {
	r := toolResults(m)
	if len(r) == 0 {
		return ""
	}
	s, _ := r[len(r)-1]["content"].(string)
	return s
}

// ---- results ---------------------------------------------------------------

type Variant struct {
	ID       string    `json:"id"`
	Label    string    `json:"label"`
	Style    string    `json:"style"`
	Note     string    `json:"note,omitempty"`
	Requests []ReqStat `json:"requests"`
	// Totals over the run.
	NumRequests int    `json:"numRequests"`
	TotalBytes  int    `json:"totalBytes"`
	MaxBytes    int    `json:"maxBytes"`
	LastBytes   int    `json:"lastBytes"`
	FinalText   string `json:"finalText"`
	Verified    bool   `json:"verified"`
	Status      string `json:"status"`
}

type Scenario struct {
	ID       string    `json:"id"`
	Title    string    `json:"title"`
	Variants []Variant `json:"variants"`
}

type Results struct {
	Go        string     `json:"go"`
	OS        string     `json:"os"`
	Arch      string     `json:"arch"`
	Node      string     `json:"node"`
	Bun       string     `json:"bun"`
	Scenarios []Scenario `json:"scenarios"`
}

var bodiesDir string

// run drives one variant: builds the toolkit and client for the style, runs the
// prompt against the scripted model and records every request.
type styleKind int

const (
	stStandard styleKind = iota
	stFreehand
	stCodemode
)

type spec struct {
	id, label, note string
	style           styleKind
	fh              freehand.Options
	tk              func() *toolnexus.Toolkit
	plan            plan
	prompt          string
	verify          func(final string, m *mock) bool
}

func runVariant(sc string, sp spec) Variant {
	srv := &mock{plan: sp.plan}
	hs := httptest.NewServer(srv)
	defer hs.Close()
	tk := sp.tk()
	defer tk.Close()
	co := toolnexus.ClientOptions{BaseURL: hs.URL, Style: toolnexus.StyleOpenAI, Model: "mock", APIKey: "YOUR_KEY_HERE",
		SystemPrompt: hostPrompt, MaxTurns: 100}
	client := toolnexus.CreateClient(co)
	styleName := "standard"
	switch sp.style {
	case stFreehand:
		styleName = "freehand"
		sp.fh.AcknowledgeTrusted = true
		c, err := freehand.Attach(client, sp.fh)
		if err != nil {
			log.Fatal(err)
		}
		client = c
	case stCodemode:
		styleName = "codemode"
		h, err := codemode.New(codemode.Options{Runtime: "auto", Tools: tk, AcknowledgeTrusted: true})
		if err != nil {
			log.Fatal(err)
		}
		client = client.WithHarness(h)
	}
	defer client.Close()
	res, err := client.Run(context.Background(), sp.prompt, tk)
	if err != nil {
		log.Fatalf("%s/%s: %v", sc, sp.id, err)
	}
	v := Variant{ID: sp.id, Label: sp.label, Style: styleName, Note: sp.note, Requests: srv.reqs, NumRequests: len(srv.reqs),
		FinalText: res.Text, Status: res.Status}
	for i, r := range srv.reqs {
		v.TotalBytes += r.BodyBytes
		if r.BodyBytes > v.MaxBytes {
			v.MaxBytes = r.BodyBytes
		}
		v.LastBytes = r.BodyBytes
		if bodiesDir != "" {
			dir := filepath.Join(bodiesDir, sc, sp.id)
			_ = os.MkdirAll(dir, 0o755)
			_ = os.WriteFile(filepath.Join(dir, fmt.Sprintf("req-%02d.json", i+1)), srv.bodies[i], 0o644)
		}
	}
	v.Verified = res.Status == "done" && sp.verify(res.Text, srv)
	if !v.Verified {
		log.Printf("WARNING: %s/%s not verified (status %s, final %q)", sc, sp.id, res.Status, res.Text)
	}
	return v
}

// ---- toolkits --------------------------------------------------------------

// dummyTools builds n realistic custom tools (a one-line description, three
// parameters), the kind a team registers for internal services.
func dummyTools(n int) []toolnexus.Tool {
	var ts []toolnexus.Tool
	for i := 0; i < n; i++ {
		schema := toolnexus.JSONSchema{"type": "object", "required": []string{"id"}, "properties": map[string]any{
			"id":      map[string]any{"type": "string", "description": "Record id to look up"},
			"fields":  map[string]any{"type": "array", "items": map[string]any{"type": "string"}, "description": "Optional list of fields to return"},
			"verbose": map[string]any{"type": "boolean", "description": "Return the long form"},
		}}
		name := fmt.Sprintf("svc_%02d_lookup", i)
		ts = append(ts, toolnexus.NativeTool(name, fmt.Sprintf("Look up one record by id in internal service %02d and return it as JSON.", i), schema,
			func(context.Context, map[string]any) (string, error) { return "{}", nil }))
	}
	return ts
}

func mustTk(opts toolnexus.Options) *toolnexus.Toolkit {
	tk, err := toolnexus.CreateToolkit(context.Background(), opts)
	if err != nil {
		log.Fatal(err)
	}
	return tk
}

func dummyTk(n int, builtins bool, dir string) func() *toolnexus.Toolkit {
	return func() *toolnexus.Toolkit {
		o := toolnexus.Options{ExtraTools: dummyTools(n)}
		if builtins {
			o.Builtins = toolnexus.BuiltinsConfig{BaseDir: dir}
		} else {
			o.Builtins = false
		}
		return mustTk(o)
	}
}

// ---- scenario 1: fixed prefix cost ----------------------------------------

func scenarioPrefix(dir string) Scenario {
	sc := Scenario{ID: "prefix", Title: "S1 Fixed cost of the first request (no tool is ever called)"}
	final := func(int, msgs) reply { return reply{text: "ok"} }
	ok := func(f string, _ *mock) bool { return f == "ok" }
	type cfg struct {
		name     string
		n        int
		builtins bool
	}
	for _, c := range []cfg{{"builtins-only", 0, true}, {"10-custom", 10, false}, {"30-custom", 30, false}, {"10-custom+builtins", 10, true}, {"30-custom+builtins", 30, true}} {
		mk := dummyTk(c.n, c.builtins, dir)
		for _, s := range []spec{
			{id: c.name + "/standard", label: c.name + " standard", style: stStandard},
			{id: c.name + "/freehand", label: c.name + " freehand (default)", style: stFreehand},
			{id: c.name + "/freehand-hide", label: c.name + " freehand (HideOtherBuiltins)", style: stFreehand, fh: freehand.Options{HideOtherBuiltins: true}},
			{id: c.name + "/codemode", label: c.name + " codemode", style: stCodemode},
		} {
			s.tk, s.plan, s.prompt, s.verify = mk, final, "hello", ok
			sc.Variants = append(sc.Variants, runVariant(sc.ID, s))
		}
	}
	return sc
}

// ---- scenario 2: fan-out ----------------------------------------------------

func ticket(id int) string {
	st := []string{"open", "closed", "blocked", "open", "in_review"}[(id*7+3)%5]
	body := strings.Repeat(fmt.Sprintf("Customer %03d reports intermittent failures in checkout step %d; see runbook section %d. ", id%97, id%5+1, id%9+1), 3)
	b, _ := json.Marshal(map[string]any{"id": fmt.Sprintf("T-%04d", id), "status": st, "priority": fmt.Sprintf("p%d", id%4), "assignee": fmt.Sprintf("user%02d", id%13),
		"title": fmt.Sprintf("Checkout failure %d", id), "body": strings.TrimSpace(body)})
	return string(b)
}

func ticketTool() toolnexus.Tool {
	schema := toolnexus.JSONSchema{"type": "object", "required": []string{"id"}, "properties": map[string]any{
		"id": map[string]any{"type": "string", "description": "Ticket id such as T-0007"}}}
	return toolnexus.NativeTool("get_ticket", "Fetch one support ticket by id and return it as JSON.", schema,
		func(_ context.Context, a map[string]any) (string, error) {
			s, _ := a["id"].(string)
			n, err := strconv.Atoi(strings.TrimPrefix(s, "T-"))
			if err != nil {
				return "", fmt.Errorf("bad id %q", s)
			}
			return ticket(n), nil
		})
}

func ticketTk() *toolnexus.Toolkit {
	return mustTk(toolnexus.Options{Builtins: false, ExtraTools: []toolnexus.Tool{ticketTool()}})
}

func statusCounts(n int) map[string]int {
	m := map[string]int{}
	for i := 0; i < n; i++ {
		var t struct{ Status string }
		_ = json.Unmarshal([]byte(ticket(i)), &t)
		m[t.Status]++
	}
	return m
}

func sameCounts(got string, want map[string]int) bool {
	var g map[string]int
	if json.Unmarshal([]byte(strings.TrimPrefix(got, "counts: ")), &g) != nil || len(g) != len(want) {
		return false
	}
	for k, v := range want {
		if g[k] != v {
			return false
		}
	}
	return true
}

func tallyFromResults(m msgs) string {
	c := map[string]int{}
	for _, r := range toolResults(m) {
		s, _ := r["content"].(string)
		var t struct{ Status string }
		if json.Unmarshal([]byte(s), &t) == nil {
			c[t.Status]++
		}
	}
	b, _ := json.Marshal(c)
	return "counts: " + string(b)
}

func scenarioFanout(n int) Scenario {
	sc := Scenario{ID: fmt.Sprintf("fanout-%d", n), Title: fmt.Sprintf("S2 Fan-out: fetch %d independent tickets and count them by status", n)}
	prompt := fmt.Sprintf("Fetch tickets T-0000 to T-%04d and tell me how many are in each status.", n-1)
	want := statusCounts(n)
	verify := func(f string, _ *mock) bool { return sameCounts(f, want) }
	parallel := func(k int, m msgs) reply {
		if k == 1 {
			var cs []call
			for i := 0; i < n; i++ {
				cs = append(cs, call{"get_ticket", fmt.Sprintf(`{"id":"T-%04d"}`, i)})
			}
			return reply{calls: cs}
		}
		return reply{text: tallyFromResults(m)}
	}
	sequential := func(k int, m msgs) reply {
		if k <= n {
			return reply{calls: []call{{"get_ticket", fmt.Sprintf(`{"id":"T-%04d"}`, k-1)}}}
		}
		return reply{text: tallyFromResults(m)}
	}
	script := fmt.Sprintf(`const ids = Array.from({length: %d}, (_, i) => "T-" + String(i).padStart(4, "0"));
const rows = (await Promise.all(ids.map(id => ops.get_ticket({id})))).map(JSON.parse);
const by = {};
for (const r of rows) by[r.status] = (by[r.status] || 0) + 1;
print(JSON.stringify(by));`, n)
	args, _ := json.Marshal(map[string]any{"code": script})
	code := func(k int, m msgs) reply {
		if k == 1 {
			return reply{calls: []call{{"REPL", string(args)}}}
		}
		return reply{text: "counts: " + lastResult(m)}
	}
	loopCmd := fmt.Sprintf(`for i in $(seq 0 %d); do tn-tool call get_ticket "{\"id\":\"T-$(printf %%04d $i)\"}"; echo; done`, n-1)
	loopArgs, _ := json.Marshal(map[string]any{"command": loopCmd})
	bashLoop := func(k int, m msgs) reply {
		if k == 1 {
			return reply{calls: []call{{"bash", string(loopArgs)}}}
		}
		c := map[string]int{}
		for _, line := range strings.Split(lastResult(m), "\n") {
			var t struct{ Status string }
			if json.Unmarshal([]byte(line), &t) == nil && t.Status != "" {
				c[t.Status]++
			}
		}
		b, _ := json.Marshal(c)
		return reply{text: "counts: " + string(b)}
	}
	for _, s := range []spec{
		{id: "standard-parallel", label: "standard, all calls in one turn", style: stStandard, plan: parallel},
		{id: "standard-sequential", label: "standard, one call per turn", style: stStandard, plan: sequential,
			note: "worst case for standard tools: the model does not batch independent calls"},
		{id: "freehand-keeptools-parallel", label: "freehand KeepTools (0.32 surface), same plan as standard-parallel", style: stFreehand, fh: freehand.Options{KeepTools: true}, plan: parallel,
			note: "KeepTools keeps every tool beside bash and history, so get_ticket is still a normal tool"},
		{id: "freehand-bash-loop", label: "freehand (default), one bash loop over tn-tool call", style: stFreehand, plan: bashLoop,
			note: "the default sends only bash; get_ticket is reached through tn-tool"},
		{id: "codemode", label: "codemode, one REPL script with Promise.all", style: stCodemode, plan: code},
	} {
		s.tk, s.prompt, s.verify = ticketTk, prompt, verify
		sc.Variants = append(sc.Variants, runVariant(sc.ID, s))
	}
	return sc
}

// ---- scenario 3: dependent chain with large intermediate output -------------

const chunks = 8

func chunkText(k int) string {
	var b strings.Builder
	next := "none"
	if k+1 < chunks {
		next = fmt.Sprintf("data/chunk_%d.txt", k+1)
	}
	fmt.Fprintf(&b, "next: %s\n", next)
	seed := uint32(k*7919 + 17)
	for i := 0; i < 90; i++ {
		seed = seed*1664525 + 1013904223
		fmt.Fprintf(&b, "2026-12-01T10:%02d:%02d level=INFO svc=orders req=%05d lat_ms=%d msg=ok\n", k*7%60, i%60, seed%99999, 20+seed%400)
	}
	if k == chunks-1 {
		b.WriteString("final-code: ZX-4471\n")
	}
	return b.String()
}

func writeChunks(dir string) {
	_ = os.MkdirAll(filepath.Join(dir, "data"), 0o755)
	for k := 0; k < chunks; k++ {
		if err := os.WriteFile(filepath.Join(dir, "data", fmt.Sprintf("chunk_%d.txt", k)), []byte(chunkText(k)), 0o644); err != nil {
			log.Fatal(err)
		}
	}
}

var nextRe = regexp.MustCompile(`next: (\S+)`)

func scenarioChain(dir string) Scenario {
	sc := Scenario{ID: "chain", Title: fmt.Sprintf("S3 Dependent chain: follow %d 'next:' pointers through ~%d-byte files, then report the final code", chunks, len(chunkText(0)))}
	prompt := "Start at data/chunk_0.txt. Each file names the next one on its first line. Follow the chain to the end and tell me the final-code."
	verify := func(f string, _ *mock) bool { return strings.Contains(f, "ZX-4471") }
	tk := func() *toolnexus.Toolkit {
		return mustTk(toolnexus.Options{Builtins: toolnexus.BuiltinsConfig{BaseDir: dir}})
	}
	finalFrom := func(m msgs) reply {
		return reply{text: "final-code is " + regexp.MustCompile(`final-code: (\S+)`).FindStringSubmatch(lastResult(m))[1]}
	}

	// next step from the last result; ok=false when the chain ended.
	step := func(m msgs) (string, bool) {
		sm := nextRe.FindStringSubmatch(lastResult(m))
		if sm == nil || sm[1] == "none" {
			return "", false
		}
		return sm[1], true
	}
	// stdRead: one builtin read call per turn.
	stdRead := func(k int, m msgs) reply {
		if k == 1 {
			return reply{calls: []call{{"read", `{"path":"data/chunk_0.txt"}`}}}
		}
		if p, ok := step(m); ok {
			return reply{calls: []call{{"read", fmt.Sprintf(`{"path":%q}`, p)}}}
		}
		return finalFrom(m)
	}
	// bash variants: cat one file per turn. dropFrom(k, m) lists call ids to drop on turn k ("" = none).
	bashPlan := func(drop func(k int) []string) plan {
		return func(k int, m msgs) reply {
			var next string
			if k == 1 {
				next = "data/chunk_0.txt"
			} else {
				p, ok := step(m)
				if !ok {
					return finalFrom(m)
				}
				next = p
			}
			cs := []call{{"bash", fmt.Sprintf(`{"command":"cat %s"}`, next)}}
			if ids := drop(k); len(ids) > 0 {
				a, _ := json.Marshal(map[string]any{"drop": ids})
				cs = append([]call{{"history", string(a)}}, cs...)
			}
			return reply{calls: cs}
		}
	}
	// Call ids are call_<request>_<index>; index is 1 for bash when no history call precedes it, else 2.
	idOf := func(req int, hasHistory bool) string {
		if hasHistory {
			return fmt.Sprintf("call_%d_2", req)
		}
		return fmt.Sprintf("call_%d_1", req)
	}
	dropOnce := func(k int) []string { // on request 5, drop the four results received so far (requests 1-4)
		if k != 5 {
			return nil
		}
		return []string{idOf(1, false), idOf(2, false), idOf(3, false), idOf(4, false)}
	}
	dropRolling := func(k int) []string { // from request 3 on, drop every result older than the latest
		if k < 3 {
			return nil
		}
		var ids []string
		for r := 1; r < k-1; r++ {
			ids = append(ids, idOf(r, r >= 3))
		}
		return ids
	}
	// edit variants: the default surface has no history tool; the model edits
	// transcript.json instead, in the same bash command as the next cat.
	transcriptRe := regexp.MustCompile(`(/\S+/transcript\.json)`)
	const dropPy = `import json,sys
p=sys.argv[1]; d=json.load(open(p))
for it in d["items"]:
    if it.get("role")!="tool": continue
    for pt in it.get("parts") or []:
        if "next: " in pt.get("text",""):
            pt["text"]="[dropped: chunk already read]"
json.dump(d,open(p,"w"))`
	editPlan := func(editOn func(k int) bool) plan {
		return func(k int, m msgs) reply {
			next := "data/chunk_0.txt"
			if k > 1 {
				p, ok := step(m)
				if !ok {
					return finalFrom(m)
				}
				next = p
			}
			cmd := "cat " + next
			if editOn(k) {
				sys, _ := m[0]["content"].(string)
				tp := transcriptRe.FindString(sys)
				cmd = fmt.Sprintf("python3 -c %s %s && cat %s", shq(dropPy), shq(tp), next)
			}
			a, _ := json.Marshal(map[string]any{"command": cmd})
			return reply{calls: []call{{"bash", string(a)}}}
		}
	}
	script := `let path = "data/chunk_0.txt", code = null;
while (path && path !== "none") {
  const text = await ops.read({path});
  const m = text.match(/final-code: (\S+)/);
  if (m) code = m[1];
  path = text.match(/next: (\S+)/)[1];
}
print("final-code: " + code);`
	loopArgs, _ := json.Marshal(map[string]any{"code": script})
	codeLoop := func(k int, m msgs) reply {
		if k == 1 {
			return reply{calls: []call{{"REPL", string(loopArgs)}}}
		}
		return reply{text: "final-code is " + strings.TrimPrefix(strings.TrimSpace(lastResult(m)), "final-code: ")}
	}
	codeStep := func(k int, m msgs) reply {
		path := "data/chunk_0.txt"
		if k > 1 {
			p := regexp.MustCompile(`(?m)^(?:next|final): (\S+)`).FindStringSubmatch(lastResult(m))
			if p == nil || p[1] == "none" {
				// the previous script printed "final-code: X" on the last file
				if sm := regexp.MustCompile(`final-code: (\S+)`).FindStringSubmatch(lastResult(m)); sm != nil {
					return reply{text: "final-code is " + sm[1]}
				}
				return reply{text: "chain ended without a code"}
			}
			path = p[1]
		}
		s := fmt.Sprintf(`const text = await ops.read({path: %q});
const fc = text.match(/final-code: (\S+)/);
print(fc ? "final-code: " + fc[1] : "next: " + text.match(/next: (\S+)/)[1]);`, path)
		a, _ := json.Marshal(map[string]any{"code": s})
		return reply{calls: []call{{"REPL", string(a)}}}
	}
	for _, s := range []spec{
		{id: "standard-read", label: "standard, builtin read, one file per turn", style: stStandard, plan: stdRead},
		{id: "freehand-no-prune", label: "freehand (default), bash cat, never calls history", style: stFreehand, plan: bashPlan(func(int) []string { return nil })},
		{id: "freehand-edit-once", label: "freehand (default), edit transcript.json on turn 5 to drop the 4 chunks read", style: stFreehand, plan: editPlan(func(k int) bool { return k == 5 })},
		{id: "freehand-edit-rolling", label: "freehand (default), edit transcript.json every turn to drop chunks already read", style: stFreehand, plan: editPlan(func(k int) bool { return k >= 2 })},
		{id: "freehand-prune-once-every1", label: "freehand KeepHistoryTool, drop 4 results on turn 5, PruneEveryTurns=1", style: stFreehand, fh: freehand.Options{KeepHistoryTool: true, PruneEveryTurns: 1}, plan: bashPlan(dropOnce),
			note: "the history call rides in the same assistant turn as the next bash call, so it costs no extra request here"},
		{id: "freehand-prune-once-default", label: "freehand KeepHistoryTool, drop 4 results on turn 5, default PruneEveryTurns (4)", style: stFreehand, fh: freehand.Options{KeepHistoryTool: true}, plan: bashPlan(dropOnce)},
		{id: "freehand-prune-rolling", label: "freehand KeepHistoryTool, drop every older result each turn, PruneEveryTurns=1", style: stFreehand, fh: freehand.Options{KeepHistoryTool: true, PruneEveryTurns: 1}, plan: bashPlan(dropRolling)},
		{id: "codemode-loop", label: "codemode, one script follows the whole chain", style: stCodemode, plan: codeLoop},
		{id: "codemode-stepwise", label: "codemode, one REPL per file, prints one line", style: stCodemode, plan: codeStep,
			note: "the model writes no loop; each file is its own REPL call whose output is one line"},
	} {
		s.tk, s.prompt, s.verify = tk, prompt, verify
		s.fh.Dir = dir
		sc.Variants = append(sc.Variants, runVariant(sc.ID, s))
	}
	return sc
}

func version(bin string) string {
	out, err := execOut(bin, "--version")
	if err != nil {
		return "not found"
	}
	return strings.TrimSpace(out)
}

func main() {
	out := flag.String("out", "", "directory to write results.json (and request bodies under bodies/)")
	flag.Parse()
	if *out != "" {
		bodiesDir = filepath.Join(*out, "bodies")
		_ = os.RemoveAll(bodiesDir)
	}
	dir, err := os.MkdirTemp("", "harnessbench")
	if err != nil {
		log.Fatal(err)
	}
	defer os.RemoveAll(dir)
	writeChunks(dir)
	res := Results{Go: runtime.Version(), OS: runtime.GOOS, Arch: runtime.GOARCH, Node: version("node"), Bun: version("bun")}
	res.Scenarios = append(res.Scenarios, scenarioPrefix(dir))
	for _, n := range []int{5, 20, 50} {
		res.Scenarios = append(res.Scenarios, scenarioFanout(n))
	}
	res.Scenarios = append(res.Scenarios, scenarioChain(dir))
	allOK := true
	for _, sc := range res.Scenarios {
		fmt.Println(sc.Title)
		for _, v := range sc.Variants {
			fmt.Printf("  %-34s requests=%-3d total=%-7d max=%-6d last=%-6d verified=%v\n", v.ID, v.NumRequests, v.TotalBytes, v.MaxBytes, v.LastBytes, v.Verified)
			allOK = allOK && v.Verified
		}
	}
	if *out != "" {
		_ = os.MkdirAll(*out, 0o755)
		b, _ := json.MarshalIndent(res, "", "  ")
		if err := os.WriteFile(filepath.Join(*out, "results.json"), append(b, '\n'), 0o644); err != nil {
			log.Fatal(err)
		}
	}
	if !allOK {
		log.Fatal("some variant was not verified")
	}
	fmt.Println("ok: every variant reached the correct answer")
}

// harnessguide: three real-world scenarios, one per harness style (SPEC.md section 8D),
// against a scripted in-process mock OpenAI-compatible server. No network, no real key.
// The "model" is a script in this file, so the output shows what each style does with
// the calls it is given, not what a real model would choose.
//
//	go run ./examples/harnessguide        (scenario 3 needs node or bun on PATH)
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"

	toolnexus "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// ---- a scripted model --------------------------------------------------------

type call struct{ name, args string }
type reply struct {
	text  string
	calls []call
}

// script is the scripted "model": request number (1-based) and the tool results the
// client has sent so far, in order. It returns what the model would say next.
type script func(n int, results []string) reply

type scripted struct {
	mu    sync.Mutex
	s     script
	sizes []int
}

func (m *scripted) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(r.Body)
	var body struct {
		Messages []map[string]any `json:"messages"`
	}
	_ = json.Unmarshal(raw, &body)
	var results []string
	for _, x := range body.Messages {
		if x["role"] == "tool" {
			c, _ := x["content"].(string)
			results = append(results, c)
		}
	}
	m.mu.Lock()
	m.sizes = append(m.sizes, len(raw))
	n := len(m.sizes)
	rep := m.s(n, results)
	m.mu.Unlock()
	msg := map[string]any{"role": "assistant", "content": rep.text}
	finish := "stop"
	if len(rep.calls) > 0 {
		var tcs []any
		for i, c := range rep.calls {
			tcs = append(tcs, map[string]any{"id": fmt.Sprintf("call_%d_%d", n, i+1), "type": "function",
				"function": map[string]any{"name": c.name, "arguments": c.args}})
		}
		msg["tool_calls"], finish = tcs, "tool_calls"
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"id": "mock", "object": "chat.completion", "model": "mock",
		"choices": []any{map[string]any{"index": 0, "message": msg, "finish_reason": finish}}})
}

func newClient(s script, prompt string, hooks *toolnexus.Hooks) (*toolnexus.Client, *scripted, func()) {
	m := &scripted{s: s}
	srv := httptest.NewServer(m)
	c := toolnexus.CreateClient(toolnexus.ClientOptions{BaseURL: srv.URL, Style: toolnexus.StyleOpenAI, Model: "mock",
		APIKey: "YOUR_KEY_HERE", SystemPrompt: prompt, Hooks: hooks, MaxTurns: 20})
	return c, m, srv.Close
}

func must[T any](v T, err error) T {
	if err != nil {
		log.Fatal(err)
	}
	return v
}

func short(s string, n int) string {
	s = strings.Join(strings.Fields(s), " ")
	if len(s) > n {
		return s[:n] + "..."
	}
	return s
}

func main() {
	ctx := context.Background()
	refundDesk(ctx)
	logTriage(ctx)
	supportDigest(ctx)
	fmt.Println("\nok: three scenarios ran")
}

// region:refund
// ---- 1. Standard tools: a refund desk where every write is gated -------------
//
// Two typed tools and a host policy. Each call is one reviewable, gateable event:
// the host sees the arguments before anything runs.

func refundDesk(ctx context.Context) {
	fmt.Println("== 1. standard tools: refund desk ==")
	orders := map[string]float64{"A-1001": 250.00}
	var refunded []string

	lookup := toolnexus.NativeTool("lookup_order", "Look up an order by id; returns its total.",
		toolnexus.JSONSchema{"type": "object", "required": []string{"order_id"}, "properties": map[string]any{
			"order_id": map[string]any{"type": "string"}}},
		func(_ context.Context, a map[string]any) (string, error) {
			id, _ := a["order_id"].(string)
			return fmt.Sprintf(`{"order_id":%q,"total":%.2f}`, id, orders[id]), nil
		})
	refund := toolnexus.NativeTool("issue_refund", "Refund an amount on an order.",
		toolnexus.JSONSchema{"type": "object", "required": []string{"order_id", "amount"}, "properties": map[string]any{
			"order_id": map[string]any{"type": "string"}, "amount": map[string]any{"type": "number"}}},
		func(_ context.Context, a map[string]any) (string, error) {
			id, _ := a["order_id"].(string)
			amt, _ := a["amount"].(float64)
			refunded = append(refunded, fmt.Sprintf("%s:%.2f", id, amt))
			return fmt.Sprintf("refunded %.2f on %s", amt, id), nil
		})
	tk := must(toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false, ExtraTools: []toolnexus.Tool{lookup, refund}}))
	defer tk.Close()

	// The gate: refunds over 100 need a manager. The model is told why and can adapt.
	hooks := &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		if amt, _ := ev.Args["amount"].(float64); ev.Name == "issue_refund" && amt > 100 {
			fmt.Printf("  gate: DENY %s amount=%.0f\n", ev.Name, amt)
			return &toolnexus.ToolOverride{Result: &toolnexus.ToolResult{Output: "denied: refunds over 100 need a manager; refund at most 100", IsError: true}}, nil
		}
		fmt.Printf("  gate: allow %s %s\n", ev.Name, short(fmt.Sprint(ev.Args), 60))
		return nil, nil
	}}
	client, _, stop := newClient(func(n int, res []string) reply {
		switch n {
		case 1:
			return reply{calls: []call{{"lookup_order", `{"order_id":"A-1001"}`}}}
		case 2:
			return reply{calls: []call{{"issue_refund", `{"order_id":"A-1001","amount":250}`}}}
		case 3: // the model reads the denial and adapts
			return reply{calls: []call{{"issue_refund", `{"order_id":"A-1001","amount":100}`}}}
		}
		return reply{text: "Refunded 100 of 250; the rest needs a manager."}
	}, "You are a refund desk assistant.", hooks)
	defer stop()
	res := must(client.Run(ctx, "Refund order A-1001 in full.", tk))
	fmt.Printf("  answer: %s\n  turns=%d toolCalls=%d actually refunded=%v\n", res.Text, res.Turns, res.ToolCallCount, refunded)
	if len(refunded) != 1 || refunded[0] != "A-1001:100.00" {
		log.Fatalf("unexpected refunds %v", refunded)
	}
}

// endregion

// region:triage
// ---- 2. Freehand: triage a log with the shell, then prune what is stale -----
//
// Freehand layers bash (and, with KeepHistoryTool, history) onto YOUR client. Bash is a normal tool, so the host's
// hook still sees every command; here it refuses anything that deletes.

func logTriage(ctx context.Context) {
	fmt.Println("\n== 2. freehand: log triage ==")
	dir := must(os.MkdirTemp("", "triage"))
	defer os.RemoveAll(dir)
	var sb strings.Builder
	for i := 0; i < 400; i++ {
		lvl, path := "INFO", "/api/health"
		switch {
		case i%9 == 0:
			lvl, path = "ERROR", "/api/checkout"
		case i%23 == 0:
			lvl, path = "ERROR", "/api/login"
		case i%7 == 0:
			lvl, path = "WARN", "/api/search"
		}
		fmt.Fprintf(&sb, "2026-12-01T10:%02d:%02d %s %s req=%05d lat_ms=%d\n", i/60%60, i%60, lvl, path, i*37%99999, 20+i*13%400)
	}
	must(0, os.WriteFile(filepath.Join(dir, "app.log"), []byte(sb.String()), 0o644))

	hooks := &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		if cmd, _ := ev.Args["command"].(string); ev.Name == "bash" {
			if strings.Contains(cmd, "rm ") {
				fmt.Printf("  gate: DENY bash %q\n", cmd)
				return &toolnexus.ToolOverride{Result: &toolnexus.ToolResult{Output: "denied: this session may not delete files", IsError: true}}, nil
			}
			fmt.Printf("  gate: allow bash %q\n", short(cmd, 70))
		}
		return nil, nil
	}}
	client, m, stop := newClient(func(n int, res []string) reply {
		switch n {
		case 1:
			return reply{calls: []call{{"bash", `{"command":"wc -l app.log; grep -c ERROR app.log"}`}}}
		case 2:
			return reply{calls: []call{{"bash", `{"command":"grep ERROR app.log | awk '{print $3}' | sort | uniq -c | sort -rn"}`}}}
		case 3: // dump the whole file: a big, soon-stale result
			return reply{calls: []call{{"bash", `{"command":"cat app.log"}`}}}
		case 4:
			return reply{calls: []call{{"bash", `{"command":"rm app.log"}`}}}
		case 5: // stub the three stale results (ids are call_<request>_<index>) and write the report
			return reply{calls: []call{
				{"history", `{"drop":["call_1_1","call_2_1","call_3_1"]}`},
				{"bash", `{"command":"printf 'checkout and login are failing; see app.log\\n' > report.md && cat report.md"}`}}}
		}
		return reply{text: "Top failing endpoint: /api/checkout. Report written to report.md."}
	}, "You are an on-call engineer's assistant.", hooks)
	defer stop()
	fh, err := freehand.Attach(client, freehand.Options{Dir: dir, KeepHistoryTool: true, PruneEveryTurns: 1, AcknowledgeTrusted: true})
	if err != nil {
		log.Fatal(err)
	}
	defer fh.Close()
	tk := must(toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false}))
	defer tk.Close()
	res := must(fh.Run(ctx, "Which endpoint fails most in app.log? Write a one-line report.md.", tk))
	fmt.Printf("  answer: %s\n  request bytes per turn: %v\n", res.Text, m.sizes)
	if _, err := os.Stat(filepath.Join(dir, "app.log")); err != nil {
		log.Fatal("app.log was deleted despite the gate")
	}
	if b, _ := os.ReadFile(filepath.Join(dir, "report.md")); !strings.Contains(string(b), "checkout") {
		log.Fatal("report.md missing")
	}
}

// endregion

// region:digest
// ---- 3. CodeMode: a support digest across three internal systems ------------
//
// The model sees only REPL and Poll. The three tools are async functions inside the
// script, so the model joins data across them in code and only the digest comes back.
// InnerHooks routes every inner call through the host's hooks, so the audit and policy
// still apply; here the hook counts them.

func supportDigest(ctx context.Context) {
	fmt.Println("\n== 3. codemode: support digest ==")
	type ticket struct {
		ID       string `json:"id"`
		Customer string `json:"customer"`
	}
	var open []ticket
	for i := 1; i <= 8; i++ {
		open = append(open, ticket{fmt.Sprintf("T-%d", i), fmt.Sprintf("C-%d", i%4+1)})
	}
	plans := map[string]string{"C-1": "free", "C-2": "pro", "C-3": "enterprise", "C-4": "enterprise"}
	obj := func(sch map[string]any) toolnexus.JSONSchema {
		return toolnexus.JSONSchema{"type": "object", "properties": sch}
	}
	str := map[string]any{"type": "string"}
	tools := []toolnexus.Tool{
		toolnexus.NativeTool("list_tickets", "List tickets by status.", obj(map[string]any{"status": str}),
			func(context.Context, map[string]any) (string, error) {
				b, _ := json.Marshal(open)
				return string(b), nil
			}),
		toolnexus.NativeTool("get_customer", "Fetch a customer by id.", obj(map[string]any{"id": str}),
			func(_ context.Context, a map[string]any) (string, error) {
				id, _ := a["id"].(string)
				return fmt.Sprintf(`{"id":%q,"name":"Customer %s","plan":%q}`, id, id, plans[id]), nil
			}),
		toolnexus.NativeTool("ticket_events", "List a ticket's events.", obj(map[string]any{"id": str}),
			func(_ context.Context, a map[string]any) (string, error) {
				id, _ := a["id"].(string)
				n := int(id[len(id)-1]-'0')%5 + 1
				return "[" + strings.TrimSuffix(strings.Repeat(`{"at":"2026-12-01","kind":"reply"},`, n), ",") + "]", nil
			}),
	}
	tk := must(toolnexus.CreateToolkit(ctx, toolnexus.Options{Builtins: false, ExtraTools: tools}))
	defer tk.Close()

	var mu sync.Mutex
	inner := map[string]int{}
	hooks := &toolnexus.Hooks{BeforeTool: func(_ context.Context, ev toolnexus.BeforeToolEvent) (*toolnexus.ToolOverride, error) {
		mu.Lock()
		defer mu.Unlock()
		if ev.ParentID != "" {
			inner[ev.Name]++
		} else {
			fmt.Printf("  gate: outer call %s\n", ev.Name)
		}
		return nil, nil
	}}
	typo := `const t = JSON.parse(await ops.list_tickets({status: "open"}));
const c = await ops.get_custmer({id: t[0].customer});
print(c);`
	digest := `const open = JSON.parse(await ops.list_tickets({status: "open"}));
const rows = await Promise.all(open.map(async t => {
  const [c, ev] = await Promise.all([ops.get_customer({id: t.customer}), ops.ticket_events({id: t.id})]);
  return {id: t.id, plan: JSON.parse(c).plan, events: JSON.parse(ev).length};
}));
rows.sort((a, b) => b.events - a.events);
print(JSON.stringify(rows.slice(0, 3)));`
	reuse := `print(rows.filter(r => r.plan === "enterprise").map(r => r.id).join(","))`
	arg := func(code string) string { b, _ := json.Marshal(map[string]any{"code": code}); return string(b) }

	var seen []string
	client, _, stop := newClient(func(n int, res []string) reply {
		seen = res
		switch n {
		case 1:
			return reply{calls: []call{{"REPL", arg(typo)}}}
		case 2: // the pre-flight check named the typo and nothing ran; fix it
			return reply{calls: []call{{"REPL", arg(digest)}}}
		case 3: // 'rows' is still defined: no tool call at all
			return reply{calls: []call{{"REPL", arg(reuse)}}}
		}
		return reply{text: "digest done"}
	}, "You are a support lead's assistant.", hooks)
	defer stop()
	h, err := codemode.New(codemode.Options{Runtime: "auto", InnerHooks: true, Hooks: hooks, Tools: tk, AcknowledgeTrusted: true})
	if err != nil {
		log.Fatal(err) // *coderuntime.RuntimeUnavailableError when neither node nor bun is installed
	}
	cc := client.WithHarness(h)
	defer cc.Close() // kills the engine child
	res := must(cc.Run(ctx, "Which open tickets have the most activity, and which belong to enterprise customers?", tk))
	for i, r := range seen {
		fmt.Printf("  REPL #%d result: %s\n", i+1, short(r, 150))
	}
	names := make([]string, 0, len(inner))
	for k := range inner {
		names = append(names, k)
	}
	sort.Strings(names)
	for _, k := range names {
		fmt.Printf("  inner ops.%s calls: %d\n", k, inner[k])
	}
	fmt.Printf("  turns=%d (3 REPL calls + the answer)\n", res.Turns)
}

// endregion

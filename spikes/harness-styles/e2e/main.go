// e2e: statistical comparison of the normal, freehand and codemode clients
// against a real model. Key comes from the environment (run under
// `sec run OPENROUTER_API_KEY --`); it is never printed.
//
//	run:    E2E_MODEL=openai/gpt-4o-mini E2E_TASKS=errors,refactor,parallel E2E_N=10 \
//	        E2E_OUT=out/x.jsonl E2E_LEDGER=out/ledger E2E_BUDGET=3 ./e2e
//	report: ./e2e report out/*.jsonl      (writes RESULTS.json + the tables in RESULTS.md)
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// USD per token (OpenRouter list prices, 2026-12). Cached tokens are billed at
// full price here, so cost is an upper bound.
var price = map[string][2]float64{
	"openai/gpt-4o-mini":         {0.15e-6, 0.60e-6},
	"openai/gpt-4.1-mini":        {0.40e-6, 1.60e-6},
	"anthropic/claude-haiku-4.5": {1e-6, 5e-6},
}

type Rec struct {
	Style, Model, Task string
	Run                int
	Status, Limit      string
	Turns, ToolCalls   int
	Prompt, Out, Cache int
	Seconds            float64
	Pass               bool
	Note               string
	Err                string
	Cost               float64
	Request            string
	Text               string
	Actions            []string
}

func cost(model string, p, o int) float64 {
	pr := price[model]
	return float64(p)*pr[0] + float64(o)*pr[1]
}

type ledgerEntry struct {
	Spent       float64
	Done, Total int
}

// guard: abort when total spend exceeds the budget, or once every process has
// >=3 runs and the projection (spent/done*total, summed) exceeds it.
func guard(dir, me string, e ledgerEntry, budget float64) error {
	b, _ := json.Marshal(e)
	os.WriteFile(filepath.Join(dir, me), b, 0o644)
	files, _ := filepath.Glob(filepath.Join(dir, "*"))
	var spent, proj float64
	ready := true
	for _, f := range files {
		var x ledgerEntry
		bb, _ := os.ReadFile(f)
		if json.Unmarshal(bb, &x) != nil {
			continue
		}
		spent += x.Spent
		if x.Done < 3 {
			ready = false
			proj += x.Spent
		} else {
			proj += x.Spent / float64(x.Done) * float64(x.Total)
		}
	}
	if spent > budget {
		return fmt.Errorf("spent USD %.3f exceeds budget %.2f", spent, budget)
	}
	if ready && proj > budget {
		return fmt.Errorf("projected USD %.3f exceeds budget %.2f (spent %.3f)", proj, budget, spent)
	}
	return nil
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "report" {
		report(os.Args[2:])
		return
	}
	model := os.Getenv("E2E_MODEL")
	n, _ := strconv.Atoi(os.Getenv("E2E_N"))
	if n == 0 {
		n = 10
	}
	budget, _ := strconv.ParseFloat(os.Getenv("E2E_BUDGET"), 64)
	if budget == 0 {
		budget = 3
	}
	want := map[string]bool{}
	for _, t := range strings.Split(os.Getenv("E2E_TASKS"), ",") {
		want[strings.TrimSpace(t)] = true
	}
	var sel []task
	for _, t := range tasks() {
		if want[t.Name] || os.Getenv("E2E_TASKS") == "" {
			sel = append(sel, t)
		}
	}
	styles := []string{"normal", "freehand", "codemode"}
	if s := os.Getenv("E2E_STYLES"); s != "" {
		styles = strings.Split(s, ",")
	}
	out := os.Getenv("E2E_OUT")
	ledger := os.Getenv("E2E_LEDGER")
	os.MkdirAll(ledger, 0o755)
	me := strings.NewReplacer("/", "_", ".", "_").Replace(model) + "-" + os.Getenv("E2E_TASKS")
	opts := tn.ClientOptions{BaseURL: "https://openrouter.ai/api/v1", Style: tn.StyleOpenAI, Model: model, MaxTurns: 20}
	total := n * len(sel) * len(styles)
	var done int
	var spent float64
	f, err := os.OpenFile(out, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		panic(err)
	}
	defer f.Close()
	for i := 0; i < n; i++ {
		for _, tk := range sel {
			for _, style := range styles {
				if err := guard(ledger, me, ledgerEntry{spent, done, total}, budget); err != nil {
					fmt.Fprintln(os.Stderr, "BUDGET ABORT:", err)
					os.Exit(3)
				}
				r := one(model, style, tk, i, opts)
				spent += r.Cost
				done++
				b, _ := json.Marshal(r)
				f.Write(append(b, '\n'))
				fmt.Printf("%s %-8s %-8s #%02d pass=%-5v turns=%-2d tools=%-2d %s\n", model, tk.Name, style, i, r.Pass, r.Turns, r.ToolCalls, r.Note)
			}
		}
	}
	guard(ledger, me, ledgerEntry{spent, done, total}, budget)
}

func one(model, style string, tk task, run int, opts tn.ClientOptions) Rec {
	dir, _ := os.MkdirTemp("", "e2e-*")
	defer os.RemoveAll(dir)
	state := tk.Setup(dir, int64(run)*1000+1)
	os.Chdir(dir)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	t0 := time.Now()
	var res tn.RunResult
	var err error
	func() {
		defer func() {
			if p := recover(); p != nil {
				err = fmt.Errorf("panic: %v", p)
			}
		}()
		switch style {
		case "normal":
			t, _ := tn.CreateToolkit(ctx, tn.Options{})
			res, err = tn.CreateClient(opts).Run(ctx, tk.Prompt, t)
		case "freehand":
			c, e := freehand.NewClient(freehand.Options{Client: opts, Dir: dir, AcknowledgeTrusted: true})
			if e != nil {
				err = e
				return
			}
			res, err = c.Run(ctx, tk.Prompt)
		case "codemode":
			t, _ := tn.CreateToolkit(ctx, tn.Options{})
			c, e := codemode.NewClient(codemode.Options{Client: opts, Tools: t, AcknowledgeTrusted: true})
			if e != nil {
				err = e
				return
			}
			res, err = c.Run(ctx, tk.Prompt)
		}
	}()
	pass, note := tk.Check(dir, state, res.Text)
	r := Rec{Style: style, Model: model, Task: tk.Name, Run: run, Status: res.Status, Limit: res.Limit,
		Turns: res.Turns, ToolCalls: res.ToolCallCount, Prompt: res.Usage.PromptTokens, Out: res.Usage.CompletionTokens,
		Cache: res.Usage.CacheReadTokens, Seconds: time.Since(t0).Seconds(), Pass: pass && err == nil && res.Status == "done",
		Note: note, Request: tk.Prompt, Text: trunc(res.Text, 1200)}
	if err != nil {
		r.Err = err.Error()
		r.Note = "run error: " + trunc(err.Error(), 120)
	} else if res.Status != "done" {
		r.Note = "status " + res.Status + " " + res.Limit + "; " + note
	}
	r.Cost = cost(model, r.Prompt, r.Out)
	for i, c := range res.ToolCalls {
		if i >= 12 {
			break
		}
		a, _ := json.Marshal(c.Args)
		r.Actions = append(r.Actions, c.Name+" "+trunc(string(a), 160))
	}
	return r
}

func trunc(s string, n int) string {
	if len(s) > n {
		return s[:n] + "..."
	}
	return s
}

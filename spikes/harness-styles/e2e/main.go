// e2e: the same task through the normal, freehand and codemode clients against a
// real model. Key comes from the environment (run under `sec run OPENROUTER_API_KEY --`).
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/codemode"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

const task = "In the current directory there are several .log files. Count the lines containing the word ERROR in each file, write the result as JSON {\"<filename>\": <count>, ...} to summary.json in the current directory, and tell me which file has the most ERROR lines."

func fixture() (string, map[string]int) {
	dir, _ := os.MkdirTemp("", "e2e-*")
	want := map[string]int{}
	for i, n := range []int{3, 0, 7, 2, 5} {
		name := fmt.Sprintf("svc%d.log", i)
		var b strings.Builder
		for j := 0; j < 200; j++ {
			b.WriteString(fmt.Sprintf("2026-12-07 INFO request %d ok\n", j))
		}
		for j := 0; j < n; j++ {
			b.WriteString(fmt.Sprintf("2026-12-07 ERROR failure %d\n", j))
		}
		os.WriteFile(filepath.Join(dir, name), []byte(b.String()), 0o644)
		want[name] = n
	}
	return dir, want
}

type row struct {
	Style, Model, Status, Text                string
	Turns, ToolCalls, Prompt, Out, CacheRead  int
	Seconds                                   float64
	CheckPass                                 bool
	CheckNote                                 string
}

func check(dir string, want map[string]int, text string) (bool, string) {
	b, err := os.ReadFile(filepath.Join(dir, "summary.json"))
	if err != nil {
		return false, "summary.json missing"
	}
	got := map[string]int{}
	if err := json.Unmarshal(b, &got); err != nil {
		return false, "summary.json not valid JSON of ints"
	}
	for k, v := range want {
		if got[k] != v {
			return false, fmt.Sprintf("%s: got %d want %d", k, got[k], v)
		}
	}
	if !strings.Contains(text, "svc2") {
		return false, "answer does not name svc2"
	}
	return true, "ok"
}

func main() {
	model := os.Getenv("E2E_MODEL")
	opts := tn.ClientOptions{BaseURL: "https://openrouter.ai/api/v1", Style: tn.StyleOpenAI, Model: model, MaxTurns: 20}
	var rows []row
	for _, style := range []string{"normal", "freehand", "codemode"} {
		dir, want := fixture()
		os.Chdir(dir)
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
		t0 := time.Now()
		var res tn.RunResult
		var err error
		switch style {
		case "normal":
			tk, _ := tn.CreateToolkit(ctx, tn.Options{})
			res, err = tn.CreateClient(opts).Run(ctx, task, tk)
		case "freehand":
			c, e := freehand.NewClient(freehand.Options{Client: opts, Dir: dir})
			if e != nil {
				panic(e)
			}
			res, err = c.Run(ctx, task)
		case "codemode":
			tk, _ := tn.CreateToolkit(ctx, tn.Options{})
			c, e := codemode.NewClient(codemode.Options{Client: opts, Tools: tk})
			if e != nil {
				panic(e)
			}
			res, err = c.Run(ctx, task)
		}
		cancel()
		pass, note := check(dir, want, res.Text)
		if err != nil {
			note = "run error: " + err.Error()
		}
		rows = append(rows, row{style, model, res.Status, res.Text, res.Turns, res.ToolCallCount,
			res.Usage.PromptTokens, res.Usage.CompletionTokens, res.Usage.CacheReadTokens, time.Since(t0).Seconds(), pass && err == nil, note})
	}
	b, _ := json.MarshalIndent(rows, "", "  ")
	os.WriteFile(os.Getenv("E2E_OUT"), b, 0o644)
	for _, r := range rows {
		fmt.Printf("%-9s pass=%-5v status=%-10s turns=%-2d tools=%-2d prompt=%-6d out=%-5d cacheRead=%-5d %.0fs  %s\n",
			r.Style, r.CheckPass, r.Status, r.Turns, r.ToolCalls, r.Prompt, r.Out, r.CacheRead, r.Seconds, r.CheckNote)
	}
}

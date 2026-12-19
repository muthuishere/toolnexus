//go:build !windows

package freehand_test

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
	"github.com/muthuishere/toolnexus/golang/harness/freehand"
)

// Review item 1: Close cancels an in-flight bridged call and returns promptly;
// the tn-tool waiting on it gets a reply and exits non-zero.
func TestCloseCancelsInFlightBridgedCall(t *testing.T) {
	p := newProbe()
	tk := examplesKit(t, p)
	a := newHarness(t, freehand.Options{})
	s := &script{steps: []tn.InProcessResponse{callBash("c1", `tn-tool call files_wait; echo " rc=$?"`), say("done")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen}).WithHarness(a)
	done := make(chan struct{})
	go func() {
		defer close(done)
		_, _ = c.Run(context.Background(), "go", tk)
	}()
	select {
	case <-p.started:
	case <-time.After(10 * time.Second):
		t.Fatal("bridged call never started")
	}
	start := time.Now()
	if err := a.Close(); err != nil {
		t.Fatal(err)
	}
	if el := time.Since(start); el > 3*time.Second {
		t.Fatalf("Close took %v: it must cancel the in-flight call", el)
	}
	if !p.cancelled.Load() {
		t.Fatal("Close did not cancel the bridged call's context")
	}
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("run did not finish after Close")
	}
	if got := toolMsg(s.reqs[len(s.reqs)-1], "c1"); got != "tn-tool: bridge closed\n rc=1\n" {
		t.Fatalf("tn-tool after Close = %q", got)
	}
}

// Review item 1: a tn-tool that reaches the bridge while (or after) Close runs
// never hangs: it gets "bridge closed", or fails at once, always non-zero.
func TestTnToolRacingCloseExitsNonZeroPromptly(t *testing.T) {
	tk := examplesKit(t, newProbe())
	// Sweep Close across the whole life of the tn-tool call (bash start, sleep, the
	// script's mkfifo/base64/write/read): a fixed set of delays missed a window in
	// which a late `>` re-created req as a regular file and tn-tool hung.
	delays := []time.Duration{0, 300 * time.Millisecond}
	for d := 80; d <= 180; d += 4 {
		delays = append(delays, time.Duration(d)*time.Millisecond)
	}
	for _, delay := range delays {
		a := newHarness(t, freehand.Options{})
		run := a.Tools(tk) // the run's toolkit, bridge started
		type out struct {
			r  tn.ToolResult
			el time.Duration
		}
		ch := make(chan out, 1)
		go func() {
			start := time.Now()
			r, _ := run.Execute(context.Background(), "bash", map[string]any{"command": `sleep 0.1; tn-tool list >/dev/null 2>&1; echo "rc=$?"`, "timeout_seconds": 30})
			ch <- out{r, time.Since(start)}
		}()
		time.Sleep(delay)
		if err := a.Close(); err != nil {
			t.Fatal(err)
		}
		select {
		case o := <-ch:
			if o.el > 5*time.Second {
				t.Fatalf("delay %v: tn-tool took %v", delay, o.el)
			}
			if !strings.HasPrefix(o.r.Output, "rc=") { // any code: served before Close, "bridge closed" (1) or no bridge (2)
				t.Fatalf("delay %v: %q", delay, o.r.Output)
			}
		case <-time.After(6 * time.Second):
			t.Fatalf("delay %v: tn-tool hung after Close", delay)
		}
	}
	// a command started after Close fails at once
	a := newHarness(t, freehand.Options{})
	run := a.Tools(tk)
	a.Close()
	r, _ := run.Execute(context.Background(), "bash", map[string]any{"command": `tn-tool list 2>&1; echo "rc=$?"`})
	// the directory is gone: tn-tool is not found (127), never a hang or success
	if !strings.Contains(r.Output, "rc=") || strings.HasSuffix(r.Output, "rc=0\n") {
		t.Fatalf("after Close: %q", r.Output)
	}
}

// Review item 2: an unclean or relative TMPDIR must not make tn-tool hang.
func TestUncleanAndRelativeTMPDIR(t *testing.T) {
	tk := examplesKit(t, newProbe())
	base := t.TempDir()
	if err := os.MkdirAll(filepath.Join(base, "x"), 0o700); err != nil {
		t.Fatal(err)
	}
	rel := "rel-tmp-for-test"
	if err := os.MkdirAll(rel, 0o700); err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(rel)
	for _, dir := range []string{base + "//x/", rel, "./" + rel + "/../" + rel} {
		t.Setenv("TMPDIR", dir)
		a := newHarness(t, freehand.Options{})
		run := a.Tools(tk)
		r, _ := run.Execute(context.Background(), "bash", map[string]any{"command": `tn-tool call files_read_file '{"path":"t"}'; echo " rc=$?"`, "timeout_seconds": 10})
		bd := a.BridgeDir()
		a.Close()
		if r.Output != "contents of t rc=0\n" {
			t.Fatalf("TMPDIR %q: %q", dir, r.Output)
		}
		if !filepath.IsAbs(bd) || filepath.Clean(bd) != bd {
			t.Fatalf("bridge dir %q must be absolute and clean", bd)
		}
	}
}

// Review item 3: a non-POSIX Shell gets no PATH prefix in its command text, only
// the env PATH.
func TestNonPOSIXShellGetsNoPrefix(t *testing.T) {
	if _, err := exec.LookPath("python3"); err != nil {
		t.Skip("python3 not on PATH")
	}
	tk := examplesKit(t, newProbe())
	a := newHarness(t, freehand.Options{Shell: []string{"python3", "-c"}})
	defer a.Close()
	run := a.Tools(tk)
	r, _ := run.Execute(context.Background(), "bash", map[string]any{"command": "import os\nprint('hi', os.environ['PATH'].split(':')[0] == os.environ['TOOLNEXUS_BRIDGE'])"})
	if r.Output != "hi True\n" {
		t.Fatalf("python shell: %q", r.Output)
	}
}

// Review item 4: suspensions, hook errors, CallID and metrics on bridged calls.
func TestBridgedPendingHookErrorCallIDAndNoMetric(t *testing.T) {
	tk := emptyToolkit(t)
	var mu sync.Mutex
	var callIDs []string
	tk.Register(
		tn.Tool{Name: "needs_login", Source: tn.SourceMCP, Description: "suspends",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) {
				return tn.Pending(tn.Request{ID: "r1", Kind: "authorization", Prompt: "log in"}), nil
			}},
		tn.Tool{Name: "who", Source: tn.SourceCustom, Description: "records its call id",
			Execute: func(_ map[string]any, tc *tn.ToolContext) (tn.ToolResult, error) {
				mu.Lock()
				callIDs = append(callIDs, tc.CallID)
				mu.Unlock()
				return tn.ToolResult{Output: "me"}, nil
			}},
		tn.Tool{Name: "hooked", Source: tn.SourceCustom, Description: "its BeforeTool fails",
			Execute: func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { return tn.ToolResult{Output: "ran"}, nil }},
	)
	var afterSaw []string
	hooks := &tn.Hooks{
		BeforeTool: func(_ context.Context, ev tn.BeforeToolEvent) (*tn.ToolOverride, error) {
			if ev.Name == "hooked" {
				return nil, errors.New("policy store down")
			}
			return nil, nil
		},
		AfterTool: func(_ context.Context, ev tn.AfterToolEvent) (*tn.ToolOverride, error) {
			mu.Lock()
			afterSaw = append(afterSaw, ev.Name)
			mu.Unlock()
			return nil, nil
		},
	}
	var metricTools []string
	s := &script{steps: []tn.InProcessResponse{
		callBash("c1", `tn-tool call needs_login 2>&1; echo "rc=$?"`),
		callBash("c2", `tn-tool call hooked 2>&1; echo "rc=$?"`),
		callBash("c3", `tn-tool call who`),
		say("done")}}
	c := tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: s.gen, Hooks: hooks,
		OnMetric: func(ev tn.MetricEvent) {
			if ev.Event == "tool" {
				mu.Lock()
				metricTools = append(metricTools, ev.Tool)
				mu.Unlock()
			}
		}})
	c, err := freehand.Attach(c, freehand.Options{AcknowledgeTrusted: true})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	res, err := c.Run(context.Background(), "go", tk)
	if err != nil || res.Status != "done" {
		t.Fatalf("a hook error on a bridged call must not end the run: %q %v", res.Status, err)
	}
	last := s.reqs[len(s.reqs)-1]
	if got := toolMsg(last, "c1"); got != "tn-tool: needs_login needs host input and cannot run from bash\nrc=1\n" {
		t.Fatalf("pending: %q", got)
	}
	if got := toolMsg(last, "c2"); got != "tn-tool: hook error: policy store down\nrc=1\n" {
		t.Fatalf("hook error: %q", got)
	}
	if got := toolMsg(last, "c3"); got != "me" {
		t.Fatalf("who: %q", got)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(callIDs) != 1 || callIDs[0] != "c3.3" { // bridged ids number per adapter: c1.1, c2.2, c3.3
		t.Fatalf("ToolContext.CallID = %v", callIDs)
	}
	for _, n := range afterSaw {
		if n == "needs_login" || n == "hooked" {
			t.Fatalf("AfterTool must not run for a suspension or after a BeforeTool error: %v", afterSaw)
		}
	}
	if strings.Join(metricTools, ",") != "bash,bash,bash" {
		t.Fatalf("bridged calls emit no tool metric: %v", metricTools)
	}
}

// Review item 5: the hooks notice is not silenced by AcknowledgeTrusted, prints
// once per process from New without Hooks, and never from Attach.
func TestHooksNoticeIndependentOfAcknowledgeTrusted(t *testing.T) {
	var buf bytes.Buffer
	restore := freehand.SetWarnOutputForTest(&buf)
	defer restore()
	mk := func(o freehand.Options) {
		a, err := freehand.New(o)
		if err != nil {
			t.Fatal(err)
		}
		a.Close()
	}
	mk(freehand.Options{AcknowledgeTrusted: true})
	mk(freehand.Options{AcknowledgeTrusted: true})
	if strings.Count(buf.String(), freehand.HooksNotice) != 1 || strings.Contains(buf.String(), "trusted mode") {
		t.Fatalf("want the hooks notice once and no trusted warning: %q", buf.String())
	}
	for _, tc := range []struct {
		name string
		run  func()
	}{
		{"Hooks set", func() { mk(freehand.Options{AcknowledgeTrusted: true, Hooks: &tn.Hooks{}}) }},
		{"KeepTools", func() { mk(freehand.Options{AcknowledgeTrusted: true, KeepTools: true}) }},
		{"Attach", func() {
			c, err := freehand.Attach(tn.CreateInProcessClient(tn.InProcessOptions{Model: "m", Generate: (&script{steps: []tn.InProcessResponse{say("x")}}).gen}), freehand.Options{AcknowledgeTrusted: true})
			if err != nil {
				t.Fatal(err)
			}
			c.Close()
		}},
	} {
		buf.Reset()
		freehand.SetWarnOutputForTest(&buf)
		tc.run()
		if buf.Len() != 0 {
			t.Fatalf("%s: unexpected notice %q", tc.name, buf.String())
		}
	}
}

// Review item 6: a run whose bridge cannot start gets the KeepTools surface AND
// the KeepTools prompt (with the core skills catalog).
func TestBridgeFailureFallsBackToKeepToolsPrompt(t *testing.T) {
	tk := examplesKit(t, newProbe())
	t.Setenv("TMPDIR", filepath.Join(t.TempDir(), "does-not-exist"))
	for _, tc := range []struct {
		o    freehand.Options
		want string
	}{
		{freehand.Options{}, "HOST\n\n" + freehand.AdapterPrompt + "\n\n" + tk.SkillsPrompt()},
		{freehand.Options{Prompt: "FH"}, "HOST\n\nFH\n\n" + tk.SkillsPrompt()},
		{freehand.Options{HideOtherBuiltins: true}, "HOST\n\n" + freehand.Prompt + "\n\n" + tk.SkillsPrompt()},
	} {
		a := newHarness(t, tc.o)
		_, s := runBash(t, a, tk, nil, "true")
		a.Close()
		if got := systemOf(s.reqs[0]); got != tc.want {
			t.Fatalf("%+v: system\n%q\nwant\n%q", tc.o, got, tc.want)
		}
		names := strings.Join(toolNames(s.reqs[0]), ",")
		if !strings.Contains(names, "files_read_file") || !strings.Contains(names, "skill") || !strings.Contains(names, "history") {
			t.Fatalf("fallback must offer the host tools: %s", names)
		}
	}
}

// Review item 7: the inline/q-file threshold counts bytes; multibyte args of
// every size around it arrive intact and leave no q-file behind.
func TestRequestSizesAroundTheAtomicThreshold(t *testing.T) {
	tk := examplesKit(t, newProbe())
	a := newHarness(t, freehand.Options{})
	defer a.Close()
	var cmds []string
	sizes := []int{10, 150, 200, 250, 400, 2100, 6000} // é = 2 bytes; base64 grows 4/3
	for _, n := range sizes {
		cmds = append(cmds, `tn-tool call files_len '{"data":"`+strings.Repeat("é", n)+`"}'`)
	}
	cmds = append(cmds, `ls "$TOOLNEXUS_BRIDGE"`)
	outs, _ := runBash(t, a, tk, nil, cmds...)
	for i, n := range sizes {
		if outs[i] != fmt.Sprint(2*n) {
			t.Fatalf("%d x é: got %q", n, outs[i])
		}
	}
	if outs[len(sizes)] != "req\ntn-tool\n" {
		t.Fatalf("leftovers in bridge dir: %q", outs[len(sizes)])
	}
}

// Review item 7: the exported prompt texts equal SPEC.md §8D freehand, copied
// verbatim from the spec.
func TestPromptTextsMatchSpecLiterals(t *testing.T) {
	const oneTool = `You have one tool, bash, for a shell-like environment: run commands, write scripts, inspect and edit files. Each call is a fresh process, so keep state in files; set timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.`
	const toolsLine3 = `3 more tools are callable from bash: run tn-tool list to see them, tn-tool help NAME for one's input, and tn-tool call NAME '<json>' to call one.`
	const skills = `Skills (load one with tn-tool call skill '{"name":"NAME"}' before following it):`
	if freehand.OneToolPrompt != oneTool {
		t.Fatal("OneToolPrompt differs from SPEC ONE_TOOL")
	}
	if freehand.ToolsLine(3) != toolsLine3 {
		t.Fatal("ToolsLine differs from SPEC TOOLS_LINE")
	}
	if freehand.SkillsHeader != skills {
		t.Fatal("SkillsHeader differs from SPEC SKILLS")
	}
}

// Spec decision: list/help lines end in "\n"; DESC is the trimmed first line, cut
// to its first 120 code points + "…" only when longer.
func TestListDescTruncationBoundaries(t *testing.T) {
	tk := emptyToolkit(t)
	noop := func(map[string]any, *tn.ToolContext) (tn.ToolResult, error) { return tn.ToolResult{}, nil }
	tk.Register(
		tn.Tool{Name: "a_exact", Source: tn.SourceCustom, Description: "  " + strings.Repeat("é", 120) + "  \nsecond line", Execute: noop},
		tn.Tool{Name: "b_over", Source: tn.SourceCustom, Description: strings.Repeat("é", 121), Execute: noop},
		tn.Tool{Name: "c_empty", Source: tn.SourceCustom, Description: "", Execute: noop},
	)
	outs, _ := runBash(t, nil, tk, nil, "tn-tool list", "tn-tool help c_empty")
	want := "a_exact - " + strings.Repeat("é", 120) + "\n" +
		"b_over - " + strings.Repeat("é", 120) + "…\n" +
		"c_empty - \n"
	if outs[0] != want {
		t.Fatalf("list:\n%q\nwant\n%q", outs[0], want)
	}
	if outs[1] != "c_empty\n\n{}\n" {
		t.Fatalf("help: %q", outs[1])
	}
}

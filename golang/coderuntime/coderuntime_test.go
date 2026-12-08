package coderuntime

import (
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
)

func engines(t *testing.T, fn func(t *testing.T, name string)) {
	for _, name := range []string{"node", "bun"} {
		name := name
		t.Run(name, func(t *testing.T) {
			if _, err := exec.LookPath(name); err != nil {
				t.Skipf("%s not installed", name)
			}
			fn(t, name)
		})
	}
}

func newRT(t *testing.T, name string, mod func(*Config)) (CodeRuntime, Config) {
	t.Helper()
	cfg := Config{StateDir: t.TempDir()}
	if mod != nil {
		mod(&cfg)
	}
	rt, err := New(name, cfg)
	if err != nil {
		var ru *RuntimeUnavailableError
		if errors.As(err, &ru) && ru.Reason != "missing" {
			t.Skipf("engine unusable here: %v", err)
		}
		t.Fatal(err)
	}
	t.Cleanup(func() { rt.Close() })
	return rt, cfg
}

type callLog struct {
	mu    sync.Mutex
	calls []CallInfo
}

func (c *callLog) add(ci CallInfo) { c.mu.Lock(); c.calls = append(c.calls, ci); c.mu.Unlock() }

func stdOps(cl *callLog) []Operation {
	h := func(f func(ctx context.Context, args map[string]any) (any, error)) func(context.Context, CallInfo, map[string]any) (any, error) {
		return func(ctx context.Context, ci CallInfo, a map[string]any) (any, error) { cl.add(ci); return f(ctx, a) }
	}
	return []Operation{
		{Name: "echo", Handler: h(func(_ context.Context, a map[string]any) (any, error) { return a, nil })},
		{Name: "read", Handler: h(func(_ context.Context, a map[string]any) (any, error) { return "content:" + fmt.Sprint(a["path"]), nil })},
		{Name: "slow", Handler: h(func(ctx context.Context, _ map[string]any) (any, error) {
			select {
			case <-time.After(1200 * time.Millisecond):
				return "late", nil
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		})},
		{Name: "ask", Waiting: true, Handler: h(func(ctx context.Context, _ map[string]any) (any, error) {
			time.Sleep(700 * time.Millisecond)
			return "answer", nil
		})},
		{Name: "fail", Handler: h(func(context.Context, map[string]any) (any, error) { return nil, errors.New("boom") })},
	}
}

func TestRuntimeUnavailable(t *testing.T) {
	missing := func(string) (string, error) { return "", errors.New("not on PATH") }
	_, err := New("bun", Config{LookPath: missing})
	var ru *RuntimeUnavailableError
	if !errors.As(err, &ru) || ru.Runtime != "bun" || ru.Reason != "missing" {
		t.Fatalf("want missing bun, got %v", err)
	}
	old := Config{
		LookPath: func(s string) (string, error) { return "/x/" + s, nil },
		Exec:     func(context.Context, string, ...string) ([]byte, error) { return []byte("v16.20.0\n"), nil },
	}
	_, err = New("node", old)
	if !errors.As(err, &ru) || ru.Reason != "too-old" || ru.Version != "16.20.0" || ru.Min != MinVersions["node"] {
		t.Fatalf("want too-old node, got %v (%+v)", err, ru)
	}
	if !strings.Contains(err.Error(), "below the minimum") {
		t.Fatalf("unhelpful message: %v", err)
	}
	broken := Config{
		LookPath: func(s string) (string, error) { return "/x/" + s, nil },
		Exec:     func(context.Context, string, ...string) ([]byte, error) { return nil, errors.New("segfault") },
	}
	if _, err = New("node", broken); !errors.As(err, &ru) || ru.Reason != "broken" {
		t.Fatalf("want broken, got %v", err)
	}
	// auto falls through to bun when node is missing, and names both when neither works
	bunOnly := Config{
		LookPath: func(s string) (string, error) {
			if s == "bun" {
				return "/x/bun", nil
			}
			return "", errors.New("no " + s)
		},
		Exec: func(context.Context, string, ...string) ([]byte, error) { return []byte("1.9.9\n"), nil },
	}
	rt, err := New("auto", bunOnly)
	if err != nil || rt.Name() != "bun" || rt.Version() != "1.9.9" {
		t.Fatalf("auto should pick bun: %v", err)
	}
	if _, err = New("auto", Config{LookPath: missing}); !errors.As(err, &ru) || !strings.Contains(err.Error(), "node") || !strings.Contains(err.Error(), "bun") {
		t.Fatalf("auto error should name both engines: %v", err)
	}
	if _, err = New("deno", Config{}); err == nil || !strings.Contains(err.Error(), "unknown runtime") {
		t.Fatalf("unknown runtime: %v", err)
	}
	if _, err := New("", Config{LookPath: missing}); !errors.As(err, &ru) || ru.Runtime != "auto" {
		t.Fatalf("empty name is auto: %v", err)
	}
}

func TestVersionParse(t *testing.T) {
	for in, want := range map[string][3]int{"v26.7.0": {26, 7, 0}, "1.4.3": {1, 4, 3}, "bun 1.2 (abc)": {1, 2, 0}} {
		if got, ok := parseVersion(in); !ok || got != want {
			t.Errorf("%q: %v %v", in, got, ok)
		}
	}
	if _, ok := parseVersion("garbage"); ok {
		t.Error("garbage parsed")
	}
}

func TestLedgerLifecycleAndRun(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, cfg := newRT(t, name, nil)
		cl := &callLog{}
		s, err := rt.Open(context.Background(), stdOps(cl), SessionOptions{ID: "sess-1"})
		if err != nil {
			t.Fatal(err)
		}
		procs, _ := ListProcs(cfg.StateDir)
		if len(procs) != 1 {
			t.Fatalf("want 1 ledger entry, got %d", len(procs))
		}
		e := procs[0]
		if e.SessionID != "sess-1" || e.HostPid != os.Getpid() || e.Runtime != name || e.RuntimeVersion == "" || e.ProcStart == "" ||
			e.HostStartedAt == "" || e.StartedAt == "" || e.LastSeenAt == "" || !e.ChildAlive || !e.Current {
			t.Fatalf("incomplete entry: %+v", e)
		}
		if _, err := time.Parse(time.RFC3339, e.StartedAt); err != nil || !strings.HasSuffix(e.StartedAt, "Z") {
			t.Fatalf("startedAt not UTC RFC3339: %q", e.StartedAt)
		}
		// the argv tag and env tag make the child recognisable
		out, _ := exec.Command("ps", "-o", "command=", "-p", fmt.Sprint(e.Pid)).Output()
		if !strings.Contains(string(out), "--toolnexus-proc=sess-1") {
			t.Fatalf("child argv not tagged: %q", out)
		}
		if _, err := os.Stat(filepath.Join(cfg.StateDir, "driver-"+DriverSHA256()+".mjs")); err != nil {
			t.Fatalf("driver not written by hash: %v", err)
		}
		r, err := s.Run(context.Background(), "const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]", RunOptions{})
		if err != nil || r.Status != "done" || fmt.Sprint(r.Value) != "[1 2 6]" {
			t.Fatalf("run: %+v %v", r, err)
		}
		r, _ = s.Run(context.Background(), "const r = await ops.read({path:'/x'})\nprint('hi')\nr", RunOptions{})
		if r.Value != "content:/x" || len(r.Events) != 1 || r.Events[0] != "hi" {
			t.Fatalf("persist+ops: %+v", r)
		}
		cl.mu.Lock()
		ci := cl.calls[0]
		cl.mu.Unlock()
		if ci.Session != "sess-1" || ci.Run == "" || ci.Name != "read" {
			t.Fatalf("call not attributed: %+v", ci)
		}
		r, _ = s.Run(context.Background(), "a + b.x + f(10)", RunOptions{})
		if r.Value != float64(23) {
			t.Fatalf("scope not persistent: %+v", r)
		}
		r, _ = s.Run(context.Background(), "let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm", RunOptions{})
		if r.Value != "caught boom" {
			t.Fatalf("op error should be catchable: %+v", r)
		}
		ds, err := s.Check(context.Background(), "await ops.raed({path:'x'})")
		if err != nil || len(ds) != 1 || ds[0].Hint != "read" || ds[0].Line != 1 {
			t.Fatalf("check: %+v %v", ds, err)
		}
		r, _ = s.Run(context.Background(), "await ops.raed({})", RunOptions{})
		if r.Status != "check" || len(r.Diagnostics) != 1 {
			t.Fatalf("run must refuse unknown ops: %+v", r)
		}
		vars, err := s.Vars(context.Background())
		if err != nil || len(vars) < 3 {
			t.Fatalf("vars: %+v %v", vars, err)
		}
		if err := s.Reset(context.Background()); err != nil {
			t.Fatal(err)
		}
		if r, _ = s.Run(context.Background(), "typeof a", RunOptions{}); r.Value == "number" {
			t.Fatalf("reset kept the scope: %+v", r)
		}
		pid := e.Pid
		start := time.Now()
		if err := s.Close(); err != nil {
			t.Fatal(err)
		}
		if time.Since(start) > 1500*time.Millisecond {
			t.Fatalf("clean close took %s (stdin EOF should end the child)", time.Since(start))
		}
		if procs, _ := ListProcs(cfg.StateDir); len(procs) != 0 {
			t.Fatalf("entry survived clean close: %+v", procs)
		}
		if pidAlive(pid) {
			t.Fatal("child still alive after Close")
		}
		if err := s.Close(); err != nil {
			t.Fatalf("Close not idempotent: %v", err)
		}
	})
}

func TestDetachPollAndCancelByHandle(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, _ := newRT(t, name, nil)
		s, err := rt.Open(context.Background(), stdOps(&callLog{}), SessionOptions{})
		if err != nil {
			t.Fatal(err)
		}
		ctx := context.Background()
		s.Run(ctx, "const keep = 41", RunOptions{})
		r, err := s.Run(ctx, "print('start')\nconst v = await ops.slow({})\nprint('end')\nv", RunOptions{Detach: true, DetachAfter: 50 * time.Millisecond})
		if err != nil || !r.Detached || r.Handle == "" {
			t.Fatalf("detach: %+v %v", r, err)
		}
		p, err := s.Poll(ctx, r.Handle, 0)
		if err != nil || p.Done || p.Status != "running" || len(p.Events) != 1 || p.Events[0] != "start" {
			t.Fatalf("poll running: %+v %v", p, err)
		}
		p, err = s.Poll(ctx, r.Handle, 4*time.Second)
		if err != nil || !p.Done || p.Value != "late" || p.Status != "done" || len(p.Events) != 1 || p.Events[0] != "end" {
			t.Fatalf("poll done: %+v %v", p, err)
		}
		// a fast run is not detached
		if r, _ = s.Run(ctx, "1+1", RunOptions{Detach: true, DetachAfter: time.Second}); r.Detached || r.Value != float64(2) {
			t.Fatalf("fast detach: %+v", r)
		}
		// cancel one run by handle: stops it, session and scope survive
		r, _ = s.Run(ctx, "try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')", RunOptions{Detach: true})
		time.Sleep(150 * time.Millisecond)
		ok, err := s.Cancel(ctx, r.Handle)
		if err != nil || !ok {
			t.Fatalf("cancel: %v %v", ok, err)
		}
		p, _ = s.Poll(ctx, r.Handle, time.Second)
		if p.Status != "cancelled" || !p.Done {
			t.Fatalf("after cancel: %+v", p)
		}
		for _, e := range p.Events {
			if e == "caught" || e == "after" {
				t.Fatalf("cancel is catchable/continued: %+v", p)
			}
		}
		if r, _ = s.Run(ctx, "keep + 1", RunOptions{}); r.Value != float64(42) {
			t.Fatalf("session did not survive cancel: %+v", r)
		}
	})
}

func TestTurnContextCancelsRun(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, _ := newRT(t, name, nil)
		s, _ := rt.Open(context.Background(), stdOps(&callLog{}), SessionOptions{})
		s.Run(context.Background(), "const keep = 1", RunOptions{})
		ctx, cancel := context.WithCancel(context.Background())
		time.AfterFunc(200*time.Millisecond, cancel)
		start := time.Now()
		r, err := s.Run(ctx, "await ops.slow({})\n'unreachable'", RunOptions{})
		if !errors.Is(err, context.Canceled) || r.Status != "cancelled" || time.Since(start) > 2*time.Second {
			t.Fatalf("ctx cancel: %+v %v after %s", r, err, time.Since(start))
		}
		if r, _ = s.Run(context.Background(), "keep", RunOptions{}); r.Value != float64(1) {
			t.Fatalf("session lost after ctx cancel: %+v", r)
		}
	})
}

func TestTimeoutKeepsSessionAndWaitingPausesClock(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, _ := newRT(t, name, nil)
		s, _ := rt.Open(context.Background(), stdOps(&callLog{}), SessionOptions{})
		ctx := context.Background()
		s.Run(ctx, "const keep = 5", RunOptions{})
		r, _ := s.Run(ctx, "await ops.ask({})", RunOptions{Timeout: 300 * time.Millisecond})
		if r.Status != "done" || r.Value != "answer" {
			t.Fatalf("waiting op must pause the clock: %+v", r)
		}
		r, err := s.Run(ctx, "await ops.slow({})", RunOptions{Timeout: 300 * time.Millisecond})
		if err != nil || r.Status != "timeout" {
			t.Fatalf("timeout: %+v %v", r, err)
		}
		if r, _ = s.Run(ctx, "keep", RunOptions{}); r.Value != float64(5) {
			t.Fatalf("session did not survive timeout: %+v", r)
		}
	})
}

func TestHostWatchdogKillsSyncLoop(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, cfg := newRT(t, name, func(c *Config) { c.WatchdogGrace = 300 * time.Millisecond; c.ReplyTimeout = time.Second })
		s, _ := rt.Open(context.Background(), stdOps(&callLog{}), SessionOptions{})
		procs, _ := ListProcs(cfg.StateDir)
		pid := procs[0].Pid
		start := time.Now()
		_, err := s.Run(context.Background(), "while(true){}", RunOptions{Timeout: 300 * time.Millisecond})
		var lost *SessionLostError
		if !errors.As(err, &lost) || !lost.Timeout {
			t.Fatalf("want SessionLostError(timeout), got %v", err)
		}
		if d := time.Since(start); d > 5*time.Second {
			t.Fatalf("watchdog too slow: %s", d)
		}
		time.Sleep(200 * time.Millisecond)
		if pidAlive(pid) {
			t.Fatal("wedged child still alive")
		}
		if left, _ := ListProcs(cfg.StateDir); len(left) != 0 {
			t.Fatalf("ledger entry left behind: %+v", left)
		}
		// the session is lost, typed, and stays lost
		if _, err := s.Run(context.Background(), "1", RunOptions{}); !errors.As(err, &lost) {
			t.Fatalf("lost session must stay lost: %v", err)
		}
		s.Close()
		// a fresh session on the same runtime works
		s2, err := rt.Open(context.Background(), nil, SessionOptions{})
		if err != nil {
			t.Fatal(err)
		}
		if r, _ := s2.Run(context.Background(), "2+2", RunOptions{}); r.Value != float64(4) {
			t.Fatalf("fresh session: %+v", r)
		}
	})
}

func TestWatchdogPausesWhileWaiting(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		// limit 200ms + grace 100ms, but a waiting call takes 700ms: must NOT be killed.
		rt, _ := newRT(t, name, func(c *Config) { c.WatchdogGrace = 100 * time.Millisecond })
		s, _ := rt.Open(context.Background(), stdOps(&callLog{}), SessionOptions{})
		r, err := s.Run(context.Background(), "await ops.ask({})", RunOptions{Timeout: 200 * time.Millisecond})
		if err != nil || r.Value != "answer" {
			t.Fatalf("watchdog ignored the paused clock: %+v %v", r, err)
		}
	})
}

func TestSetOperationsKeepsScope(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		rt, _ := newRT(t, name, nil)
		s, _ := rt.Open(context.Background(), nil, SessionOptions{})
		ctx := context.Background()
		s.Run(ctx, "const n = 7", RunOptions{})
		if err := s.SetOperations(ctx, []Operation{{Name: "now", Handler: func(context.Context, CallInfo, map[string]any) (any, error) { return 3, nil }}}); err != nil {
			t.Fatal(err)
		}
		if r, _ := s.Run(ctx, "n + await ops.now({})", RunOptions{}); r.Value != float64(10) {
			t.Fatalf("%+v", r)
		}
	})
}

func TestDriverMatchesCanonical(t *testing.T) {
	canon, err := os.ReadFile(filepath.Join("..", "..", "conformance", "code-runtime", "driver.mjs"))
	if err != nil {
		t.Skip("canonical driver not in this checkout")
	}
	if string(canon) != string(driverSource) {
		t.Fatal("embedded driver differs from conformance/code-runtime/driver.mjs; run scripts/sync-driver.sh")
	}
}

// TestSharedConformance runs conformance/code-runtime/run.mjs against the embedded
// driver, once per engine present.
func TestSharedConformance(t *testing.T) {
	run := filepath.Join("..", "..", "conformance", "code-runtime", "run.mjs")
	if _, err := os.Stat(run); err != nil {
		t.Skip("conformance runner not in this checkout")
	}
	driver, err := EnsureDriver(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	engines(t, func(t *testing.T, name string) {
		if _, err := exec.LookPath("node"); err != nil {
			t.Skip("the runner itself needs node")
		}
		out, err := exec.Command("node", run, name, "--driver", driver).CombinedOutput()
		if err != nil {
			t.Fatalf("conformance on %s failed:\n%s", name, out)
		}
		t.Log(lastLine(string(out)))
	})
}

func lastLine(s string) string {
	s = strings.TrimSpace(s)
	return s[strings.LastIndex(s, "\n")+1:]
}

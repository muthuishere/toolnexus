package coderuntime

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"
)

// TestMain doubles as the fake host: with FAKE_HOST_DIR set the test binary opens a
// real session, prints its child's pid and blocks until it is killed.
func TestMain(m *testing.M) {
	if dir := os.Getenv("FAKE_HOST_DIR"); dir != "" {
		rt, err := New(os.Getenv("FAKE_HOST_ENGINE"), Config{StateDir: dir})
		if err != nil {
			fmt.Println("ERR", err)
			os.Exit(3)
		}
		if _, err := rt.Open(context.Background(), nil, SessionOptions{ID: "fake-host-session"}); err != nil {
			fmt.Println("ERR", err)
			os.Exit(3)
		}
		procs, _ := ListProcs(dir)
		fmt.Println(procs[0].Pid)
		select {}
	}
	os.Exit(m.Run())
}

// orphanSleep starts a sleep that is reparented to init, like a child whose host died.
func orphanSleep(t *testing.T) int {
	t.Helper()
	out, err := exec.Command("sh", "-c", "sleep 300 >/dev/null 2>&1 & echo $!").Output()
	if err != nil {
		t.Skipf("no sh: %v", err)
	}
	pid, _ := strconv.Atoi(strings.TrimSpace(string(out)))
	t.Cleanup(func() { forceKill(pid) })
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

func seed(t *testing.T, dir string, e Entry) {
	t.Helper()
	if e.StartedAt == "" {
		e.StartedAt = time.Now().UTC().Format(time.RFC3339)
	}
	if e.LastSeenAt == "" {
		e.LastSeenAt = e.StartedAt
	}
	if e.SessionID == "" {
		e.SessionID = fmt.Sprint("seed-", e.Pid)
	}
	if err := writeEntry(dir, e); err != nil {
		t.Fatal(err)
	}
}

func waitDead(pid int, within time.Duration) bool {
	for end := time.Now().Add(within); time.Now().Before(end); time.Sleep(20 * time.Millisecond) {
		if !pidAlive(pid) {
			return true
		}
	}
	return !pidAlive(pid)
}

func TestReapKillsOrphanAfterHostDied(t *testing.T) {
	dir := t.TempDir()
	pid := orphanSleep(t)
	ps, err := procStartTime(pid)
	if err != nil {
		t.Fatal(err)
	}
	seed(t, dir, Entry{Pid: pid, ProcStart: ps, HostPid: deadPid(t), HostStartedAt: "2020-01-01T00:00:00Z", Runtime: "node"})
	res, err := reap(dir, 0, true, 300*time.Millisecond)
	if err != nil || len(res) != 1 || res[0].Action != "would-kill" {
		t.Fatalf("dry run: %+v %v", res, err)
	}
	if !pidAlive(pid) {
		t.Fatal("dry run killed the child")
	}
	if l, _ := ListProcs(dir); len(l) != 1 {
		t.Fatal("dry run removed the entry")
	}
	res, _ = reap(dir, 0, false, 300*time.Millisecond)
	if len(res) != 1 || res[0].Action != "killed" {
		t.Fatalf("reap: %+v", res)
	}
	if !waitDead(pid, 3*time.Second) {
		t.Fatal("orphan survived ReapStale")
	}
	if l, _ := ListProcs(dir); len(l) != 0 {
		t.Fatalf("entry not deleted: %+v", l)
	}
}

func TestReapEscalatesToSigkill(t *testing.T) {
	dir := t.TempDir()
	// a child that ignores SIGTERM
	out, err := exec.Command("sh", "-c", "(trap '' TERM; while :; do sleep 1; done) >/dev/null 2>&1 & echo $!").Output()
	if err != nil {
		t.Skip("no sh")
	}
	pid, _ := strconv.Atoi(strings.TrimSpace(string(out)))
	t.Cleanup(func() { forceKill(pid) })
	ps, _ := procStartTime(pid)
	seed(t, dir, Entry{Pid: pid, ProcStart: ps, HostPid: deadPid(t)})
	reap(dir, 0, false, 400*time.Millisecond)
	if !waitDead(pid, 3*time.Second) {
		t.Fatal("SIGTERM-ignoring child not killed after grace")
	}
}

func TestReapPidReuseKillsNothing(t *testing.T) {
	dir := t.TempDir()
	pid := orphanSleep(t) // a live, unrelated process now owns the recorded pid
	seed(t, dir, Entry{Pid: pid, ProcStart: "2001-01-01T00:00:00Z", HostPid: deadPid(t)})
	res, _ := reap(dir, 0, false, 200*time.Millisecond)
	if len(res) != 1 || res[0].Action != "removed" || !res[0].PidReused {
		t.Fatalf("pid reuse: %+v", res)
	}
	time.Sleep(300 * time.Millisecond)
	if !pidAlive(pid) {
		t.Fatal("killed a process whose start time did not match")
	}
	if l, _ := ListProcs(dir); len(l) != 0 {
		t.Fatalf("stale entry kept: %+v", l)
	}
}

func TestReapNeverTouchesCurrentHostOrLiveFreshHosts(t *testing.T) {
	dir := t.TempDir()
	mine := orphanSleep(t)
	mps, _ := procStartTime(mine)
	seed(t, dir, Entry{Pid: mine, ProcStart: mps, HostPid: os.Getpid(), HostStartedAt: hostStartedAt(), SessionID: "mine",
		LastSeenAt: time.Now().Add(-5 * time.Hour).UTC().Format(time.RFC3339)})
	other := orphanSleep(t)
	ops, _ := procStartTime(other)
	pps, _ := procStartTime(os.Getppid())
	seed(t, dir, Entry{Pid: other, ProcStart: ops, HostPid: os.Getppid(), HostStartedAt: pps, SessionID: "live-fresh"})
	res, _ := reap(dir, 0, false, 200*time.Millisecond)
	if len(res) != 0 || !pidAlive(mine) || !pidAlive(other) {
		t.Fatalf("must skip current host and live fresh hosts: %+v", res)
	}
	res, _ = reap(dir, time.Hour, false, 200*time.Millisecond)
	if len(res) != 0 {
		t.Fatalf("a fresh entry is not older than 1h: %+v", res)
	}
	// a live host that stopped refreshing: reaped with --older-than, still never the current host
	seed(t, dir, Entry{Pid: other, ProcStart: ops, HostPid: os.Getppid(), HostStartedAt: pps, SessionID: "live-stale",
		LastSeenAt: time.Now().Add(-3 * time.Hour).UTC().Format(time.RFC3339)})
	res, _ = reap(dir, time.Hour, false, 200*time.Millisecond)
	if len(res) != 1 || res[0].SessionID != "live-stale" || res[0].Action != "killed" {
		t.Fatalf("older-than: %+v", res)
	}
	if !waitDead(other, 3*time.Second) || !pidAlive(mine) {
		t.Fatal("wrong process killed")
	}
}

func TestReapHostPidReuse(t *testing.T) {
	// the host pid is alive (it is us) but its recorded start time is not ours: that
	// host is dead, its child is reaped.
	dir := t.TempDir()
	pid := orphanSleep(t)
	ps, _ := procStartTime(pid)
	seed(t, dir, Entry{Pid: pid, ProcStart: ps, HostPid: os.Getpid(), HostStartedAt: "1999-01-01T00:00:00Z"})
	res, _ := reap(dir, 0, false, 200*time.Millisecond)
	if len(res) != 1 || res[0].Action != "killed" {
		t.Fatalf("%+v", res)
	}
}

func TestQuietSweepAtCreation(t *testing.T) {
	dir := t.TempDir()
	pid := orphanSleep(t)
	ps, _ := procStartTime(pid)
	seed(t, dir, Entry{Pid: pid, ProcStart: ps, HostPid: deadPid(t)})
	SweepQuiet(dir)
	if !waitDead(pid, 3*time.Second) {
		t.Fatal("quiet sweep left an orphan")
	}
}

func TestKilledHostChildExitsAndEntryIsReaped(t *testing.T) {
	engines(t, func(t *testing.T, name string) {
		dir := t.TempDir()
		host := exec.Command(os.Args[0])
		host.Env = append(os.Environ(), "FAKE_HOST_DIR="+dir, "FAKE_HOST_ENGINE="+name)
		out, _ := host.StdoutPipe()
		if err := host.Start(); err != nil {
			t.Fatal(err)
		}
		line, _ := bufio.NewReader(out).ReadString('\n')
		pid, err := strconv.Atoi(strings.TrimSpace(line))
		if err != nil {
			host.Process.Kill()
			t.Fatalf("fake host said %q", line)
		}
		t.Cleanup(func() { forceKill(pid) })
		_ = host.Process.Kill() // SIGKILL: no clean close
		_, _ = host.Process.Wait()
		// primary defence: the driver exits when its stdin closes
		if !waitDead(pid, 5*time.Second) {
			t.Fatal("child outlived its SIGKILLed host")
		}
		// backstop: the entry is still there, marked stale, and the sweep drops it
		l, _ := ListProcs(dir)
		if len(l) != 1 || l[0].HostAlive || l[0].ChildAlive {
			t.Fatalf("expected one stale entry: %+v", l)
		}
		res, _ := ReapStale(dir, 0, false)
		if len(res) != 1 || res[0].Action != "removed" {
			t.Fatalf("sweep: %+v", res)
		}
	})
}

func TestStateDirResolution(t *testing.T) {
	t.Setenv("TOOLNEXUS_STATE_DIR", "/x/state")
	if StateDir() != "/x/state" || ProcsDir("") != "/x/state/procs" {
		t.Fatalf("%s %s", StateDir(), ProcsDir(""))
	}
	t.Setenv("TOOLNEXUS_STATE_DIR", "")
	t.Setenv("XDG_STATE_HOME", "/xdg")
	if got := StateDir(); got != "/xdg/toolnexus" && !strings.Contains(got, "toolnexus") {
		t.Fatalf("%s", got)
	}
}

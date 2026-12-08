package main

import (
	"bytes"
	"encoding/json"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/muthuishere/toolnexus/golang/coderuntime"
)

func TestProcsListAndReap(t *testing.T) {
	dir := t.TempDir()
	run := func(args ...string) (int, string, string) {
		var o, e bytes.Buffer
		code := procsCmd(append(args, "--state-dir", dir), &o, &e)
		return code, o.String(), e.String()
	}
	if code, out, _ := run("list"); code != 0 || !strings.Contains(out, "no tracked processes") {
		t.Fatalf("empty list: %d %q", code, out)
	}
	if code := procsCmd(nil, &bytes.Buffer{}, &bytes.Buffer{}); code != 2 {
		t.Fatalf("no verb should be usage: %d", code)
	}
	// seed one orphan: a sleep reparented to init, recorded against a dead host
	out, err := exec.Command("sh", "-c", "sleep 300 >/dev/null 2>&1 & echo $!").Output()
	if err != nil {
		t.Skip("no sh")
	}
	pid, _ := strconv.Atoi(strings.TrimSpace(string(out)))
	defer exec.Command("kill", "-9", strconv.Itoa(pid)).Run()
	dead := exec.Command("true")
	_ = dead.Run()
	psOut, _ := exec.Command("ps", "-o", "lstart=", "-p", strconv.Itoa(pid)).Output()
	start, err := time.ParseInLocation("Mon Jan 2 15:04:05 2006", strings.Join(strings.Fields(string(psOut)), " "), time.Local)
	if err != nil {
		t.Skipf("unparseable ps output: %v", err)
	}
	e := coderuntime.Entry{Pid: pid, StartedAt: time.Now().UTC().Format(time.RFC3339), ProcStart: start.UTC().Format(time.RFC3339),
		HostPid: dead.Process.Pid, HostStartedAt: "2020-01-01T00:00:00Z", Runtime: "node", RuntimeVersion: "1.0.0", SessionID: "cli-test",
		LastSeenAt: time.Now().UTC().Format(time.RFC3339)}
	b, _ := json.Marshal(e)
	if err := os.MkdirAll(coderuntime.ProcsDir(dir), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(coderuntime.ProcsDir(dir)+"/cli-test.json", b, 0o644); err != nil {
		t.Fatal(err)
	}
	if code, out, _ := run("list"); code != 0 || !strings.Contains(out, "cli-test") || !strings.Contains(out, "dead") {
		t.Fatalf("list: %d %q", code, out)
	}
	if code, out, _ := run("reap", "--older-than", "1h", "--dry-run"); code != 0 || !strings.Contains(out, "would-kill") {
		t.Fatalf("dry-run: %d %q", code, out)
	}
	if exec.Command("kill", "-0", strconv.Itoa(pid)).Run() != nil {
		t.Fatal("dry-run killed the process")
	}
	var js bytes.Buffer
	if code := procsCmd([]string{"reap", "--json", "--state-dir", dir}, &js, &bytes.Buffer{}); code != 0 || !strings.Contains(js.String(), `"action": "killed"`) {
		t.Fatalf("reap: %d %s", code, js.String())
	}
	for i := 0; i < 100 && exec.Command("kill", "-0", strconv.Itoa(pid)).Run() == nil; i++ {
		time.Sleep(30 * time.Millisecond)
	}
	if exec.Command("kill", "-0", strconv.Itoa(pid)).Run() == nil {
		t.Fatal("orphan survived 'toolnexus procs reap'")
	}
	if code, out, _ := run("list"); code != 0 || !strings.Contains(out, "no tracked") {
		t.Fatalf("after reap: %q", out)
	}
	if code, _, _ := run("bogus"); code != 2 {
		t.Fatal("unknown verb")
	}
}

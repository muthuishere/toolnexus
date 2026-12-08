package coderuntime

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// Entry is one ledger file: a runtime child this host started. It is written before
// the child runs its first script and removed when the child is closed, so a file
// that outlives its host marks a child that may need reaping.
type Entry struct {
	Pid            int    `json:"pid"`
	StartedAt      string `json:"startedAt"`
	ProcStart      string `json:"procStart"`
	HostPid        int    `json:"hostPid"`
	HostStartedAt  string `json:"hostStartedAt"`
	Runtime        string `json:"runtime"`
	RuntimeVersion string `json:"runtimeVersion"`
	SessionID      string `json:"sessionId"`
	LastSeenAt     string `json:"lastSeenAt"`
}

// ProcInfo is a ledger entry plus what is true of it right now.
type ProcInfo struct {
	Entry
	Path string `json:"-"`
	// Current is true for children of this very host process.
	Current    bool `json:"current"`
	HostAlive  bool `json:"hostAlive"`
	ChildAlive bool `json:"childAlive"`
	// PidReused is true when the child's pid is live but its start time differs.
	PidReused bool `json:"pidReused"`
}

var hostStart struct {
	once sync.Once
	v    string
}

// hostStartedAt is this process's OS start time in the same format as ProcStart.
func hostStartedAt() string {
	hostStart.once.Do(func() { hostStart.v, _ = procStartTime(os.Getpid()) })
	return hostStart.v
}

func entryPath(stateDir, sessionID string) string {
	return filepath.Join(ProcsDir(stateDir), sanitize(sessionID)+".json")
}

func sanitize(s string) string {
	return strings.Map(func(r rune) rune {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_' || r == '.' {
			return r
		}
		return '_'
	}, s)
}

func writeEntry(stateDir string, e Entry) error {
	if err := os.MkdirAll(ProcsDir(stateDir), 0o755); err != nil {
		return err
	}
	b, err := json.MarshalIndent(e, "", "  ")
	if err != nil {
		return err
	}
	return atomicWrite(entryPath(stateDir, e.SessionID), b, 0o644)
}

func removeEntry(stateDir, sessionID string) { _ = os.Remove(entryPath(stateDir, sessionID)) }

func readEntry(path string) (Entry, error) {
	var e Entry
	b, err := os.ReadFile(path)
	if err != nil {
		return e, err
	}
	err = json.Unmarshal(b, &e)
	if err == nil && e.Pid <= 0 {
		err = fmt.Errorf("entry has no pid")
	}
	return e, err
}

func info(path string, e Entry) ProcInfo {
	pi := ProcInfo{Entry: e, Path: path}
	pi.Current = e.HostPid == os.Getpid() && (e.HostStartedAt == "" || hostStartedAt() == "" || e.HostStartedAt == hostStartedAt())
	pi.HostAlive = hostAlive(e)
	if pidAlive(e.Pid) {
		pi.ChildAlive = true
		// The child counts as ours only when its live start time matches; an
		// unreadable start time cannot be verified, so it is never killed.
		if cur, err := procStartTime(e.Pid); err != nil || e.ProcStart == "" || cur != e.ProcStart {
			pi.ChildAlive = false
			pi.PidReused = err == nil
		}
	}
	return pi
}

func hostAlive(e Entry) bool {
	if !pidAlive(e.HostPid) {
		return false
	}
	if e.HostStartedAt == "" {
		return true
	}
	cur, err := procStartTime(e.HostPid)
	return err != nil || cur == e.HostStartedAt
}

// ListProcs reads the ledger under stateDir ("" = StateDir()).
func ListProcs(stateDir string) ([]ProcInfo, error) {
	dir := ProcsDir(stateDir)
	ents, err := os.ReadDir(dir)
	if os.IsNotExist(err) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var out []ProcInfo
	for _, de := range ents {
		if de.IsDir() || !strings.HasSuffix(de.Name(), ".json") {
			continue
		}
		p := filepath.Join(dir, de.Name())
		e, err := readEntry(p)
		if err != nil {
			continue
		}
		out = append(out, info(p, e))
	}
	sort.Slice(out, func(i, j int) bool { return out[i].StartedAt < out[j].StartedAt })
	return out, nil
}

// ReapResult is what ReapStale did (or would do) with one entry.
type ReapResult struct {
	ProcInfo
	// Action is one of: killed, would-kill, removed, would-remove (child gone, pid
	// reused or start time unverifiable: nothing killed).
	Action string `json:"action"`
	Reason string `json:"reason"`
}

// ReapStale kills children whose host is dead, or whose entry has not been refreshed
// for longer than olderThan (0 = only dead hosts). It never touches this host's own
// children. A child is killed only when the live process's start time equals the
// recorded procStart; on mismatch (pid reuse) or when the process is gone, the entry
// is just removed. Kill is SIGTERM, then SIGKILL after grace.
func ReapStale(stateDir string, olderThan time.Duration, dryRun bool) ([]ReapResult, error) {
	return reap(stateDir, olderThan, dryRun, 2*time.Second)
}

func reap(stateDir string, olderThan time.Duration, dryRun bool, grace time.Duration) ([]ReapResult, error) {
	procs, err := ListProcs(stateDir)
	if err != nil {
		return nil, err
	}
	var out []ReapResult
	for _, p := range procs {
		if p.Current {
			continue
		}
		stale, reason := false, ""
		switch {
		case !p.HostAlive:
			stale, reason = true, "host is dead"
		case olderThan > 0:
			if t, err := time.Parse(time.RFC3339, p.LastSeenAt); err != nil || time.Since(t) > olderThan {
				stale, reason = true, "not seen for over "+olderThan.String()
			}
		}
		if !stale {
			continue
		}
		r := ReapResult{ProcInfo: p, Reason: reason}
		kill := false
		switch {
		case p.PidReused:
			r.Reason = reason + "; pid now belongs to another process (start time differs), nothing killed"
		case !p.ChildAlive:
			r.Reason = reason + "; child already gone or not verifiable"
		default:
			kill = true
		}
		switch {
		case kill && dryRun:
			r.Action = "would-kill"
		case kill:
			r.Action = "killed"
			killGracefully(p.Pid, grace)
		case dryRun:
			r.Action = "would-remove"
		default:
			r.Action = "removed"
		}
		if !dryRun {
			_ = os.Remove(p.Path)
		}
		out = append(out, r)
	}
	return out, nil
}

// killGracefully sends SIGTERM (os.Kill on Windows), waits up to grace, then SIGKILL.
func killGracefully(pid int, grace time.Duration) {
	terminate(pid)
	deadline := time.Now().Add(grace)
	for time.Now().Before(deadline) {
		if !pidAlive(pid) {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	forceKill(pid)
}

// SweepQuiet is the sweep run at client creation: dead hosts only, errors ignored.
func SweepQuiet(stateDir string) { _, _ = ReapStale(stateDir, 0, false) }

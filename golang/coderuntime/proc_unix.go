//go:build !windows

package coderuntime

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
)

// procStartTime is the OS start time of pid, normalised to RFC 3339 UTC, from
// `ps -o lstart=` (LC_ALL=C; second resolution; the same call is used to record and
// to verify, so the two always compare like for like).
func procStartTime(pid int) (string, error) {
	cmd := exec.Command("ps", "-o", "lstart=", "-p", fmt.Sprint(pid))
	cmd.Env = append(os.Environ(), "LC_ALL=C", "LANG=C")
	b, err := cmd.Output()
	if err != nil {
		return "", err
	}
	s := strings.Join(strings.Fields(string(b)), " ")
	if s == "" {
		return "", errors.New("no such process")
	}
	if t, err := time.ParseInLocation("Mon Jan 2 15:04:05 2006", s, time.Local); err == nil {
		return t.UTC().Format(time.RFC3339), nil
	}
	return s, nil
}

func pidAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	err := syscall.Kill(pid, 0)
	return err == nil || errors.Is(err, syscall.EPERM)
}

func terminate(pid int) { _ = syscall.Kill(pid, syscall.SIGTERM) }
func forceKill(pid int) { _ = syscall.Kill(pid, syscall.SIGKILL) }

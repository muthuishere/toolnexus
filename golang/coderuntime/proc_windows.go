//go:build windows

package coderuntime

import (
	"errors"
	"os"
)

// procStartTime is unsupported on Windows (unverified platform): without a start time
// the reaper removes entries but never kills.
func procStartTime(pid int) (string, error) {
	return "", errors.New("process start time unsupported on windows")
}

func pidAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	p, err := os.FindProcess(pid)
	if err != nil {
		return false
	}
	_ = p.Release()
	return true
}

func terminate(pid int) {}
func forceKill(pid int) {}

//go:build windows

package freehand

import (
	"os/exec"
	"time"
)

// confine on Windows only kills the shell itself (no process groups); unverified
// on Windows, see the CHANGELOG.
func confine(cmd *exec.Cmd) { cmd.WaitDelay = 2 * time.Second }

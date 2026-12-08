//go:build !windows

package freehand

import (
	"os/exec"
	"syscall"
	"time"
)

// confine puts the shell in its own process group and, on cancel, kills the whole
// group, so a cancelled turn also stops the children the shell started (a plain
// CommandContext kill only reaches the shell and leaves `sleep` holding the pipe).
func confine(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = 2 * time.Second
}

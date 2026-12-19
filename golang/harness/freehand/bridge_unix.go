//go:build !windows

package freehand

import (
	"context"
	"errors"
	"os"
	"syscall"
	"time"
)

// openRequestFIFO makes the request FIFO and opens it read-write, so the reader
// never sees EOF between writers. The fd is non-blocking, so the runtime poller
// owns it and Close unblocks a pending read.
func openRequestFIFO(path string) (*os.File, error) {
	if err := syscall.Mkfifo(path, 0o600); err != nil {
		return nil, err
	}
	return os.OpenFile(path, os.O_RDWR, 0)
}

// writeReply opens tn-tool's reply FIFO without blocking (retrying until the script
// has opened its end, or ctx ends: a killed tn-tool never does) and writes the
// reply. The path is removed afterwards, so a killed script leaves nothing behind.
func writeReply(ctx context.Context, path string, data []byte) {
	defer os.Remove(path)
	fi, err := os.Lstat(path)
	if err != nil || fi.Mode()&os.ModeNamedPipe == 0 {
		return
	}
	var fd int
	for delay := time.Millisecond; ; {
		fd, err = syscall.Open(path, syscall.O_WRONLY|syscall.O_NONBLOCK|syscall.O_CLOEXEC|syscall.O_NOFOLLOW, 0)
		if err == nil {
			break
		}
		if !errors.Is(err, syscall.ENXIO) && !errors.Is(err, syscall.EINTR) {
			return
		}
		t := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			t.Stop()
			return
		case <-t.C:
		}
		if delay < 50*time.Millisecond {
			delay *= 2
		}
	}
	f := os.NewFile(uintptr(fd), path) // non-blocking fd: poller-backed, deadlines work
	defer f.Close()
	stop := context.AfterFunc(ctx, func() { _ = f.SetWriteDeadline(time.Now()) })
	defer stop()
	_, _ = f.Write(data)
}

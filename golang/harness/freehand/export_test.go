package freehand

import (
	"io"
	"sync"
)

// SetWarnOutputForTest redirects the one-time stderr notices and re-arms them.
func SetWarnOutputForTest(w io.Writer) (restore func()) {
	old := warnOut
	warnOut, warned, hooksWarned = w, sync.Once{}, sync.Once{}
	return func() { warnOut = old }
}

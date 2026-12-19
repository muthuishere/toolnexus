//go:build windows

package freehand

import (
	"context"
	"errors"
	"os"
)

var errNoBridge = errors.New("toolnexus/freehand: the tn-tool bridge needs a POSIX shell and named pipes (unsupported on Windows)")

func openRequestFIFO(string) (*os.File, error) { return nil, errNoBridge }

func writeReply(context.Context, string, []byte) {}

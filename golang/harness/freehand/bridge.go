package freehand

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// tnToolScript is the bridge command freehand's bash finds on PATH. It is POSIX sh
// and needs only mkfifo, cat, rm and base64. Protocol (SPEC §8D freehand): it
// writes ONE line "<reply fifo>\t<base64(request json)>" (or "\t@<file>" for a
// request whose line would exceed 512 bytes) to $TOOLNEXUS_BRIDGE/req, then reads the
// reply fifo: a status line ("ok", "err" or "exit N"), then the output bytes.
const tnToolScript = `#!/bin/sh
# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.
LC_ALL=C
export LC_ALL
usage() {
	printf '%s\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2
	exit 2
}
dir=${TOOLNEXUS_BRIDGE:-}
if [ -z "$dir" ] || [ ! -p "$dir/req" ]; then
	printf '%s\n' 'tn-tool: no tool bridge in this shell' >&2
	exit 2
fi
parent=${TOOLNEXUS_CALL_ID:-}
case $parent in *[\"\\]*) parent= ;; esac
run=${TOOLNEXUS_RUN:-}
case $run in *[!0-9a-f]*) run= ;; esac
op=${1:-}
name=
case $op in
list) [ $# -le 2 ] || usage; name=${2:-} ;;
help) [ $# -eq 2 ] || usage; name=$2 ;;
call) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;
*) usage ;;
esac
if [ "$op" != list ] || [ -n "$name" ]; then
	case $name in
	'' | *[!A-Za-z0-9_.:-]*)
		printf 'tn-tool: unknown tool %s\n' "$name" >&2
		exit 2
		;;
	esac
fi
req='{"op":"'$op'","parent":"'$parent'","run":"'$run'"'
req=$req',"name":"'$name'"'
if [ "$op" = call ]; then
	args=${3:-}
	[ -n "$args" ] || args='{}'
	req=$req',"args":'$args
fi
req=$req'}'
r=$dir/r.$$.1
q=
trap 'rm -f "$r" ${q:+"$q"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
rm -f "$r"
mkfifo -m 600 "$r" || exit 2
b=$(printf '%s' "$req" | base64) || exit 2
nl='
'
oifs=$IFS
IFS=$nl
set -f
set -- $b
IFS=
b="$*"
IFS=$oifs
set +f
line="$r	$b"
# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,
# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)
if [ ${#line} -gt 511 ]; then
	q=$dir/q.$$.1
	(umask 077 && printf '%s' "$req" >"$q") || exit 2
	line="$r	@$q"
fi
printf '%s\n' "$line" >"$dir/req" || exit 2
exec 3<"$r"
st=
IFS= read -r st <&3
case $st in
ok) cat <&3; code=0 ;;
err) cat <&3; code=1 ;;
'exit '*) cat <&3 >&2; code=${st#exit } ;;
*) printf '%s\n' 'tn-tool: no reply from the host' >&2; code=2 ;;
esac
exec 3<&-
exit "$code"
`

// bridgeRun is what one bash command may reach: the toolkit of the run that owns
// it, its bridged tools, its cancellation and its call id (the parent of every
// bridged call it makes).
type bridgeRun struct {
	ctx    context.Context
	set    *toolSet
	parent string
	// save stores a bridged tool's non-text parts and returns their announcement
	// lines (nil: parts are not saved).
	save func([]tn.ContentPart) []string
}

// toolSet is the bridged tools of one run.
type toolSet struct {
	base  *tn.Toolkit
	byKey map[string]tn.Tool
	names []string // code-point order
}

func newToolSet(base *tn.Toolkit, tools []tn.Tool) *toolSet {
	s := &toolSet{base: base, byKey: map[string]tn.Tool{}}
	for _, t := range tools {
		if _, dup := s.byKey[t.Name]; dup {
			continue
		}
		s.byKey[t.Name] = t
		s.names = append(s.names, t.Name)
	}
	sort.Strings(s.names) // byte-wise == code-point order
	return s
}

// bridge is the host end of tn-tool: a private directory holding the script and
// the request FIFO, and a reader goroutine that serves requests until Close.
type bridge struct {
	dir     string
	req     *os.File
	ctx     context.Context
	cancel  context.CancelFunc
	readers chan struct{} // closed when the reader goroutine has exited
	wg      sync.WaitGroup
	mu      sync.Mutex
	runs    map[string]*bridgeRun
	seq     *atomic.Int64
	hooks   func(context.Context) *tn.Hooks
}

func startBridge(seq *atomic.Int64, hooks func(context.Context) *tn.Hooks) (*bridge, error) {
	tmp, err := os.MkdirTemp("", "toolnexus-freehand-")
	if err != nil {
		return nil, err
	}
	// a TMPDIR like /tmp//x or a relative one must not make every reply path
	// fail the inDir check: keep the directory absolute and clean
	dir, err := filepath.Abs(tmp)
	if err != nil {
		_ = os.RemoveAll(tmp)
		return nil, err
	}
	fail := func(err error) (*bridge, error) { _ = os.RemoveAll(dir); return nil, err }
	if err := os.Chmod(dir, 0o700); err != nil {
		return fail(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "tn-tool"), []byte(tnToolScript), 0o700); err != nil {
		return fail(err)
	}
	req, err := openRequestFIFO(filepath.Join(dir, "req"))
	if err != nil {
		return fail(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	b := &bridge{dir: dir, req: req, ctx: ctx, cancel: cancel, readers: make(chan struct{}),
		runs: map[string]*bridgeRun{}, seq: seq, hooks: hooks}
	go b.read()
	return b, nil
}

// enter registers one bash command and returns its token and the env it needs;
// leave must be called when the command has finished.
func (b *bridge) enter(ctx context.Context, set *toolSet, parent string, save func([]tn.ContentPart) []string) (token string, leave func()) {
	var raw [16]byte
	_, _ = rand.Read(raw[:])
	token = hex.EncodeToString(raw[:])
	b.mu.Lock()
	b.runs[token] = &bridgeRun{ctx: ctx, set: set, parent: parent, save: save}
	b.mu.Unlock()
	return token, func() {
		b.mu.Lock()
		delete(b.runs, token)
		b.mu.Unlock()
	}
}

func (b *bridge) read() {
	defer close(b.readers)
	r := bufio.NewReader(b.req)
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return
		}
		b.wg.Add(1) // after Close began, dispatch answers "bridge closed"

		go b.handle(strings.TrimSuffix(line, "\n"))
	}
}

// drainWindow is how long Close keeps reading request lines already written (they
// are answered "bridge closed") before it closes the request FIFO.
const drainWindow = 150 * time.Millisecond

// close cancels in-flight calls, then atomically replaces the request FIFO with a
// symlink that cannot be opened (tn-tool/closed: a path through a regular file),
// so a tn-tool that has not opened req yet fails at once. Merely unlinking req is
// not enough: the script's `>` would create a regular file there, its write would
// succeed and it would wait forever on its reply FIFO. Lines already written are
// read for drainWindow and answered "bridge closed"; a writer that opened req
// earlier but writes after the host's end is closed gets EPIPE. Then every handler
// is waited for and the directory removed. Call once.
func (b *bridge) close() error {
	b.cancel()
	req, tomb := filepath.Join(b.dir, "req"), filepath.Join(b.dir, "req.closed")
	if os.Symlink("tn-tool/closed", tomb) != nil || os.Rename(tomb, req) != nil {
		_ = os.Remove(req)
	}
	if err := b.req.SetReadDeadline(time.Now().Add(drainWindow)); err != nil {
		_ = b.req.Close() // not pollable: stop reading now
	}
	<-b.readers
	_ = b.req.Close()
	b.wg.Wait()
	var err error
	for i := 0; i < 3; i++ { // a dying tn-tool may still be removing its reply FIFO
		if err = os.RemoveAll(b.dir); err == nil {
			return nil
		}
		time.Sleep(10 * time.Millisecond)
	}
	return err
}

// inDir reports whether p names a direct child of the bridge dir with prefix.
func (b *bridge) inDir(p, prefix string) bool {
	return filepath.Clean(filepath.Dir(p)) == b.dir && strings.HasPrefix(filepath.Base(p), prefix)
}

func (b *bridge) handle(line string) {
	defer b.wg.Done()
	replyPath, payload, ok := strings.Cut(line, "\t")
	if !ok || !b.inDir(replyPath, "r.") {
		return // no reply path we may write to
	}
	var body []byte
	var err error
	if strings.HasPrefix(payload, "@") {
		qp := payload[1:]
		if !b.inDir(qp, "q.") {
			err = fmt.Errorf("bad request file")
		} else if fi, e := os.Lstat(qp); e != nil || !fi.Mode().IsRegular() {
			err = fmt.Errorf("bad request file")
		} else {
			body, err = os.ReadFile(qp)
			_ = os.Remove(qp)
		}
	} else {
		body, err = base64.StdEncoding.DecodeString(payload)
	}
	status, out := "exit 2", "tn-tool: bad request\n"
	var run *bridgeRun
	if err == nil {
		run, status, out = b.dispatch(body)
	}
	ctx, cancel := b.replyContext(run)
	defer cancel()
	writeReply(ctx, replyPath, []byte(status+"\n"+out))
}

// closeGrace is how long, after Close, a handler still tries to hand tn-tool its
// reply (so a live tn-tool exits instead of waiting on its reply FIFO).
const closeGrace = 2 * time.Second

// replyContext bounds how long the host waits for tn-tool to open its reply FIFO:
// the bash command's own context (cancel, timeout; a killed tn-tool never opens
// it), and closeGrace after Close. A request naming no live command gets a few
// seconds.
func (b *bridge) replyContext(run *bridgeRun) (context.Context, context.CancelFunc) {
	var ctx context.Context
	var cancel context.CancelFunc
	if run != nil {
		ctx, cancel = context.WithCancel(run.ctx)
	} else {
		ctx, cancel = context.WithTimeout(context.Background(), 5*time.Second)
	}
	var timer *time.Timer
	var tmu sync.Mutex
	stop := context.AfterFunc(b.ctx, func() {
		tmu.Lock()
		timer = time.AfterFunc(closeGrace, cancel)
		tmu.Unlock()
	})
	return ctx, func() {
		stop()
		tmu.Lock()
		if timer != nil {
			timer.Stop()
		}
		tmu.Unlock()
		cancel()
	}
}

// closedReply is the answer to a request after Close began.
const closedReply = "tn-tool: bridge closed\n"

// hookError is a hook's error on a bridged call: non-fatal, reported by tn-tool.
type hookError struct{ err error }

func (e hookError) Error() string { return e.err.Error() }

// errPending marks a result that suspended (§10): not supported through the bridge.
var errPending = fmt.Errorf("pending")

const usageLine = "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]"

// dispatch runs one request and returns the reply status line and output.
func (b *bridge) dispatch(body []byte) (*bridgeRun, string, string) {
	// The script puts "args" last and its value raw (the model's text); split it
	// off so a malformed value is reported as such and not as a bad request.
	s := string(body)
	rawArgs, hasArgs := "", false
	if i := strings.Index(s, `,"args":`); i >= 0 && strings.HasSuffix(s, "}") {
		rawArgs, s, hasArgs = s[i+len(`,"args":`):len(s)-1], s[:i]+"}", true
	}
	var env struct {
		Op, Name, Parent, Run string
	}
	if err := json.Unmarshal([]byte(s), &env); err != nil {
		return nil, "exit 2", usageLine + "\n"
	}
	if b.ctx.Err() != nil {
		return nil, "err", closedReply
	}
	b.mu.Lock()
	run := b.runs[env.Run]
	b.mu.Unlock()
	if run == nil {
		return nil, "exit 2", "tn-tool: no tool bridge in this shell\n"
	}
	set := run.set
	unknown := func() (*bridgeRun, string, string) {
		return run, "exit 2", "tn-tool: unknown tool " + env.Name + "\n"
	}
	switch env.Op {
	case "list":
		var sb strings.Builder
		for _, n := range set.names {
			if !strings.HasPrefix(n, env.Name) {
				continue
			}
			sb.WriteString(n + " - " + listDesc(set.byKey[n].Description) + "\n")
		}
		return run, "ok", sb.String()
	case "help":
		t, ok := set.byKey[env.Name]
		if !ok {
			return unknown()
		}
		return run, "ok", t.Name + "\n" + t.Description + "\n" + compactJSON(t.InputSchema) + "\n"
	case "call":
		t, ok := set.byKey[env.Name]
		if !ok {
			return unknown()
		}
		args := map[string]any{}
		if hasArgs {
			var v any
			if err := json.Unmarshal([]byte(rawArgs), &v); err != nil {
				return run, "exit 2", "tn-tool: invalid JSON arguments: " + err.Error() + "\n"
			}
			m, ok := v.(map[string]any)
			if !ok {
				return run, "exit 2", "tn-tool: invalid JSON arguments: not a JSON object\n"
			}
			args = m
		}
		res, err := b.call(run, t, args)
		var he hookError
		switch {
		case b.ctx.Err() != nil:
			return run, "err", closedReply
		case err == errPending:
			return run, "exit 1", "tn-tool: " + t.Name + " needs host input and cannot run from bash\n"
		case errors.As(err, &he):
			return run, "exit 1", "tn-tool: hook error: " + he.Error() + "\n"
		case err != nil:
			return run, "err", err.Error()
		}
		out := withPartLines(res.Output, run, res.Parts)
		if res.IsError {
			return run, "err", out
		}
		return run, "ok", out
	}
	return run, "exit 2", usageLine + "\n"
}

// call runs one bridged call the way the client loop runs a model tool call:
// BeforeTool (the host's permission gate: it may deny, answer or rewrite args),
// execute (ToolContext.CallID = the bridged id), AfterTool. Its id is <parent>.<n>
// and ParentID is the bash call id. It is cancelled with the bash command and by
// Close. A hook error comes back as hookError (non-fatal); a suspension as
// errPending, without AfterTool. No tool metric is emitted.
func (b *bridge) call(run *bridgeRun, t tn.Tool, args map[string]any) (tn.ToolResult, error) {
	ctx, cancel := context.WithCancel(run.ctx)
	defer cancel()
	stop := context.AfterFunc(b.ctx, cancel)
	defer stop()
	id := fmt.Sprintf("%s.%d", run.parent, b.seq.Add(1))
	h := b.hooks(run.ctx)
	if h != nil && h.BeforeTool != nil {
		ov, err := h.BeforeTool(ctx, tn.BeforeToolEvent{Name: t.Name, Args: args, ID: id, ParentID: run.parent, Hints: t.Hints})
		if err != nil {
			return tn.ToolResult{}, hookError{err}
		}
		if ov != nil {
			if ov.Result != nil {
				return *ov.Result, nil // denied or answered by the gate; the tool does not run
			}
			if ov.Args != nil {
				args = ov.Args
			}
		}
	}
	cur, ok := run.set.base.Get(t.Name)
	if !ok || cur.Execute == nil {
		return tn.ToolResult{Output: "Unknown tool: " + t.Name, IsError: true}, nil
	}
	if args == nil {
		args = map[string]any{}
	}
	res, err := safeExecute(cur, args, &tn.ToolContext{Ctx: ctx, CallID: id})
	if err != nil {
		return res, err
	}
	if tn.PendingOf(res) != nil {
		return res, errPending
	}
	if h != nil && h.AfterTool != nil {
		ov, err := h.AfterTool(ctx, tn.AfterToolEvent{Name: t.Name, Args: args, Result: res, ID: id, ParentID: run.parent})
		if err != nil {
			return res, hookError{err}
		}
		if ov != nil && ov.Result != nil {
			res = *ov.Result
		}
	}
	return res, nil
}

// safeExecute runs a tool and turns a panic into an error result, so one bad
// tool cannot take the host process down from the bridge's handler goroutine
// (and leave tn-tool blocked on its reply pipe).
func safeExecute(t tn.Tool, args map[string]any, tc *tn.ToolContext) (res tn.ToolResult, err error) {
	defer func() {
		if r := recover(); r != nil {
			res, err = tn.ToolResult{Output: fmt.Sprintf("tool %s panicked: %v", t.Name, r), IsError: true}, nil
		}
	}()
	return t.Execute(args, tc)
}

// listDesc is the first description line, trimmed, capped at 120 code points
// with "…" appended only when cut.
func listDesc(d string) string {
	first, _, _ := strings.Cut(d, "\n")
	first = strings.TrimSpace(first)
	if r := []rune(first); len(r) > 120 {
		return string(r[:120]) + "…"
	}
	return first
}

// compactJSON is v as compact JSON with sorted keys (Go maps marshal sorted) and
// no HTML escaping; a nil schema is {}.
func compactJSON(v tn.JSONSchema) string {
	if v == nil {
		return "{}"
	}
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return "{}"
	}
	return strings.TrimSuffix(buf.String(), "\n")
}

// withPartLines appends one announcement line per saved non-text part after a
// bridged tool's text output.
func withPartLines(out string, run *bridgeRun, parts []tn.ContentPart) string {
	if len(parts) == 0 || run == nil || run.save == nil {
		return out
	}
	lines := run.save(parts)
	if len(lines) == 0 {
		return out
	}
	if out != "" && !strings.HasSuffix(out, "\n") {
		out += "\n"
	}
	return out + strings.Join(lines, "\n") + "\n"
}

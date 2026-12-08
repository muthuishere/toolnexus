// Package coderuntime executes model-written JavaScript in a long-lived child
// (node or bun) over runtime protocol v1 (SPEC.md section 8D). A CodeRuntime opens
// Sessions over a set of Operations (name, schema, handler); scripts reach them as
// ops.<name>(args). Sessions keep top-level declarations between runs, support
// detached runs collected with Poll, per-run cancellation, and a host-side watchdog
// (a synchronous infinite loop cannot be interrupted inside the engine, so the host
// kills the child and reports the session lost).
//
// node and bun are NOT sandboxes: a script has the engine's full authority.
package coderuntime

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"
	"time"
)

// ProtocolVersion is the runtime protocol version this package speaks.
const ProtocolVersion = 1

// CallInfo attributes one operation call to the run and session that made it.
type CallInfo struct {
	ID      int64
	Run     string
	Session string
	Name    string
}

// Operation is one host capability scripts can call as ops.<Name>(args). A dotted
// Name (a.b) is reachable as ops.a.b(args). Waiting marks an operation that blocks on
// a human or other slow external party: while a call to it is outstanding the run's
// time limit is paused (host watchdog and engine alike).
type Operation struct {
	Name        string
	Description string
	Schema      map[string]any
	Waiting     bool
	Handler     func(ctx context.Context, call CallInfo, args map[string]any) (any, error)
}

// Diagnostic is one pre-flight finding (syntax error or unknown operation).
type Diagnostic struct {
	Line    int
	Col     int
	Message string
	Hint    string
}

func (d Diagnostic) String() string {
	s := fmt.Sprintf("%d:%d %s", d.Line, d.Col, d.Message)
	if d.Hint != "" {
		s += " (did you mean " + d.Hint + "?)"
	}
	return s
}

// RunOptions tune one run.
type RunOptions struct {
	// Input is exposed to the script as the global "input".
	Input any
	// Timeout is the run's time limit (0 = Config.DefaultTimeout). The clock pauses
	// while a Waiting operation call is outstanding.
	Timeout time.Duration
	// Detach makes Run return a handle after DetachAfter (0 = immediately) when the
	// run is still going; collect it with Session.Poll. A detached run is no longer
	// bound to the ctx passed to Run: it ends on completion, Cancel, Close, or its
	// time limit.
	Detach      bool
	DetachAfter time.Duration
	// Limits caps this run: max_calls, max_events (0 = unlimited).
	Limits map[string]int
}

// RunResult is the outcome of a run or a poll. Status is one of running, done,
// error, cancelled, timeout, limit or check (pre-flight diagnostics, nothing ran).
type RunResult struct {
	Status      string
	Done        bool
	Detached    bool
	Handle      string
	Value       any
	Error       string
	Events      []string
	Diagnostics []Diagnostic
	Limit       string
}

// Var describes one persisted top-level binding of a session.
type Var struct {
	Name string
	Info map[string]any
}

// Session is one persistent script scope backed by one engine child.
type Session interface {
	ID() string
	// Run executes src. Cancelling ctx cancels the run (not the session).
	Run(ctx context.Context, src string, o RunOptions) (RunResult, error)
	// Check reports syntax errors and unknown operation names; it runs nothing.
	Check(ctx context.Context, src string) ([]Diagnostic, error)
	// Poll returns the events since the last poll and, when done, the outcome of a
	// detached run, waiting up to wait for it to finish.
	Poll(ctx context.Context, handle string, wait time.Duration) (RunResult, error)
	// Cancel stops a run by handle; the session keeps its scope.
	Cancel(ctx context.Context, handle string) (bool, error)
	Vars(ctx context.Context) ([]Var, error)
	// Reset clears the session scope (running runs are cancelled).
	Reset(ctx context.Context) error
	// SetOperations replaces the operation set; the scope is kept.
	SetOperations(ctx context.Context, ops []Operation) error
	// Close ends the session and its child. Idempotent.
	Close() error
}

// SessionOptions tune Open.
type SessionOptions struct {
	// ID names the session (default: generated). It is the ledger key.
	ID string
	// Limits are session-wide defaults (max_calls, max_events).
	Limits map[string]int
	// OnLog receives each print() line as it happens.
	OnLog func(run, text string)
}

// CodeRuntime is a resolved engine ready to open sessions.
type CodeRuntime interface {
	Name() string
	Version() string
	Open(ctx context.Context, ops []Operation, o SessionOptions) (Session, error)
	// Close ends every session this runtime opened. Idempotent.
	Close() error
}

// Factory builds a CodeRuntime; it MUST fail at once (typed
// *RuntimeUnavailableError) when the engine is missing or too old.
type Factory func(cfg Config) (CodeRuntime, error)

var reg = struct {
	sync.RWMutex
	m map[string]Factory
}{m: map[string]Factory{}}

// Register adds a runtime under name (replacing an earlier one).
func Register(name string, f Factory) {
	reg.Lock()
	reg.m[name] = f
	reg.Unlock()
}

// Names lists registered runtime names.
func Names() []string {
	reg.RLock()
	defer reg.RUnlock()
	var n []string
	for k := range reg.m {
		n = append(n, k)
	}
	sort.Strings(n)
	return n
}

// New resolves the runtime registered under name ("node", "bun", "auto"; "" is
// auto). An unknown name is an error naming the registered ones.
func New(name string, cfg Config) (CodeRuntime, error) {
	if name == "" {
		name = "auto"
	}
	reg.RLock()
	f, ok := reg.m[name]
	reg.RUnlock()
	if !ok {
		return nil, fmt.Errorf("coderuntime: unknown runtime %q (registered: %s)", name, strings.Join(Names(), ", "))
	}
	return f(cfg)
}

// RuntimeUnavailableError is returned at creation when an engine is not usable.
type RuntimeUnavailableError struct {
	Runtime string
	// Reason is "missing", "too-old" or "broken".
	Reason  string
	Version string
	Min     string
	Err     error
}

func (e *RuntimeUnavailableError) Error() string {
	switch e.Reason {
	case "too-old":
		return fmt.Sprintf("coderuntime: runtime %q version %s is below the minimum %s", e.Runtime, e.Version, e.Min)
	case "missing":
		return fmt.Sprintf("coderuntime: runtime %q not found on PATH: %v", e.Runtime, e.Err)
	}
	return fmt.Sprintf("coderuntime: runtime %q unusable: %v", e.Runtime, e.Err)
}
func (e *RuntimeUnavailableError) Unwrap() error { return e.Err }

// SessionLostError is returned when the engine child died or was killed by the
// host watchdog; the session's scope is gone and the session must be reopened.
type SessionLostError struct {
	Session string
	Reason  string
	// Timeout is true when the host watchdog killed an unresponsive child.
	Timeout bool
}

func (e *SessionLostError) Error() string {
	return fmt.Sprintf("coderuntime: session %s lost: %s", e.Session, e.Reason)
}

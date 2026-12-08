package coderuntime

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type engineRuntime struct {
	e    *engine
	cfg  Config
	mu   sync.Mutex
	sess map[*engineSession]struct{}
	n    int64
	shut bool
}

func newEngineRuntime(e *engine, cfg Config) *engineRuntime {
	return &engineRuntime{e: e, cfg: cfg.defaults(), sess: map[*engineSession]struct{}{}}
}

func (r *engineRuntime) Name() string    { return r.e.Name }
func (r *engineRuntime) Version() string { return r.e.Version }

func (r *engineRuntime) Close() error {
	r.mu.Lock()
	r.shut = true
	var all []*engineSession
	for s := range r.sess {
		all = append(all, s)
	}
	r.mu.Unlock()
	for _, s := range all {
		_ = s.Close()
	}
	return nil
}

// Open spawns one engine child for the session, completes the protocol handshake
// (version, create, session.open) and records the child in the process ledger before
// any script runs.
func (r *engineRuntime) Open(ctx context.Context, ops []Operation, o SessionOptions) (Session, error) {
	r.mu.Lock()
	if r.shut {
		r.mu.Unlock()
		return nil, errors.New("coderuntime: runtime is closed")
	}
	r.n++
	n := r.n
	r.mu.Unlock()
	id := o.ID
	if id == "" {
		id = fmt.Sprintf("s%d-%d-%d", os.Getpid(), time.Now().UnixNano()/1e6, n)
	}
	driver := r.cfg.DriverPath
	if driver == "" {
		var err error
		if driver, err = EnsureDriver(r.cfg.StateDir); err != nil {
			return nil, fmt.Errorf("coderuntime: writing driver: %w", err)
		}
	}
	cmd := exec.Command(r.e.Path, driver, "--toolnexus-proc="+id)
	cmd.Env = append(os.Environ(), "TOOLNEXUS_PROC="+id)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	tail := &tailBuf{max: 4096}
	cmd.Stderr = tail
	started := time.Now().UTC()
	if err := cmd.Start(); err != nil {
		return nil, fmt.Errorf("coderuntime: starting %s: %w", r.e.Name, err)
	}
	s := &engineSession{
		rt: r, id: id, cmd: cmd, stdin: stdin, tail: tail, ops: map[string]Operation{},
		waits: map[int64]chan map[string]any{}, runs: map[string]*runState{},
		exited: make(chan struct{}), stop: make(chan struct{}), onLog: o.OnLog, limits: o.Limits,
	}
	s.setOps(ops)
	go s.readLoop(stdout)
	go func() {
		_ = cmd.Wait()
		close(s.exited)
		s.lose("engine process exited", false)
		removeEntry(r.cfg.StateDir, id)
	}()
	hctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if err := s.handshake(hctx); err != nil {
		s.kill()
		<-s.exited
		return nil, err
	}
	pstart, _ := procStartTime(cmd.Process.Pid)
	s.entry = Entry{Pid: cmd.Process.Pid, StartedAt: started.Format(time.RFC3339), ProcStart: pstart,
		HostPid: os.Getpid(), HostStartedAt: hostStartedAt(), Runtime: r.e.Name, RuntimeVersion: r.e.Version,
		SessionID: id, LastSeenAt: started.Format(time.RFC3339)}
	if err := writeEntry(r.cfg.StateDir, s.entry); err != nil {
		s.kill()
		<-s.exited
		return nil, fmt.Errorf("coderuntime: writing ledger entry: %w", err)
	}
	r.mu.Lock()
	r.sess[s] = struct{}{}
	r.mu.Unlock()
	go s.heartbeat()
	return s, nil
}

// tailBuf keeps the last max bytes written (the engine's stderr, for error context).
type tailBuf struct {
	mu  sync.Mutex
	max int
	b   []byte
}

func (t *tailBuf) Write(p []byte) (int, error) {
	t.mu.Lock()
	t.b = append(t.b, p...)
	if len(t.b) > t.max {
		t.b = t.b[len(t.b)-t.max:]
	}
	t.mu.Unlock()
	return len(p), nil
}
func (t *tailBuf) String() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return strings.TrimSpace(string(t.b))
}

type runState struct {
	id       string
	ctx      context.Context
	cancel   context.CancelFunc
	limit    time.Duration
	started  time.Time
	waiting  int  // outstanding Waiting calls (guarded by session.mu)
	detached bool // guarded by session.mu
	done     bool // guarded by session.mu
}

type engineSession struct {
	rt     *engineRuntime
	id     string
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	tail   *tailBuf
	onLog  func(run, text string)
	limits map[string]int
	entry  Entry

	wmu sync.Mutex // serialises stdin writes

	mu     sync.Mutex
	nextID int64
	nextRn int64
	waits  map[int64]chan map[string]any
	ops    map[string]Operation
	runs   map[string]*runState
	lost   *SessionLostError
	closed bool

	exited   chan struct{}
	stop     chan struct{}
	stopOnce sync.Once
	killed   atomic.Bool
}

func (s *engineSession) ID() string { return s.id }

func (s *engineSession) setOps(ops []Operation) {
	m := make(map[string]Operation, len(ops))
	for _, o := range ops {
		m[o.Name] = o
	}
	s.mu.Lock()
	s.ops = m
	s.mu.Unlock()
}

func opsWire(ops []Operation) []map[string]any {
	out := make([]map[string]any, 0, len(ops))
	for _, o := range ops {
		w := map[string]any{"name": o.Name}
		if o.Description != "" {
			w["description"] = o.Description
		}
		if o.Schema != nil {
			w["schema"] = o.Schema
		}
		if o.Waiting {
			w["waiting"] = true
		}
		out = append(out, w)
	}
	return out
}

func (s *engineSession) handshake(ctx context.Context) error {
	r, err := s.request(ctx, "version", nil, 0)
	if err != nil {
		return s.withTail(err)
	}
	if res, _ := r["result"].(map[string]any); res == nil || res["protocol"] != float64(ProtocolVersion) {
		return fmt.Errorf("coderuntime: engine driver speaks protocol %v, host speaks %d", r["result"], ProtocolVersion)
	}
	s.mu.Lock()
	var ops []Operation
	for _, o := range s.ops {
		ops = append(ops, o)
	}
	s.mu.Unlock()
	p := map[string]any{"operations": opsWire(ops)}
	if s.limits != nil {
		p["limits"] = s.limits
	}
	if _, err := s.mustOK(ctx, "create", p); err != nil {
		return s.withTail(err)
	}
	if _, err := s.mustOK(ctx, "session.open", map[string]any{"session": s.id}); err != nil {
		return s.withTail(err)
	}
	return nil
}

func (s *engineSession) withTail(err error) error {
	if t := s.tail.String(); t != "" {
		return fmt.Errorf("%w (engine stderr: %s)", err, t)
	}
	return err
}

// mustOK sends a control request and requires ok:true, returning its result map.
func (s *engineSession) mustOK(ctx context.Context, method string, params map[string]any) (map[string]any, error) {
	m, err := s.request(ctx, method, params, 0)
	if err != nil {
		return nil, err
	}
	if ok, _ := m["ok"].(bool); !ok {
		return nil, fmt.Errorf("coderuntime: %s: %v", method, m["error"])
	}
	res, _ := m["result"].(map[string]any)
	return res, nil
}

// request sends one protocol request and waits for its reply. A silent child (no
// reply within replyTimeout, 0 = Config.ReplyTimeout) is wedged: the session is lost.
func (s *engineSession) request(ctx context.Context, method string, params map[string]any, replyTimeout time.Duration) (map[string]any, error) {
	ch, id, err := s.send(method, params)
	if err != nil {
		return nil, err
	}
	return s.await(ctx, ch, id, method, replyTimeout)
}

func (s *engineSession) send(method string, params map[string]any) (chan map[string]any, int64, error) {
	s.mu.Lock()
	if s.lost != nil {
		e := s.lost
		s.mu.Unlock()
		return nil, 0, e
	}
	if s.closed {
		s.mu.Unlock()
		return nil, 0, errors.New("coderuntime: session is closed")
	}
	s.nextID++
	id := s.nextID
	ch := make(chan map[string]any, 1)
	s.waits[id] = ch
	s.mu.Unlock()
	msg := map[string]any{"id": id, "method": method}
	if params != nil {
		msg["params"] = params
	}
	if err := s.write(msg); err != nil {
		s.dropWait(id)
		return nil, 0, err
	}
	return ch, id, nil
}

func (s *engineSession) dropWait(id int64) {
	s.mu.Lock()
	delete(s.waits, id)
	s.mu.Unlock()
}

func (s *engineSession) await(ctx context.Context, ch chan map[string]any, id int64, method string, replyTimeout time.Duration) (map[string]any, error) {
	if replyTimeout == 0 {
		replyTimeout = s.rt.cfg.ReplyTimeout
	}
	t := time.NewTimer(replyTimeout)
	defer t.Stop()
	select {
	case m, ok := <-ch:
		if !ok {
			return nil, s.lostErr()
		}
		return m, nil
	case <-ctx.Done():
		s.dropWait(id)
		return nil, ctx.Err()
	case <-t.C:
		s.dropWait(id)
		return nil, s.lose(fmt.Sprintf("no reply to %q within %s (engine wedged)", method, replyTimeout), true)
	}
}

func (s *engineSession) lostErr() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.lost != nil {
		return s.lost
	}
	return errors.New("coderuntime: session is closed")
}

func (s *engineSession) write(msg any) error {
	b, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	b = append(b, '\n')
	s.wmu.Lock()
	defer s.wmu.Unlock()
	if _, err := s.stdin.Write(b); err != nil {
		return s.withTail(fmt.Errorf("coderuntime: writing to engine: %w", err))
	}
	return nil
}

func (s *engineSession) readLoop(r io.Reader) {
	br := bufio.NewReaderSize(r, 64*1024)
	for {
		line, err := br.ReadBytes('\n')
		if len(line) > 0 {
			var m map[string]any
			if json.Unmarshal(line, &m) == nil {
				s.dispatch(m)
			}
		}
		if err != nil {
			return
		}
	}
}

func (s *engineSession) dispatch(m map[string]any) {
	if c, ok := m["call"].(map[string]any); ok {
		s.onCall(c)
		return
	}
	if txt, ok := m["log"].(string); ok {
		if s.onLog != nil {
			run, _ := m["run"].(string)
			s.onLog(run, txt)
		}
		return
	}
	if idf, ok := m["id"].(float64); ok {
		s.mu.Lock()
		ch := s.waits[int64(idf)]
		delete(s.waits, int64(idf))
		s.mu.Unlock()
		if ch != nil {
			ch <- m
		}
	}
}

func (s *engineSession) onCall(c map[string]any) {
	idf, _ := c["id"].(float64)
	callID := int64(idf)
	run, _ := c["run"].(string)
	name, _ := c["name"].(string)
	args, _ := c["args"].(map[string]any)
	if args == nil {
		args = map[string]any{}
	}
	waiting, _ := c["waiting"].(bool)
	s.mu.Lock()
	st := s.runs[run]
	op, haveOp := s.ops[name]
	if st != nil && st.done {
		st = nil
	}
	if haveOp && op.Waiting {
		waiting = true
	}
	if st != nil && waiting {
		st.waiting++
	}
	s.mu.Unlock()
	reply := func(res any, err error) {
		if st != nil && waiting {
			s.mu.Lock()
			st.waiting--
			s.mu.Unlock()
		}
		msg := map[string]any{"id": callID}
		if err != nil {
			msg["ok"], msg["error"] = false, err.Error()
		} else {
			msg["ok"], msg["result"] = true, res
		}
		_ = s.write(map[string]any{"callResult": msg})
	}
	if st == nil || !haveOp || op.Handler == nil {
		go reply(nil, fmt.Errorf("operation %q unavailable (run %q finished or unknown)", name, run))
		return
	}
	go func() {
		defer func() {
			if r := recover(); r != nil {
				reply(nil, fmt.Errorf("operation %q panicked: %v", name, r))
			}
		}()
		res, err := op.Handler(st.ctx, CallInfo{ID: callID, Run: run, Session: s.id, Name: name}, args)
		reply(res, err)
	}()
}

// lose marks the session lost, kills the child and fails everything in flight. It
// returns the typed error (the first reason wins).
func (s *engineSession) lose(reason string, timeout bool) error {
	s.mu.Lock()
	if s.lost == nil && !s.closed {
		s.lost = &SessionLostError{Session: s.id, Reason: reason, Timeout: timeout}
	}
	e := s.lost
	waits := s.waits
	s.waits = map[int64]chan map[string]any{}
	var cancels []context.CancelFunc
	for _, r := range s.runs {
		cancels = append(cancels, r.cancel)
	}
	s.mu.Unlock()
	if e != nil {
		s.kill()
	}
	for _, ch := range waits {
		close(ch)
	}
	for _, c := range cancels {
		c()
	}
	s.stopOnce.Do(func() { close(s.stop) })
	if e == nil {
		return errors.New("coderuntime: session is closed")
	}
	return e
}

func (s *engineSession) kill() {
	s.killed.Store(true)
	if s.cmd.Process != nil {
		_ = s.cmd.Process.Kill()
	}
}

func (s *engineSession) heartbeat() {
	t := time.NewTicker(s.rt.cfg.Heartbeat)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-s.exited:
			return
		case <-t.C:
			e := s.entry
			e.LastSeenAt = time.Now().UTC().Format(time.RFC3339)
			if writeEntryIfPresent(s.rt.cfg.StateDir, e) != nil {
				return
			}
		}
	}
}

func writeEntryIfPresent(stateDir string, e Entry) error {
	if _, err := os.Stat(entryPath(stateDir, e.SessionID)); err != nil {
		return err
	}
	return writeEntry(stateDir, e)
}

// Close ends the child cleanly: stdin EOF (the driver exits on it), a short wait,
// then kill; the ledger entry is removed. Idempotent.
func (s *engineSession) Close() error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		<-s.exited
		return nil
	}
	s.closed = true
	waits := s.waits
	s.waits = map[int64]chan map[string]any{}
	var cancels []context.CancelFunc
	for _, r := range s.runs {
		cancels = append(cancels, r.cancel)
	}
	s.mu.Unlock()
	for _, ch := range waits {
		close(ch)
	}
	for _, c := range cancels {
		c()
	}
	s.stopOnce.Do(func() { close(s.stop) })
	s.wmu.Lock()
	_ = s.stdin.Close()
	s.wmu.Unlock()
	select {
	case <-s.exited:
	case <-time.After(2 * time.Second):
		s.kill()
		<-s.exited
	}
	removeEntry(s.rt.cfg.StateDir, s.id)
	s.rt.mu.Lock()
	delete(s.rt.sess, s)
	s.rt.mu.Unlock()
	return nil
}

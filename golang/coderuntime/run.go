package coderuntime

import (
	"context"
	"fmt"
	"sort"
	"time"
)

func (s *engineSession) newRun(ctx context.Context, o RunOptions) *runState {
	// The run's context (handed to operation handlers) never follows the caller's
	// cancellation directly: Run first asks the engine to stop the run, so the script
	// dies uncatchably instead of seeing its in-flight operation fail with "canceled".
	// Run (or Cancel/Close) cancels it afterwards.
	rctx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	limit := o.Timeout
	if limit <= 0 {
		limit = s.rt.cfg.DefaultTimeout
	}
	s.mu.Lock()
	s.nextRn++
	id := fmt.Sprint(s.nextRn)
	st := &runState{id: id, ctx: rctx, cancel: cancel, limit: limit, started: time.Now()}
	s.runs[id] = st
	s.mu.Unlock()
	return st
}

func (s *engineSession) finishRun(st *runState) {
	s.mu.Lock()
	st.done = true
	s.mu.Unlock()
	st.cancel()
}

// Run implements Session.
func (s *engineSession) Run(ctx context.Context, src string, o RunOptions) (RunResult, error) {
	st := s.newRun(ctx, o)
	params := map[string]any{"session": s.id, "run": st.id, "src": src, "timeout_ms": st.limit.Milliseconds()}
	if o.Input != nil {
		params["input"] = o.Input
	}
	if len(o.Limits) > 0 {
		params["limits"] = o.Limits
	}
	if o.Detach {
		params["detach_ms"] = o.DetachAfter.Milliseconds()
	}
	ch, id, err := s.send("run", params)
	if err != nil {
		s.finishRun(st)
		return RunResult{}, err
	}
	go s.watch(st)
	var cancelled bool
	var m map[string]any
	select {
	case m = <-ch:
	case <-ctx.Done():
		// The turn was cancelled: stop this run (not the session), then collect its
		// final reply.
		cancelled = true
		_, _ = s.request(context.Background(), "cancel", map[string]any{"run": st.id}, 3*time.Second)
		m, err = s.await(context.Background(), ch, id, "run", 3*time.Second)
		if err != nil {
			s.finishRun(st)
			return RunResult{}, err
		}
	case <-s.exited:
		s.finishRun(st)
		return RunResult{}, s.lostErr()
	}
	if m == nil {
		s.finishRun(st)
		return RunResult{}, s.lostErr()
	}
	res := parseRun(m)
	res.Handle = st.id
	if res.Detached {
		s.mu.Lock()
		st.detached = true
		s.mu.Unlock()
		return res, nil
	}
	s.finishRun(st)
	if cancelled {
		return res, ctx.Err()
	}
	return res, nil
}

func parseRun(m map[string]any) RunResult {
	var r RunResult
	if d, _ := m["detached"].(bool); d {
		r.Detached, r.Status = true, "running"
		return r
	}
	r.Status, _ = m["status"].(string)
	r.Error, _ = m["error"].(string)
	r.Limit, _ = m["limit"].(string)
	r.Events = strSlice(m["events"])
	if ds, ok := m["diagnostics"].([]any); ok {
		r.Status = "check"
		r.Diagnostics = diags(ds)
	}
	if ok, _ := m["ok"].(bool); ok {
		r.Status, r.Done, r.Value = "done", true, m["result"]
		return r
	}
	if r.Status == "" {
		r.Status = "error"
	}
	r.Done = true
	return r
}

func strSlice(v any) []string {
	arr, _ := v.([]any)
	var out []string
	for _, x := range arr {
		if s, ok := x.(string); ok {
			out = append(out, s)
		}
	}
	return out
}

func diags(ds []any) []Diagnostic {
	var out []Diagnostic
	for _, d := range ds {
		dm, _ := d.(map[string]any)
		var x Diagnostic
		if f, ok := dm["line"].(float64); ok {
			x.Line = int(f)
		}
		if f, ok := dm["col"].(float64); ok {
			x.Col = int(f)
		}
		x.Message, _ = dm["message"].(string)
		x.Hint, _ = dm["hint"].(string)
		out = append(out, x)
	}
	return out
}

// watch is the host-side watchdog for one run. A synchronous infinite loop cannot be
// interrupted inside the engine and silences the driver entirely, so the host
// enforces the limit too: limit plus a grace period (the engine's own timer fires
// first on a healthy child), the clock paused while a Waiting call is outstanding.
// On expiry it probes the run with a poll: no reply means the child is wedged, so it
// is killed and the session marked lost; a reply means the engine is alive and its
// own timer is authoritative.
func (s *engineSession) watch(st *runState) {
	const tick = 25 * time.Millisecond
	grace := s.rt.cfg.WatchdogGrace
	var elapsed time.Duration
	last := time.Now()
	t := time.NewTicker(tick)
	defer t.Stop()
	deadline := st.limit + grace
	for {
		select {
		case <-s.stop:
			return
		case <-s.exited:
			return
		case <-t.C:
		}
		now := time.Now()
		s.mu.Lock()
		done, paused := st.done, st.waiting > 0
		s.mu.Unlock()
		if done {
			return
		}
		if !paused {
			elapsed += now.Sub(last)
		}
		last = now
		if elapsed < deadline {
			continue
		}
		m, err := s.request(context.Background(), "poll", map[string]any{"handle": st.id}, 2*time.Second)
		if err != nil {
			return // the session was lost (killed) or is closed
		}
		if res, _ := m["result"].(map[string]any); res != nil {
			if d, _ := res["done"].(bool); d {
				return
			}
		} else if ok, _ := m["ok"].(bool); !ok {
			return // the engine no longer knows the run
		}
		elapsed = st.limit // alive and not finished: give the engine another grace
	}
}

// Check implements Session.
func (s *engineSession) Check(ctx context.Context, src string) ([]Diagnostic, error) {
	res, err := s.mustOK(ctx, "check", map[string]any{"src": src})
	if err != nil {
		return nil, err
	}
	ds, _ := res["diagnostics"].([]any)
	return diags(ds), nil
}

// Poll implements Session.
func (s *engineSession) Poll(ctx context.Context, handle string, wait time.Duration) (RunResult, error) {
	p := map[string]any{"handle": handle}
	if wait > 0 {
		p["wait_ms"] = wait.Milliseconds()
	}
	m, err := s.request(ctx, "poll", p, wait+s.rt.cfg.ReplyTimeout)
	if err != nil {
		return RunResult{}, err
	}
	if ok, _ := m["ok"].(bool); !ok {
		return RunResult{}, fmt.Errorf("coderuntime: poll %s: %v", handle, m["error"])
	}
	v, _ := m["result"].(map[string]any)
	r := RunResult{Handle: handle}
	r.Status, _ = v["status"].(string)
	r.Done, _ = v["done"].(bool)
	r.Error, _ = v["error"].(string)
	r.Value = v["value"]
	r.Events = strSlice(v["events"])
	if r.Done {
		s.mu.Lock()
		st := s.runs[handle]
		s.mu.Unlock()
		if st != nil {
			s.finishRun(st)
		}
	}
	return r, nil
}

// Cancel implements Session.
func (s *engineSession) Cancel(ctx context.Context, handle string) (bool, error) {
	s.mu.Lock()
	st := s.runs[handle]
	s.mu.Unlock()
	res, err := s.mustOK(ctx, "cancel", map[string]any{"run": handle})
	if st != nil {
		st.cancel()
	}
	if err != nil {
		return false, err
	}
	c, _ := res["cancelled"].(bool)
	return c, nil
}

// Vars implements Session.
func (s *engineSession) Vars(ctx context.Context) ([]Var, error) {
	res, err := s.mustOK(ctx, "session.vars", map[string]any{"session": s.id})
	if err != nil {
		return nil, err
	}
	arr, _ := res["vars"].([]any)
	var out []Var
	for _, a := range arr {
		m, _ := a.(map[string]any)
		n, _ := m["name"].(string)
		out = append(out, Var{Name: n, Info: m})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

// Reset implements Session.
func (s *engineSession) Reset(ctx context.Context) error {
	_, err := s.mustOK(ctx, "session.reset", map[string]any{"session": s.id})
	return err
}

// SetOperations implements Session: the engine learns the new names, the scope stays.
func (s *engineSession) SetOperations(ctx context.Context, ops []Operation) error {
	s.setOps(ops)
	p := map[string]any{"operations": opsWire(ops)}
	if s.limits != nil {
		p["limits"] = s.limits
	}
	_, err := s.mustOK(ctx, "create", p)
	return err
}

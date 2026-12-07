package toolnexus

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

// Long autonomous runs (SPEC §8E): verify-and-retry, resume, cache-hit share.

// lrServer answers each request with the next reply (the last repeats) as plain
// text, in the dialect of e. fail400 makes the first request a context-overflow
// 400. It records every decoded request body.
type lrServer struct {
	*httptest.Server
	mu     sync.Mutex
	bodies []map[string]any
}

func (s *lrServer) count() int { s.mu.Lock(); defer s.mu.Unlock(); return len(s.bodies) }
func (s *lrServer) raw(i int) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return mustJSON(s.bodies[i])
}

func newLRServer(t *testing.T, e parityEntry, replies []string, usage map[string]any, fail400 bool) *lrServer {
	s := &lrServer{}
	anth := e.style == StyleAnthropic
	s.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		s.mu.Lock()
		n := len(s.bodies)
		s.bodies = append(s.bodies, body)
		s.mu.Unlock()
		if fail400 && n == 0 {
			w.WriteHeader(400)
			fmt.Fprint(w, `{"error":{"message":"context_length_exceeded"}}`)
			return
		}
		text := replies[len(replies)-1]
		if n < len(replies) {
			text = replies[n]
		}
		sse := func(v any) { fmt.Fprintf(w, "data: %s\n\n", mustJSON(v)) }
		switch {
		case !anth && !e.stream:
			w.Header().Set("content-type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"role": "assistant", "content": text}}}, "usage": usage})
		case anth && !e.stream:
			w.Header().Set("content-type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{"content": []any{map[string]any{"type": "text", "text": text}}, "stop_reason": "end_turn", "usage": usage})
		case !anth:
			w.Header().Set("content-type", "text/event-stream")
			sse(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{"content": text}}}})
			sse(map[string]any{"choices": []any{map[string]any{"delta": map[string]any{}, "finish_reason": "stop"}}, "usage": usage})
			fmt.Fprint(w, "data: [DONE]\n\n")
		default:
			w.Header().Set("content-type", "text/event-stream")
			sse(map[string]any{"type": "message_start", "message": map[string]any{"usage": usage}})
			sse(map[string]any{"type": "content_block_start", "index": 0, "content_block": map[string]any{"type": "text", "text": ""}})
			sse(map[string]any{"type": "content_block_delta", "index": 0, "delta": map[string]any{"type": "text_delta", "text": text}})
			sse(map[string]any{"type": "content_block_stop", "index": 0})
			sse(map[string]any{"type": "message_delta", "delta": map[string]any{"stop_reason": "end_turn"}, "usage": map[string]any{"output_tokens": 1}})
			sse(map[string]any{"type": "message_stop"})
		}
	}))
	t.Cleanup(s.Close)
	return s
}

func lrToolkit(t *testing.T) *Toolkit {
	t.Helper()
	tk, err := CreateToolkit(context.Background(), Options{Builtins: false, ExtraTools: []Tool{
		NativeTool("noop", "noop", nil, func(ctx context.Context, _ map[string]any) (string, error) { return "ok", nil }),
	}})
	if err != nil {
		t.Fatal(err)
	}
	return tk
}

// lrAsk runs one stateful turn through the loop e selects.
func lrAsk(t *testing.T, c *Client, e parityEntry, tk *Toolkit, id, prompt string) RunResult {
	t.Helper()
	var on func(string)
	if e.stream {
		on = func(string) {}
	}
	res, err := c.AskStream(context.Background(), prompt, tk, id, on)
	if err != nil {
		t.Fatalf("%s: %v", e.name, err)
	}
	return res
}

func lrClient(e parityEntry, url string, o ClientOptions) *Client {
	o.BaseURL, o.Style, o.Model, o.APIKey = url, e.style, "m", "k"
	return CreateClient(o)
}

func TestVerifyRetryThenPass(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := newLRServer(t, e, []string{"bad", "good"}, nil, false)
			var seen []string
			c := lrClient(e, srv.URL, ClientOptions{Verify: func(_ context.Context, ev VerifyEvent) (VerifyOutcome, error) {
				seen = append(seen, ev.Text)
				if ev.Text == "good" {
					return VerifyOutcome{OK: true, Output: "fine"}, nil
				}
				return VerifyOutcome{OK: false, Output: "FIX-IT"}, nil
			}})
			res := lrAsk(t, c, e, lrToolkit(t), "", "go")
			if res.Status != "done" || res.Text != "good" || res.Limit != "" || res.Resumable {
				t.Fatalf("result = %+v", res)
			}
			if res.Verify == nil || !res.Verify.Passed || res.Verify.Retries != 1 || res.Verify.Output != "fine" {
				t.Fatalf("verify = %+v", res.Verify)
			}
			if srv.count() != 2 || !strings.Contains(srv.raw(1), "FIX-IT") || len(seen) != 2 {
				t.Fatalf("requests=%d seen=%v second=%s", srv.count(), seen, srv.raw(1))
			}
		})
	}
}

func TestVerifyExhaustedAndErrorCountsAsFailure(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := newLRServer(t, e, []string{"nope"}, nil, false)
			var calls int32
			c := lrClient(e, srv.URL, ClientOptions{MaxVerifyRetries: 2, Verify: func(_ context.Context, ev VerifyEvent) (VerifyOutcome, error) {
				if atomic.AddInt32(&calls, 1) == 1 {
					return VerifyOutcome{}, errors.New("checker exploded")
				}
				return VerifyOutcome{OK: false, Output: "still wrong"}, nil
			}})
			res := lrAsk(t, c, e, lrToolkit(t), "", "go")
			if res.Status != "incomplete" || res.Limit != "verify" || !res.Resumable || res.Text != "nope" {
				t.Fatalf("result = %+v", res)
			}
			if res.Verify == nil || res.Verify.Passed || res.Verify.Retries != 2 || res.Verify.Output != "still wrong" {
				t.Fatalf("verify = %+v", res.Verify)
			}
			if srv.count() != 3 || !strings.Contains(srv.raw(1), "checker exploded") {
				t.Fatalf("requests=%d second=%s", srv.count(), srv.raw(1))
			}
		})
	}
}

func TestVerifyWorksOnLastAllowedTurn(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			// MaxTurns 1: the only turn is the last one. A failing check there is a
			// loud incomplete/verify (no retry possible); a passing one is done.
			srv := newLRServer(t, e, []string{"answer"}, nil, false)
			pass := false
			c := lrClient(e, srv.URL, ClientOptions{MaxTurns: 1, Verify: func(context.Context, VerifyEvent) (VerifyOutcome, error) {
				return VerifyOutcome{OK: pass, Output: "why"}, nil
			}})
			res := lrAsk(t, c, e, lrToolkit(t), "", "go")
			if res.Status != "incomplete" || res.Limit != "verify" || res.Verify == nil || res.Verify.Retries != 0 || srv.count() != 1 {
				t.Fatalf("failing on last turn: %+v requests=%d", res, srv.count())
			}
			pass = true
			res = lrAsk(t, c, e, lrToolkit(t), "", "go")
			if res.Status != "done" || res.Verify == nil || !res.Verify.Passed {
				t.Fatalf("passing on last turn: %+v", res)
			}
		})
	}
}

func TestLongRunOptionsAbsentIsByteIdentical(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := newLRServer(t, e, []string{"plain"}, nil, false)
			var evs []MetricEvent
			c := lrClient(e, srv.URL, ClientOptions{OnMetric: func(ev MetricEvent) { evs = append(evs, ev) }})
			res := lrAsk(t, c, e, lrToolkit(t), "", "go")
			b, _ := json.Marshal(res)
			for _, k := range []string{"verify", "conversationId", "resumable"} {
				if strings.Contains(string(b), `"`+k+`"`) {
					t.Fatalf("%s leaked into the result JSON: %s", k, b)
				}
			}
			if res.Verify != nil || res.ConversationID != "" || res.Resumable || res.Status != "done" || srv.count() != 1 {
				t.Fatalf("result = %+v", res)
			}
			for _, ev := range evs {
				if ev.CacheHitShare != 0 {
					t.Fatalf("cache share without cache data: %+v", ev)
				}
			}
		})
	}
}

// lrAssertTurnAtomic fails when an assistant message carries tool calls that do
// not ALL have a result in the same stored transcript.
func lrAssertTurnAtomic(t *testing.T, msgs []any) {
	t.Helper()
	have := map[string]bool{}
	var calls []string
	for _, m := range msgs {
		mm := m.(map[string]any)
		if mm["role"] == "tool" {
			have[fmt.Sprint(mm["tool_call_id"])] = true
		}
		for _, tc := range anySlice(mm["tool_calls"]) {
			calls = append(calls, fmt.Sprint(tc.(map[string]any)["id"]))
		}
		if mm["role"] == "assistant" {
			for _, b := range anySlice(mm["content"]) {
				if bm, ok := b.(map[string]any); ok && bm["type"] == "tool_use" {
					calls = append(calls, fmt.Sprint(bm["id"]))
				}
			}
		}
		if mm["role"] == "user" {
			for _, b := range anySlice(mm["content"]) {
				if bm, ok := b.(map[string]any); ok && bm["type"] == "tool_result" {
					have[fmt.Sprint(bm["tool_use_id"])] = true
				}
			}
		}
	}
	if len(calls) == 0 {
		t.Fatalf("expected tool calls in the stored transcript: %s", mustJSON(msgs))
	}
	for _, id := range calls {
		if !have[id] {
			t.Fatalf("stored history holds tool call %s without its result: %s", id, mustJSON(msgs))
		}
	}
}

func TestStoredHistoryIsTurnAtomicWhenCancelledMidTurn(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := twoCallLLM(t, 0)
			c := CreateClient(ClientOptions{BaseURL: srv.URL, Style: e.style, Model: "m", APIKey: "k"})
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			tk := fastSlowToolkit(t, cancel)
			if err := runStateful(c, ctx, tk, e.stream, "conv"); !errors.Is(err, context.Canceled) {
				t.Fatalf("err = %v, want the cancellation", err)
			}
			msgs, _ := c.ConversationStore().Get("conv")
			lrAssertTurnAtomic(t, msgs)
		})
	}
}

func TestIncompleteRunPersistsAndResumes(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			// A run stopped by verify persists its history under the id and a second
			// Ask with the same id continues from it.
			srv := newLRServer(t, e, []string{"first", "second"}, nil, false)
			var pass atomic.Bool
			c := lrClient(e, srv.URL, ClientOptions{MaxTurns: 1, Verify: func(context.Context, VerifyEvent) (VerifyOutcome, error) {
				return VerifyOutcome{OK: pass.Load(), Output: "again"}, nil
			}})
			tk := lrToolkit(t)
			res := lrAsk(t, c, e, tk, "conv", "start")
			if res.Status != "incomplete" || !res.Resumable || res.ConversationID != "conv" {
				t.Fatalf("first run = %+v", res)
			}
			stored, _ := c.ConversationStore().Get("conv")
			if !strings.Contains(mustJSON(stored), "first") || !strings.Contains(mustJSON(stored), "start") {
				t.Fatalf("incomplete run did not persist its history: %s", mustJSON(stored))
			}
			pass.Store(true)
			res = lrAsk(t, c, e, tk, "conv", "continue")
			if res.Status != "done" || res.Resumable || res.ConversationID != "conv" || res.Text != "second" {
				t.Fatalf("resumed run = %+v", res)
			}
			if !strings.Contains(srv.raw(1), "first") || !strings.Contains(srv.raw(1), "start") {
				t.Fatalf("resumed request lost the stored history: %s", srv.raw(1))
			}
		})
	}
}

func TestMaxTurnsIncompleteIsResumable(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := twoCallLLM(t, 0)
			c := CreateClient(ClientOptions{BaseURL: srv.URL, Style: e.style, Model: "m", APIKey: "k", MaxTurns: 1})
			tk, err := CreateToolkit(context.Background(), Options{Builtins: false, ExtraTools: []Tool{
				NativeTool("fast", "fast", nil, func(context.Context, map[string]any) (string, error) { return "F", nil }),
				NativeTool("slow", "slow", nil, func(context.Context, map[string]any) (string, error) { return "S", nil }),
			}})
			if err != nil {
				t.Fatal(err)
			}
			var res RunResult
			if e.stream {
				res, err = c.AskStream(context.Background(), "go", tk, "conv", func(string) {})
			} else {
				res, err = c.Ask(context.Background(), "go", tk, "conv")
			}
			if err != nil {
				t.Fatal(err)
			}
			if res.Status != "incomplete" || res.Limit != "maxTurns" || !res.Resumable || res.ConversationID != "conv" {
				t.Fatalf("result = %+v", res)
			}
			msgs, _ := c.ConversationStore().Get("conv")
			lrAssertTurnAtomic(t, msgs)
		})
	}
}

func TestCacheHitShareOnLLMMetric(t *testing.T) {
	cases := []struct {
		name  string
		style ClientStyle
		usage map[string]any
		want  float64
	}{
		{"openai includes cached in prompt", StyleOpenAI, map[string]any{"prompt_tokens": 100, "completion_tokens": 1, "total_tokens": 101, "prompt_tokens_details": map[string]any{"cached_tokens": 40}}, 0.4},
		{"anthropic adds read and write", StyleAnthropic, map[string]any{"input_tokens": 40, "output_tokens": 1, "cache_read_input_tokens": 40, "cache_creation_input_tokens": 20}, 0.4},
		{"anthropic no cache", StyleAnthropic, map[string]any{"input_tokens": 40, "output_tokens": 1}, 0},
		{"openai no cache", StyleOpenAI, map[string]any{"prompt_tokens": 40, "completion_tokens": 1, "total_tokens": 41}, 0},
	}
	for _, cs := range cases {
		for _, stream := range []bool{false, true} {
			e := parityEntry{cs.name, cs.style, stream}
			t.Run(fmt.Sprintf("%s/stream=%v", cs.name, stream), func(t *testing.T) {
				srv := newLRServer(t, e, []string{"hi"}, cs.usage, false)
				var llm []MetricEvent
				c := lrClient(e, srv.URL, ClientOptions{OnMetric: func(ev MetricEvent) {
					if ev.Event == "llm" {
						llm = append(llm, ev)
					}
				}})
				lrAsk(t, c, e, lrToolkit(t), "", "go")
				if len(llm) != 1 {
					t.Fatalf("llm events = %d", len(llm))
				}
				if d := llm[0].CacheHitShare - cs.want; d > 1e-9 || d < -1e-9 {
					t.Fatalf("CacheHitShare = %v, want %v (%+v)", llm[0].CacheHitShare, cs.want, llm[0])
				}
			})
		}
	}
}

func TestCompactionKeepsSystemAndToolsPrefixByteIdentical(t *testing.T) {
	for _, e := range parityRunEntries {
		t.Run(e.name, func(t *testing.T) {
			srv := newLRServer(t, e, []string{"ok"}, nil, true)
			c := lrClient(e, srv.URL, ClientOptions{SystemPrompt: "SYS-PREFIX", CompactOnOverflow: func(_ context.Context, ev BeforeLLMEvent) (*LLMOverride, error) {
				// Compact whole older turns only: keep the leading system message (if
				// the dialect has one in-band) and the newest turn.
				var out []any
				if m, ok := ev.Messages[0].(map[string]any); ok && m["role"] == "system" {
					out = append(out, ev.Messages[0])
				}
				return &LLMOverride{Messages: append(out, ev.Messages[len(ev.Messages)-1])}, nil
			}})
			store := c.ConversationStore()
			_ = store.Save("conv", []any{
				map[string]any{"role": "user", "content": "old question"},
				map[string]any{"role": "assistant", "content": "old answer"},
			})
			if e.style == StyleOpenAI {
				_ = store.Save("conv", []any{
					map[string]any{"role": "system", "content": "SYS-PREFIX"},
					map[string]any{"role": "user", "content": "old question"},
					map[string]any{"role": "assistant", "content": "old answer"},
				})
			}
			lrAsk(t, c, e, lrToolkit(t), "conv", "new question")
			if srv.count() != 2 {
				t.Fatalf("want overflow + retry, got %d requests", srv.count())
			}
			before, after := srv.bodies[0], srv.bodies[1]
			if mustJSON(before["tools"]) != mustJSON(after["tools"]) || before["tools"] == nil {
				t.Fatalf("tools prefix changed across compaction:\n%s\n%s", mustJSON(before["tools"]), mustJSON(after["tools"]))
			}
			prefix := func(b map[string]any) string {
				if e.style == StyleAnthropic {
					return mustJSON(b["system"])
				}
				return mustJSON(anySlice(b["messages"])[0])
			}
			if prefix(before) != prefix(after) || !strings.Contains(prefix(after), "SYS-PREFIX") {
				t.Fatalf("system prefix changed across compaction:\n%s\n%s", prefix(before), prefix(after))
			}
			if len(anySlice(after["messages"])) >= len(anySlice(before["messages"])) {
				t.Fatalf("compaction did not shrink the transcript")
			}
		})
	}
}

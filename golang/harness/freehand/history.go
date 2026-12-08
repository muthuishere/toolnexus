package freehand

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"sync"

	tn "github.com/muthuishere/toolnexus/golang"
)

// PruneEvent reports one batched prune: the call ids whose results were actually
// replaced by stubs this turn, and the turn counter it happened on.
type PruneEvent struct {
	Turn    int
	Stubbed []string
}

// History is the shared state of the history tool and its prune hook: the call ids
// the model asked to drop, queued until the next batch boundary, and the ids already
// stubbed (re-applied every turn so the prompt prefix stays stable).
type History struct {
	mu        sync.Mutex
	every     int
	onPrune   func(PruneEvent)
	pending   []string
	pruneAll  bool
	applied   map[string]bool
	turn      int
	lastApply int
}

// NewHistory builds the state. every is the batch size: queued drops are applied at
// most once per that many model calls (counted from the first call) (<=1 applies on the next call). onPrune may be nil.
func NewHistory(every int, onPrune func(PruneEvent)) *History {
	if every < 1 {
		every = 1
	}
	return &History{every: every, onPrune: onPrune, applied: map[string]bool{}, lastApply: 0}
}

func stubText(id string) string { return "[pruned by model: call " + id + "]" }

// Tool is the model-facing history tool. {"drop":["call_1",...]} queues those tool
// results to be replaced by stubs; the deprecated {"prune":true} queues every tool
// result outside the last two messages. The result's Metadata["history"] carries the
// queued ids so a host's AfterTool hook (which also sees the call's own id) can audit
// what the model dropped.
func (h *History) Tool() tn.Tool {
	return tn.Tool{Name: "history", Source: tn.SourceCustom,
		Description: "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
		InputSchema: tn.JSONSchema{"type": "object", "properties": map[string]any{
			"drop":  map[string]any{"type": "array", "items": map[string]any{"type": "string"}, "description": "tool call ids whose results to stub"},
			"prune": map[string]any{"type": "boolean", "description": "deprecated: stub every tool result except the last two messages"}}},
		Execute: func(a map[string]any, _ *tn.ToolContext) (tn.ToolResult, error) {
			var ids []string
			if raw, ok := a["drop"].([]any); ok {
				for _, v := range raw {
					if s := strings.TrimSpace(fmt.Sprint(v)); s != "" {
						ids = append(ids, s)
					}
				}
			}
			prune, _ := a["prune"].(bool)
			if len(ids) == 0 && !prune {
				return tn.ToolResult{Output: "nothing to drop: pass drop=[call ids]", IsError: true}, nil
			}
			h.mu.Lock()
			h.pending = append(h.pending, ids...)
			if prune {
				h.pruneAll = true
			}
			h.mu.Unlock()
			return tn.ToolResult{
				Output:   fmt.Sprintf("ok: %d tool result(s) queued to be stubbed", len(ids)),
				Metadata: map[string]any{"history": map[string]any{"drop": ids, "pruneAll": prune}},
			}, nil
		}}
}

// Hook returns the prune hook: it rewrites the outgoing messages so applied ids
// carry stubs. Queued ids are applied only when at least `every` model calls have
// passed since the last batch, so the prefix changes rarely. Stubbing never removes
// a message, so no tool result is orphaned.
func (h *History) Hook() *tn.Hooks {
	return &tn.Hooks{BeforeLLM: func(_ context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
		h.mu.Lock()
		defer h.mu.Unlock()
		h.turn++
		var stubbed []string
		if (len(h.pending) > 0 || h.pruneAll) && h.turn-h.lastApply >= h.every {
			present := toolResultIDs(ev.Messages)
			want := map[string]bool{}
			for _, id := range h.pending {
				want[id] = true
			}
			if h.pruneAll {
				for _, id := range toolResultIDs(ev.Messages[:max(0, len(ev.Messages)-2)]) {
					want[id] = true
				}
			}
			for _, id := range present {
				if want[id] && !h.applied[id] {
					h.applied[id] = true
					stubbed = append(stubbed, id)
				}
			}
			h.pending, h.pruneAll, h.lastApply = nil, false, h.turn
			sort.Strings(stubbed)
		}
		if len(h.applied) == 0 {
			return nil, nil
		}
		out, n := stubMessages(ev.Messages, h.applied)
		if h.onPrune != nil && len(stubbed) > 0 {
			h.onPrune(PruneEvent{Turn: h.turn, Stubbed: stubbed})
		}
		if n == 0 {
			return nil, nil
		}
		return &tn.LLMOverride{Messages: out}, nil
	}}
}

// HistoryHook is the exported building block: a prune hook over h, for hosts that
// compose their own harness.
func HistoryHook(h *History) *tn.Hooks { return h.Hook() }

// toolResultIDs lists the call ids of tool results in transcript order, for both
// the OpenAI (role "tool") and Anthropic (tool_result blocks) transcript shapes.
func toolResultIDs(msgs []any) []string {
	var ids []string
	for _, m := range msgs {
		mm, _ := m.(map[string]any)
		if mm == nil {
			continue
		}
		if mm["role"] == "tool" {
			if id, _ := mm["tool_call_id"].(string); id != "" {
				ids = append(ids, id)
			}
			continue
		}
		for _, b := range blocks(mm["content"]) {
			if b["type"] == "tool_result" {
				if id, _ := b["tool_use_id"].(string); id != "" {
					ids = append(ids, id)
				}
			}
		}
	}
	return ids
}

func blocks(content any) []map[string]any {
	switch v := content.(type) {
	case []map[string]any:
		return v
	case []any:
		var out []map[string]any
		for _, x := range v {
			if b, ok := x.(map[string]any); ok {
				out = append(out, b)
			}
		}
		return out
	}
	return nil
}

// stubMessages returns a copy of msgs with the given ids' results replaced by stubs,
// and how many it replaced. The input is not mutated.
func stubMessages(msgs []any, ids map[string]bool) ([]any, int) {
	out := make([]any, len(msgs))
	n := 0
	for i, m := range msgs {
		out[i] = m
		mm, _ := m.(map[string]any)
		if mm == nil {
			continue
		}
		if mm["role"] == "tool" {
			if id, _ := mm["tool_call_id"].(string); ids[id] {
				cp := cloneMap(mm)
				cp["content"] = stubText(id)
				out[i] = cp
				n++
			}
			continue
		}
		bs := blocks(mm["content"])
		changed := false
		nb := make([]any, 0, len(bs))
		for _, b := range bs {
			if id, _ := b["tool_use_id"].(string); b["type"] == "tool_result" && ids[id] {
				cp := cloneMap(b)
				cp["content"] = stubText(id)
				nb = append(nb, cp)
				changed = true
				n++
				continue
			}
			nb = append(nb, b)
		}
		if changed {
			cp := cloneMap(mm)
			cp["content"] = nb
			out[i] = cp
		}
	}
	return out, n
}

func cloneMap(m map[string]any) map[string]any {
	cp := make(map[string]any, len(m))
	for k, v := range m {
		cp[k] = v
	}
	return cp
}

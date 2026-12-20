package freehand

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	tn "github.com/muthuishere/toolnexus/golang"
)

// Item is one entry of transcript.json (SPEC §8D). The file never depends on the
// provider style; the harness converts items to and from the client's messages.
type Item struct {
	ID    string `json:"id"`
	Role  string `json:"role"` // user | assistant | tool | note
	Parts []Part `json:"parts,omitempty"`
	Calls []Call `json:"calls,omitempty"`
	Call  string `json:"call,omitempty"`
	Text  string `json:"text,omitempty"`
}

// Call is one tool call of an assistant item.
type Call struct {
	ID   string         `json:"id"`
	Name string         `json:"name"`
	Args map[string]any `json:"args"`
}

// Part is a text part or an attachment part. Stored attachment form: type
// image|file|audio, MimeType, Name, Blob (<sha256>.<ext> under blobs/), Bytes.
// Input form (a model edit): type image and URL (file:///abs, or a path relative
// to bash's directory).
type Part struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	MimeType string `json:"mimeType,omitempty"`
	Name     string `json:"name,omitempty"`
	Blob     string `json:"blob,omitempty"`
	Bytes    int64  `json:"bytes,omitempty"`
	URL      string `json:"url,omitempty"`
}

type transcriptFile struct {
	Items []Item `json:"items"`
}

// stateMeta is the harness's own bookkeeping next to the transcript (freehand.json).
type stateMeta struct {
	HostSeen  int     `json:"hostSeen"`
	NextID    int     `json:"nextId"`
	Calls     int     `json:"calls"`
	In        int     `json:"in"`
	Cached    int     `json:"cached"`
	Out       int     `json:"out"`
	Cost      float64 `json:"cost"`
	CostKnown bool    `json:"costKnown"`
}

// Notes the harness appends (SPEC §8D).
const (
	noteRefused  = "[harness] transcript.json was edited but could not be loaded (%s); the previous transcript is used."
	noteRollback = "[harness] the provider rejected your edited transcript.json; restored the last accepted version."
)

// runState is one run's (or one conversation's) transcript.
type runState struct {
	a     *Adapter
	mu    sync.Mutex
	dir   string
	style tn.ClientStyle
	start time.Time

	items    []Item
	meta     stateMeta
	fresh    bool   // attached by this run: the next sync applies the resume rule
	sha      string // SHA-256 of the transcript.json the harness last wrote or adopted
	size     int
	refused  string // SHA-256 of a refused file, not reported twice
	sys      any    // the leading system message of the last request (openai)
	pending  *MeterUsage
	bashTurn int
	bashK    int
	info     ctxInfo

	lastSent     []Item
	lastAccepted []Item
	since        []Item // appended after lastAccepted was taken
	accepted     bool
	editInFlight bool
	dirty        bool
}

func (st *runState) transcriptPath() string { return filepath.Join(st.dir, "transcript.json") }
func (st *runState) metaPath() string       { return filepath.Join(st.dir, "freehand.json") }

var unsafeName = regexp.MustCompile(`[^A-Za-z0-9._-]`)

// safeDirName maps a conversation id to one directory name.
func safeDirName(id string) string {
	s := unsafeName.ReplaceAllString(id, "_")
	if s != id || s == "." || s == ".." || len(s) > 80 {
		sum := sha256.Sum256([]byte(id))
		if len(s) > 60 {
			s = s[:60]
		}
		s = s + "-" + hex.EncodeToString(sum[:4])
	}
	return s
}

// attachRun opens the run's state: its directory, the stored transcript of a
// resumed conversation, and the facts for the first-message context block.
func (a *Adapter) attachRun(ctx context.Context, base *tn.Toolkit, set *toolSet, fellBack bool) *runState {
	ri, _ := tn.RunInfoFrom(ctx)
	a.mu.Lock()
	if st := a.runs[ri.ID]; st != nil {
		a.mu.Unlock()
		return st
	}
	dir, err := a.stateDirLocked(ri)
	if err != nil {
		a.mu.Unlock()
		a.stateWarn.Do(func() {
			fmt.Fprintf(warnOut, "toolnexus/freehand: cannot create the state directory (%v); this run has no transcript.json\n", err)
		})
		return nil
	}
	st := &runState{a: a, dir: dir, style: ri.Style, start: time.Now(), fresh: true}
	st.meta.CostKnown = true
	a.runs[ri.ID] = st
	a.busy[dir]++
	a.mu.Unlock()
	if st.style == "" {
		st.style = tn.StyleOpenAI
	}
	st.load()
	st.info = a.contextInfo(base, set, fellBack)
	if ri.ID != "" && ctx != nil {
		context.AfterFunc(ctx, func() { a.endRun(ri.ID, st) })
	}
	return st
}

// stateDirLocked picks (and creates) the run's state directory. a.mu is held.
func (a *Adapter) stateDirLocked(ri tn.RunInfo) (string, error) {
	base, private := a.o.StateDir, false
	if base == "" {
		if a.tempRoot == "" {
			root, err := os.MkdirTemp("", "toolnexus-freehand-state-")
			if err != nil {
				return "", err
			}
			if abs, err := filepath.Abs(root); err == nil {
				root = abs
			}
			a.tempRoot = root
		}
		base, private = a.tempRoot, true
	}
	var dir string
	switch {
	case ri.ConversationID != "":
		dir = filepath.Join(base, safeDirName(ri.ConversationID))
	case private || a.busy[base] > 0:
		id := ri.ID
		if id == "" {
			id = fmt.Sprintf("run-%d", time.Now().UnixNano())
		}
		dir = filepath.Join(base, safeDirName(id))
	default:
		dir = base
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	return dir, nil
}

// EndRun implements tn.RunEnder: the client calls it when the run returns, so
// the run's state directory is free for the next run at once.
func (a *Adapter) EndRun(ctx context.Context) {
	ri, _ := tn.RunInfoFrom(ctx)
	a.mu.Lock()
	st := a.runs[ri.ID]
	a.mu.Unlock()
	if st != nil {
		a.endRun(ri.ID, st)
	}
}

// endRun runs when the run ends (EndRun, or the run's context ending): the
// transcript is flushed and the run forgotten (a conversation's next run reloads
// it from disk). Calling it twice is harmless.
func (a *Adapter) endRun(id string, st *runState) {
	st.mu.Lock()
	if st.dirty {
		st.save()
	}
	st.mu.Unlock()
	a.mu.Lock()
	if a.runs[id] == st {
		delete(a.runs, id)
		if a.busy[st.dir]--; a.busy[st.dir] <= 0 {
			delete(a.busy, st.dir)
		}
	}
	a.mu.Unlock()
}

// runFor is the state of the run ctx belongs to (nil without one).
func (a *Adapter) runFor(ctx context.Context) *runState {
	ri, _ := tn.RunInfoFrom(ctx)
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.runs[ri.ID]
}

// load reads a stored transcript and its bookkeeping, when present.
func (st *runState) load() {
	if b, err := os.ReadFile(st.metaPath()); err == nil {
		var m stateMeta
		if json.Unmarshal(b, &m) == nil {
			st.meta = m
		}
	}
	b, err := os.ReadFile(st.transcriptPath())
	if err != nil {
		return
	}
	var tf transcriptFile
	if json.Unmarshal(b, &tf) != nil {
		return
	}
	if _, err := validateItems(tf.Items); err != nil {
		return
	}
	st.items = tf.Items
	st.sha, st.size = shaOf(b), len(b)
}

func shaOf(b []byte) string {
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func encodeTranscript(items []Item) []byte {
	if items == nil {
		items = []Item{}
	}
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	enc.SetIndent("", "  ")
	_ = enc.Encode(transcriptFile{Items: items})
	return buf.Bytes()
}

// writeAtomic writes b to p through a temp file and a rename.
func writeAtomic(p string, b []byte) error {
	f, err := os.CreateTemp(filepath.Dir(p), ".tmp-"+filepath.Base(p)+"-")
	if err != nil {
		return err
	}
	tmp := f.Name()
	if _, err := f.Write(b); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, p); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}

// save writes transcript.json and freehand.json. st.mu is held.
func (st *runState) save() {
	b := encodeTranscript(st.items)
	if err := writeAtomic(st.transcriptPath(), b); err == nil {
		st.sha, st.size = shaOf(b), len(b)
	}
	if mb, err := json.Marshal(st.meta); err == nil {
		_ = writeAtomic(st.metaPath(), mb)
	}
	st.dirty = false
}

func cloneItems(items []Item) []Item { return append([]Item(nil), items...) }

// appendItem adds it with a fresh id (unless it has one) and records it for a
// rollback. st.mu is held.
func (st *runState) appendItem(it Item) {
	if it.ID == "" {
		st.meta.NextID++
		it.ID = fmt.Sprintf("i%d", st.meta.NextID)
	}
	st.items = append(st.items, it)
	if st.accepted {
		st.since = append(st.since, it)
	}
	st.dirty = true
}

func (st *runState) note(text string) { st.appendItem(Item{Role: "note", Text: text}) }

// sync brings the transcript up to date at a turn boundary: it adopts (or refuses)
// a model edit of the file, appends the messages the loop added since the last
// sync, then the notes, and writes the file. st.mu is held.
func (st *runState) sync(msgs []any, when string) {
	adopt := st.checkEdit(when)
	before := len(st.items)
	fresh := st.newMessages(msgs)
	newItems, attached := st.fromWire(fresh)
	if len(st.items) == 0 && adopt == nil {
		if block := st.contextBlock(attached); block != "" {
			st.items = append(st.items, Item{ID: "c0", Role: "user", Parts: []Part{{Type: "text", Text: block}}})
			st.dirty = true
		}
	}
	for _, it := range newItems {
		st.appendItem(it)
	}
	if adopt != nil {
		t := len(st.items) - before
		msg := fmt.Sprintf("[harness] loaded your edited transcript.json (%d -> %d items", adopt.ItemsBefore, adopt.ItemsAfter)
		if t > 0 {
			msg += fmt.Sprintf("; the %d items of the current turn were appended after them", t)
		}
		st.note(msg + ").")
	}
	if st.pending != nil {
		if !st.a.o.NoMeter && st.pending.Line != "" {
			st.note(st.pending.Line)
		}
		st.pending = nil
	}
	if st.dirty {
		st.save()
	}
	if adopt != nil && st.a.o.OnTranscriptEdit != nil {
		ev := *adopt
		ev.Turn = st.meta.Calls
		st.a.o.OnTranscriptEdit(ev)
	}
}

// newMessages are the loop messages not yet in the transcript. st.mu is held.
func (st *runState) newMessages(msgs []any) []any {
	var out []any
	switch {
	case st.fresh && len(st.items) > 0 && len(msgs) <= st.meta.HostSeen:
		// a resumed conversation whose host history is no longer than when the
		// file was last synced: the host rewound or dropped turns, so the file no
		// longer describes it. Rebuild from the host's history (keeping c0).
		st.items = keepContextBlock(st.items)
		out = msgs
	case st.fresh && len(st.items) > 0:
		// a resumed conversation: the host's history is already in the file
		if st.meta.HostSeen > 0 && len(msgs) > st.meta.HostSeen && !isSystem(msgs[st.meta.HostSeen]) {
			out = msgs[st.meta.HostSeen:]
		} else {
			out = trailingTurn(msgs)
		}
	case len(msgs) >= st.meta.HostSeen:
		out = msgs[st.meta.HostSeen:]
	default:
		// the host shortened its working transcript (a reactive compaction): rebuild
		st.items = keepContextBlock(st.items)
		out = msgs
	}
	st.fresh = false
	st.meta.HostSeen = len(msgs)
	return out
}

// keepContextBlock is items reduced to the first-message context block (c0).
func keepContextBlock(items []Item) []Item {
	var keep []Item
	for _, it := range items {
		if it.ID == "c0" {
			keep = append(keep, it)
		}
	}
	return keep
}

// currentSystem is the system message to send: a stored system message (a
// resumed conversation) carries the transcript path an earlier run filled in,
// often a private directory removed since, so the core text inside it is
// pointed at this run's transcript.json.
func (a *Adapter) currentSystem(st *runState, sys any) any {
	m, _ := sys.(map[string]any)
	text, ok := m["content"].(string)
	if !ok {
		return sys
	}
	path := a.o.TranscriptPathInShell
	if path == "" {
		path = st.transcriptPath()
	}
	fixed := rerenderPath(text, a.coreText(), path)
	if fixed == text {
		return sys
	}
	out := make(map[string]any, len(m))
	for k, v := range m {
		out[k] = v
	}
	out["content"] = fixed
	return out
}

// rerenderPath replaces, in system, the core text as rendered with any
// transcript path by the core text rendered with path.
func rerenderPath(system, core, path string) string {
	if path == "" || !strings.Contains(core, TranscriptPlaceholder) {
		return system
	}
	parts := strings.Split(core, TranscriptPlaceholder)
	var b strings.Builder
	for i, p := range parts {
		if i > 0 {
			if p == "" && i == len(parts)-1 {
				b.WriteString(`[^\n]*`)
			} else {
				b.WriteString(`[^\n]*?`)
			}
		}
		b.WriteString(regexp.QuoteMeta(p))
	}
	re, err := regexp.Compile(b.String())
	if err != nil {
		return system
	}
	return re.ReplaceAllLiteralString(system, strings.ReplaceAll(core, TranscriptPlaceholder, path))
}

// trailingTurn is the messages after the last assistant or tool message.
func trailingTurn(msgs []any) []any {
	for i := len(msgs) - 1; i >= 0; i-- {
		m, _ := msgs[i].(map[string]any)
		if m == nil {
			continue
		}
		switch m["role"] {
		case "assistant", "tool", "model":
			return msgs[i+1:]
		}
		if hasToolResult(m) {
			return msgs[i+1:]
		}
	}
	return msgs
}

func isSystem(m any) bool {
	mm, _ := m.(map[string]any)
	return mm != nil && mm["role"] == "system"
}

// checkEdit compares transcript.json with what the harness last wrote and adopts
// a valid edit (nil when there is none or it was refused). st.mu is held.
func (st *runState) checkEdit(when string) *TranscriptEdit {
	b, err := os.ReadFile(st.transcriptPath())
	if err != nil || st.sha == "" {
		return nil // never written yet, or removed: the harness writes it again
	}
	sum := shaOf(b)
	if sum == st.sha || sum == st.refused {
		return nil
	}
	ev := TranscriptEdit{When: when, ItemsBefore: len(st.items), BytesBefore: st.size, BytesAfter: len(b)}
	var tf transcriptFile
	var raw map[string]json.RawMessage
	reason := ""
	if err := json.Unmarshal(b, &raw); err != nil {
		reason = "not valid JSON: " + err.Error()
	} else if r, ok := raw["items"]; !ok || len(bytes.TrimSpace(r)) == 0 || bytes.TrimSpace(r)[0] != '[' {
		reason = "no items array"
	} else if err := json.Unmarshal(b, &tf); err != nil {
		reason = "an item is not a valid object: " + err.Error()
	} else if items, err := validateItems(tf.Items); err != nil {
		reason = err.Error()
	} else {
		tf.Items = items
	}
	if reason != "" {
		st.refused = sum
		ev.Result, ev.Reason, ev.ItemsAfter = "refused", reason, len(tf.Items)
		st.note(fmt.Sprintf(noteRefused, reason))
		if st.a.o.OnTranscriptEdit != nil {
			e := ev
			e.Turn = st.meta.Calls
			st.a.o.OnTranscriptEdit(e)
		}
		return nil
	}
	st.loadInputParts(tf.Items)
	for i := range tf.Items {
		if tf.Items[i].ID == "" {
			st.meta.NextID++
			tf.Items[i].ID = fmt.Sprintf("i%d", st.meta.NextID)
		}
	}
	st.items = tf.Items
	st.sha, st.size = sum, len(b)
	st.editInFlight = true
	st.dirty = true
	ev.Result, ev.ItemsAfter = "adopted", len(tf.Items)
	return &ev
}

// validateItems checks the shape SPEC §8D requires of the file.
func validateItems(items []Item) ([]Item, error) {
	if len(items) == 0 {
		return nil, fmt.Errorf("no items")
	}
	if items[0].Role != "user" {
		return nil, fmt.Errorf("the first item is not a user item")
	}
	open := map[string]bool{} // calls of the latest assistant item still waiting for a result
	seen := map[string]bool{}
	for i, it := range items {
		label := it.ID
		if label == "" {
			label = fmt.Sprintf("#%d", i+1)
		}
		switch it.Role {
		case "user", "note":
		case "assistant":
			if len(open) > 0 {
				return nil, fmt.Errorf("call %s has no tool result", firstKey(open))
			}
			for _, c := range it.Calls {
				if c.ID == "" || c.Name == "" {
					return nil, fmt.Errorf("item %s has a call without an id or name", label)
				}
				if seen[c.ID] {
					return nil, fmt.Errorf("call id %s is used twice", c.ID)
				}
				seen[c.ID] = true
				open[c.ID] = true
			}
		case "tool":
			if !open[it.Call] {
				if seen[it.Call] {
					return nil, fmt.Errorf("call %s has more than one tool result, or its result does not follow the assistant item that made it", it.Call)
				}
				return nil, fmt.Errorf("tool result %s answers no call", label)
			}
			delete(open, it.Call)
		default:
			return nil, fmt.Errorf("item %s has unknown role %q", label, it.Role)
		}
	}
	if len(open) > 0 {
		return nil, fmt.Errorf("call %s has no tool result", firstKey(open))
	}
	return items, nil
}

func firstKey(m map[string]bool) string {
	best := ""
	for k := range m {
		if best == "" || k < best {
			best = k
		}
	}
	return best
}

// transcriptHooks are the default surface's hooks: sync and render before every
// model call, the meter after it, sync at every round boundary.
func (a *Adapter) transcriptHooks() *tn.Hooks {
	return &tn.Hooks{
		BeforeLLM: func(ctx context.Context, ev tn.BeforeLLMEvent) (*tn.LLMOverride, error) {
			st := a.runFor(ctx)
			if st == nil {
				return nil, nil
			}
			st.mu.Lock()
			defer st.mu.Unlock()
			if len(ev.Messages) > 0 && isSystem(ev.Messages[0]) {
				st.sys = a.currentSystem(st, ev.Messages[0])
			} else {
				st.sys = nil
			}
			st.sync(ev.Messages, "before-call")
			send := st.render()
			st.lastSent = cloneItems(st.items)
			if a.o.KeepHistoryTool {
				if ov, err := a.history.Hook().BeforeLLM(ctx, tn.BeforeLLMEvent{Messages: send, Turn: ev.Turn}); err == nil && ov != nil && ov.Messages != nil {
					send = ov.Messages
				}
			}
			return &tn.LLMOverride{Send: send}, nil
		},
		AfterLLM: func(ctx context.Context, ev tn.AfterLLMEvent) error {
			if st := a.runFor(ctx); st != nil {
				st.observe(ev)
			}
			return nil
		},
		AfterRound: func(ctx context.Context, ev tn.AfterRoundEvent) (*tn.RoundInjection, error) {
			if st := a.runFor(ctx); st != nil {
				st.mu.Lock()
				st.sync(ev.Messages, "after-round")
				st.mu.Unlock()
			}
			return nil, nil
		},
	}
}

// onRejected restores the last transcript the provider accepted when it refused
// a request that carried an adopted edit, and retries the call once with it.
func (a *Adapter) onRejected(ctx context.Context, ev tn.RejectedEvent) (*tn.LLMOverride, error) {
	st := a.runFor(ctx)
	if st == nil {
		return nil, nil
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	if !st.editInFlight || !st.accepted {
		return nil, nil
	}
	if ev.Status != 400 && !(ev.Status == 422 && mentionsMessages(ev.Body)) {
		return nil, nil
	}
	before, bytesBefore := len(st.items), st.size
	restored := append(cloneItems(st.lastAccepted), st.since...)
	st.items = nil
	for _, it := range restored {
		st.items = append(st.items, it)
	}
	st.since = append([]Item(nil), st.since...)
	st.editInFlight = false
	st.note(noteRollback)
	st.save()
	if a.o.OnTranscriptEdit != nil {
		a.o.OnTranscriptEdit(TranscriptEdit{Turn: st.meta.Calls, When: "rejected", ItemsBefore: before, ItemsAfter: len(st.items),
			BytesBefore: bytesBefore, BytesAfter: st.size, Result: "rolled back"})
	}
	send := st.render()
	st.lastSent = cloneItems(st.items)
	return &tn.LLMOverride{Send: send}, nil
}

func mentionsMessages(body string) bool {
	b := strings.ToLower(body)
	return strings.Contains(b, "message") || strings.Contains(b, "input")
}

// observe records one model call: the meter's numbers, and that the request was
// accepted (the transcript it carried becomes the rollback point).
func (st *runState) observe(ev tn.AfterLLMEvent) {
	st.mu.Lock()
	defer st.mu.Unlock()
	st.meta.Calls++
	st.lastAccepted, st.since, st.accepted = st.lastSent, nil, true
	st.editInFlight = false
	st.dirty = true
	u := ev.Usage
	if u.PromptTokens+u.CompletionTokens+u.CacheReadTokens+u.CacheWriteTokens == 0 {
		return // no usage reported: no meter line
	}
	ctxTokens := u.PromptTokens + u.CacheWriteTokens
	if st.style == tn.StyleAnthropic {
		ctxTokens += u.CacheReadTokens // anthropic's input_tokens excludes the cache
	}
	mu := MeterUsage{Model: ev.Model, ContextTokens: ctxTokens, PromptTokens: u.PromptTokens, CompletionTokens: u.CompletionTokens,
		CacheReadTokens: u.CacheReadTokens, CacheWriteTokens: u.CacheWriteTokens, Turn: st.meta.Calls}
	if ctxTokens > 0 {
		mu.CacheHitShare = float64(u.CacheReadTokens) / float64(ctxTokens)
	}
	st.meta.In += ctxTokens
	st.meta.Cached += u.CacheReadTokens
	st.meta.Out += u.CompletionTokens
	cost := st.a.o.Cost
	if cost == nil && st.a.o.Meter != nil {
		cost = st.a.o.Meter.Cost
	}
	if cost == nil {
		st.meta.CostKnown = false
	} else if usd, ok := cost(mu); ok && st.meta.CostKnown {
		st.meta.Cost += usd
	} else {
		st.meta.CostKnown = false
	}
	if !st.a.o.NoMeter {
		mu.Line = st.meterLine(ctxTokens)
	}
	st.pending = &mu
	if st.a.o.OnMeter != nil {
		st.a.o.OnMeter(mu)
	}
}

// meterLine renders SPEC §8D's meter note.
func (st *runState) meterLine(ctxTokens int) string {
	var b strings.Builder
	fmt.Fprintf(&b, "[harness] turn %d | context %s", st.meta.Calls, thousands(ctxTokens))
	if w := st.a.o.ContextWindow; w > 0 {
		fmt.Fprintf(&b, " / %s", thousands(w))
	}
	fmt.Fprintf(&b, " tokens | total in %s (cached %s) out %s", thousands(st.meta.In), thousands(st.meta.Cached), thousands(st.meta.Out))
	if st.meta.CostKnown {
		fmt.Fprintf(&b, " | $%.2f", st.meta.Cost)
	}
	fmt.Fprintf(&b, " | %.1f min elapsed", nowFunc().Sub(st.start).Minutes())
	return b.String()
}

// nowFunc is the clock (tests pin it).
var nowFunc = time.Now

func thousands(n int) string {
	s := fmt.Sprint(n)
	neg := strings.HasPrefix(s, "-")
	if neg {
		s = s[1:]
	}
	var out []byte
	for i := range s {
		if i > 0 && (len(s)-i)%3 == 0 {
			out = append(out, ',')
		}
		out = append(out, s[i])
	}
	if neg {
		return "-" + string(out)
	}
	return string(out)
}

// saveOutput keeps one bash call's full output under outputs/ and returns its
// path ("" when it could not be written).
func (st *runState) saveOutput(out string) string {
	st.mu.Lock()
	turn := st.meta.Calls
	if st.bashTurn != turn {
		st.bashTurn, st.bashK = turn, 0
	}
	st.bashK++
	k := st.bashK
	st.mu.Unlock()
	dir := filepath.Join(st.dir, "outputs")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return ""
	}
	p := filepath.Join(dir, fmt.Sprintf("t%03d_c%d.txt", turn, k))
	if err := os.WriteFile(p, []byte(out), 0o600); err != nil {
		return ""
	}
	return p
}

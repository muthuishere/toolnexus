package toolnexus

import (
	"context"
	"errors"
	"fmt"
	"sort"
	"sync"
	"sync/atomic"
	"time"
)

// HarnessAPI is the version of the Harness interface. A harness built for another
// value is refused at registration (RegisterHarness).
const HarnessAPI = 1

// Harness is the seam between the tool-calling loop and a "harness style" (a
// small prompt plus a particular tool surface such as freehand's bash). A style
// composes with the host: it adds to the host's toolkit, appends to the host's
// system prompt and chains after the host's hooks. It never replaces any of them.
// A client with no Harness is byte-identical to one built before this seam existed.
type Harness interface {
	// Tools returns the toolkit the loop runs for this turn: base plus the
	// harness's tools (and any replaced or hidden ones). base may be nil. It is
	// called once per run, so it must be cheap and must not mutate base.
	Tools(base *Toolkit) *Toolkit
	// Prompt receives the host's system prompt and returns the one to use.
	Prompt(base string) string
	// Hooks are chained after the host's (see ChainHooks). May be nil.
	Hooks() *Hooks
	// ClientOverrides are options the harness wants on the client; may be nil.
	// The client merges them: a host's explicit budgets always win.
	ClientOverrides() *ClientOverrides
	// Close releases what the harness holds. It MUST be idempotent.
	Close() error
}

// ClientOverrides are what a harness may ask of the client. They never overwrite a
// host's budget (MaxTurns, TimeoutMs, retries) and never replace a host callback.
type ClientOverrides struct {
	// DisableCompaction clears ClientOptions.CompactOnOverflow (the style manages
	// its own context).
	DisableCompaction bool
	// DisableStopRecovery turns ClientOptions.StopRecovery off.
	DisableStopRecovery bool
	// MaxTurns is a suggested cap, used ONLY when the host left MaxTurns at 0.
	MaxTurns int
	// OnMetric is chained after the host's OnMetric (host first).
	OnMetric func(MetricEvent)
	// OnRejected is offered a request the provider refused with a status that is
	// not a context overflow (e.g. 400 or 422), at most once per turn, before the
	// error ends the run. A non-nil override with Messages or Send set retries the
	// call once with it; nil lets the error stand. Freehand uses it to roll back an
	// edited transcript the provider rejected. Layered harnesses are asked in
	// order; the first override wins.
	OnRejected func(ctx context.Context, ev RejectedEvent) (*LLMOverride, error)
}

// RejectedEvent is passed to ClientOverrides.OnRejected.
type RejectedEvent struct {
	Turn int
	// Status and Body are the provider's (Body redacted, as on ProviderError).
	Status int
	Body   string
	// Messages is what the refused request carried (LLMOverride.Send when set).
	Messages []any
}

// RunInfo identifies the run a hook, tool or harness call belongs to. The loop
// puts it on the run's context (hooks' ctx, ToolContext.Ctx); read it with
// RunInfoFrom. It lets a harness keep per-run state when one client serves
// several runs at once.
type RunInfo struct {
	// ID is unique per run in this process.
	ID string
	// ConversationID is the Ask / AskStream / StreamWithID id; empty for Run.
	ConversationID string
	// Style is the client's provider style.
	Style ClientStyle
}

type runInfoKey struct{}
type convIDKey struct{}

var runSeq atomic.Int64

// RunInfoFrom returns the run a context belongs to.
func RunInfoFrom(ctx context.Context) (RunInfo, bool) {
	if ctx == nil {
		return RunInfo{}, false
	}
	ri, ok := ctx.Value(runInfoKey{}).(RunInfo)
	return ri, ok
}

func withConversationID(ctx context.Context, id string) context.Context {
	if id == "" {
		return ctx
	}
	if ctx == nil { // Run/Ask accept a nil ctx (treated as Background)
		ctx = context.Background()
	}
	return context.WithValue(ctx, convIDKey{}, id)
}

// startRun starts a run: a fresh RunInfo (an outer one is replaced) and, when a
// harness is set, a context the caller cancels when the run ends, so a harness
// that keyed state to the run (RunTools, context.AfterFunc) sees the run end
// even when the host's context never ends. Without a harness cancel is a no-op.
func (c *Client) startRun(ctx context.Context) (context.Context, context.CancelFunc) {
	ctx = withRunInfo(ctx, c.opts.Style)
	if len(c.harnesses) == 0 {
		return ctx, func() {}
	}
	ctx, cancel := context.WithCancel(ctx)
	return ctx, func() {
		// synchronous, before Run returns: context.AfterFunc callbacks run on
		// their own goroutine, too late for a run that starts right after
		for _, h := range c.harnesses {
			if re, ok := h.(RunEnder); ok {
				re.EndRun(ctx)
			}
		}
		cancel()
	}
}

// RunEnder is optional: the client calls EndRun with the run's context when the
// run (or stream) returns, before control goes back to the caller.
type RunEnder interface {
	EndRun(ctx context.Context)
}

// withRunInfo sets a fresh RunInfo (an outer one is replaced).
func withRunInfo(ctx context.Context, style ClientStyle) context.Context {
	if ctx == nil { // Run/Ask accept a nil ctx (treated as Background)
		ctx = context.Background()
	}
	conv, _ := ctx.Value(convIDKey{}).(string)
	if style == "" {
		style = StyleOpenAI
	}
	return context.WithValue(ctx, runInfoKey{}, RunInfo{ID: fmt.Sprintf("run-%d-%d", time.Now().UnixNano(), runSeq.Add(1)), ConversationID: conv, Style: style})
}

// RunTools is optional: a harness that implements it gets the run's context
// (RunInfoFrom) when the loop builds the run's toolkit, in place of Tools.
type RunTools interface {
	ToolsForRun(ctx context.Context, base *Toolkit) *Toolkit
}

// sendOr is the message list a request carries: send when set, else messages.
func sendOr(send, messages []any) []any {
	if send != nil {
		return send
	}
	return messages
}

// applyRejected applies an OnRejected override to the working and sent lists.
func applyRejected(ov *LLMOverride, messages, send []any) ([]any, []any) {
	if ov.Messages != nil {
		messages = ov.Messages
	}
	if ov.Send != nil {
		send = ov.Send
	}
	return messages, send
}

// harnessRejected offers a refused request to the harnesses' OnRejected once per
// turn. A context overflow is left to CompactOnOverflow.
func (c *Client) harnessRejected(ctx context.Context, callErr error, asked *bool, sent []any, turn int) (*LLMOverride, bool, error) {
	if c.opts.onRejected == nil || *asked {
		return nil, false, nil
	}
	var pe *ProviderError
	if !errors.As(callErr, &pe) || IsContextOverflow(pe.Status, pe.Body) {
		return nil, false, nil
	}
	*asked = true
	ov, err := c.opts.onRejected(ctx, RejectedEvent{Turn: turn, Status: pe.Status, Body: pe.Body, Messages: sent})
	if err != nil {
		return nil, false, err
	}
	if ov == nil || (ov.Messages == nil && ov.Send == nil) {
		return nil, false, nil
	}
	return ov, true, nil
}

// streamUsage is one streamed call's usage: the run's sums minus their values
// before the call.
func streamUsage(u Usage, p, c, cr, cw int) Usage {
	out := Usage{PromptTokens: u.PromptTokens - p, CompletionTokens: u.CompletionTokens - c,
		CacheReadTokens: u.CacheReadTokens - cr, CacheWriteTokens: u.CacheWriteTokens - cw}
	out.TotalTokens = out.PromptTokens + out.CompletionTokens
	return out
}

// HarnessFactory builds a harness from a style-specific config value.
type HarnessFactory func(config any) (Harness, error)

// HarnessInfo is one registered harness, for doctor-style listings.
type HarnessInfo struct {
	Name string
	API  int
}

// UnknownHarnessError is returned when a harness name is not registered.
type UnknownHarnessError struct {
	Name       string
	Registered []string
}

func (e *UnknownHarnessError) Error() string {
	return fmt.Sprintf("toolnexus: unknown harness %q (registered: %v)", e.Name, e.Registered)
}

// HarnessAPIError is returned when a harness is built for another HarnessAPI.
type HarnessAPIError struct {
	Name      string
	Got, Want int
}

func (e *HarnessAPIError) Error() string {
	return fmt.Sprintf("toolnexus: harness %q targets harnessApi %d, this build is %d", e.Name, e.Got, e.Want)
}

var harnessReg = struct {
	sync.RWMutex
	m map[string]harnessEntry
}{m: map[string]harnessEntry{}}

type harnessEntry struct {
	api int
	f   HarnessFactory
}

// RegisterHarness registers a harness style under name. api is the HarnessAPI the
// adapter was built for; any other value is refused. Registering a name twice
// replaces the earlier factory.
func RegisterHarness(name string, api int, f HarnessFactory) error {
	if name == "" || f == nil {
		return fmt.Errorf("toolnexus: RegisterHarness needs a name and a factory")
	}
	if api != HarnessAPI {
		return &HarnessAPIError{Name: name, Got: api, Want: HarnessAPI}
	}
	harnessReg.Lock()
	harnessReg.m[name] = harnessEntry{api: api, f: f}
	harnessReg.Unlock()
	return nil
}

// LookupHarness builds the harness registered under name with config.
func LookupHarness(name string, config any) (Harness, error) {
	harnessReg.RLock()
	e, ok := harnessReg.m[name]
	harnessReg.RUnlock()
	if !ok {
		return nil, &UnknownHarnessError{Name: name, Registered: harnessNames()}
	}
	return e.f(config)
}

func harnessNames() []string {
	harnessReg.RLock()
	defer harnessReg.RUnlock()
	out := make([]string, 0, len(harnessReg.m))
	for n := range harnessReg.m {
		out = append(out, n)
	}
	sort.Strings(out)
	return out
}

// Harnesses lists the registered harnesses (name + harnessApi), sorted by name.
// An empty list means only the default loop is available.
func Harnesses() []HarnessInfo {
	harnessReg.RLock()
	defer harnessReg.RUnlock()
	out := make([]HarnessInfo, 0, len(harnessReg.m))
	for n, e := range harnessReg.m {
		out = append(out, HarnessInfo{Name: n, API: e.api})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
}

// CreateClientE is CreateClient that also resolves ClientOptions.HarnessName from
// the registry, failing (naming the harness) when it is unknown.
func CreateClientE(opts ClientOptions) (*Client, error) {
	if opts.Harness == nil && opts.HarnessName != "" {
		h, err := LookupHarness(opts.HarnessName, opts.HarnessConfig)
		if err != nil {
			return nil, err
		}
		opts.Harness = h
	}
	return CreateClient(opts), nil
}

// WithHarness returns a client that runs h over this one: same transport, store and
// metrics, host options intact, h's hooks chained after the host's, its prompt
// applied and its tools added. The receiver is not modified. Layering several
// harnesses applies them in call order.
func (c *Client) WithHarness(h Harness) *Client {
	if h == nil {
		return c
	}
	hs := append(append([]Harness{}, c.harnesses...), h)
	return &Client{opts: applyHarness(c.opts, h), http: c.http, store: c.store, registry: c.registry, harnesses: hs}
}

// Close closes every harness layered on this client (idempotent harnesses make this
// idempotent). It does not close toolkits.
func (c *Client) Close() error {
	var first error
	for _, h := range c.harnesses {
		if err := h.Close(); err != nil && first == nil {
			first = err
		}
	}
	return first
}

func (c *Client) withHarnessTools(ctx context.Context, tk *Toolkit) *Toolkit {
	for _, h := range c.harnesses {
		var out *Toolkit
		if rt, ok := h.(RunTools); ok {
			out = rt.ToolsForRun(ctx, tk)
		} else {
			out = h.Tools(tk)
		}
		if out != nil {
			tk = out
		}
	}
	return tk
}

// HostHooksUser is optional: a harness that implements it is told the hooks the
// client had before the harness's own were chained on (the host's, plus those of
// harnesses layered earlier), when it is layered with ClientOptions.Harness or
// WithHarness. Freehand passes them to calls made through tn-tool, so wrapping an
// adapter never silently skips the host's permission hooks.
type HostHooksUser interface {
	UseHostHooks(h *Hooks)
}

// applyHarness merges h into opts without overwriting anything the host set.
func applyHarness(opts ClientOptions, h Harness) ClientOptions {
	if u, ok := h.(HostHooksUser); ok {
		u.UseHostHooks(opts.Hooks)
	}
	opts.Hooks = ChainHooks(opts.Hooks, h.Hooks())
	opts.SystemPrompt = h.Prompt(opts.SystemPrompt)
	if ov := h.ClientOverrides(); ov != nil {
		if ov.DisableCompaction {
			opts.CompactOnOverflow = nil
		}
		if ov.DisableStopRecovery {
			opts.StopRecovery = false
		}
		if opts.MaxTurns == 0 && ov.MaxTurns > 0 {
			opts.MaxTurns = ov.MaxTurns
		}
		if ov.OnRejected != nil {
			if prev, mine := opts.onRejected, ov.OnRejected; prev == nil {
				opts.onRejected = mine
			} else {
				opts.onRejected = func(ctx context.Context, ev RejectedEvent) (*LLMOverride, error) {
					if o, err := prev(ctx, ev); err != nil || o != nil {
						return o, err
					}
					return mine(ctx, ev)
				}
			}
		}
		if ov.OnMetric != nil {
			host, mine := opts.OnMetric, ov.OnMetric
			opts.OnMetric = func(ev MetricEvent) {
				if host != nil {
					host(ev)
				}
				mine(ev)
			}
		}
	}
	opts.Harness = nil
	return opts
}

// MapTools returns a new Toolkit that shares tk's MCP and skill sources and whose
// tools are tk's passed through fn in order: fn returns the tool to keep (possibly
// replaced) or false to drop it. tk is not modified. Closing the result closes the
// shared MCP connections, so close only one of them. A nil tk maps to an empty toolkit.
func (tk *Toolkit) MapTools(fn func(Tool) (Tool, bool)) *Toolkit {
	out := &Toolkit{byName: map[string]Tool{}}
	if tk == nil {
		return out
	}
	tk.mu.RLock()
	defer tk.mu.RUnlock()
	out.mcp, out.skill = tk.mcp, tk.skill
	out.a2aConfig, out.mcpServerConfig = tk.a2aConfig, tk.mcpServerConfig
	out.systemPrompt = tk.systemPrompt
	for _, name := range tk.order {
		t, keep := fn(tk.byName[name])
		if !keep {
			continue
		}
		out.order = append(out.order, t.Name)
		out.byName[t.Name] = t
	}
	return out
}

// ChainHooks composes hook sets in argument order (put the host first): BeforeLLM,
// BeforeTool and AfterTool run in sequence, each seeing the previous one's rewrite
// (a BeforeTool Result short-circuits the rest); AfterLLM all run; AfterRound
// injections are concatenated. Any error aborts, as for a single hook. Nil sets
// and nil fields are skipped; the result is nil when nothing is set.
func ChainHooks(hs ...*Hooks) *Hooks {
	var live []*Hooks
	for _, h := range hs {
		if h != nil {
			live = append(live, h)
		}
	}
	switch len(live) {
	case 0:
		return nil
	case 1:
		return live[0]
	}
	out := &Hooks{}
	var bl []func(context.Context, BeforeLLMEvent) (*LLMOverride, error)
	var al []func(context.Context, AfterLLMEvent) error
	var bt []func(context.Context, BeforeToolEvent) (*ToolOverride, error)
	var at []func(context.Context, AfterToolEvent) (*ToolOverride, error)
	var ar []func(context.Context, AfterRoundEvent) (*RoundInjection, error)
	for _, h := range live {
		if h.BeforeLLM != nil {
			bl = append(bl, h.BeforeLLM)
		}
		if h.AfterLLM != nil {
			al = append(al, h.AfterLLM)
		}
		if h.BeforeTool != nil {
			bt = append(bt, h.BeforeTool)
		}
		if h.AfterTool != nil {
			at = append(at, h.AfterTool)
		}
		if h.AfterRound != nil {
			ar = append(ar, h.AfterRound)
		}
	}
	if len(bl) > 0 {
		out.BeforeLLM = func(ctx context.Context, ev BeforeLLMEvent) (*LLMOverride, error) {
			var merged *LLMOverride
			for _, f := range bl {
				ov, err := f(ctx, ev)
				if err != nil {
					return merged, err
				}
				if ov == nil {
					continue
				}
				if merged == nil {
					merged = &LLMOverride{}
				}
				if ov.Messages != nil {
					merged.Messages, ev.Messages = ov.Messages, ov.Messages
				}
				if ov.Tools != nil {
					merged.Tools, ev.Tools = ov.Tools, ov.Tools
				}
				if ov.Model != "" {
					merged.Model, ev.Model = ov.Model, ov.Model
				}
				if ov.Send != nil {
					merged.Send = ov.Send
				}
			}
			return merged, nil
		}
	}
	if len(al) > 0 {
		out.AfterLLM = func(ctx context.Context, ev AfterLLMEvent) error {
			for _, f := range al {
				if err := f(ctx, ev); err != nil {
					return err
				}
			}
			return nil
		}
	}
	if len(bt) > 0 {
		out.BeforeTool = func(ctx context.Context, ev BeforeToolEvent) (*ToolOverride, error) {
			var merged *ToolOverride
			for _, f := range bt {
				ov, err := f(ctx, ev)
				if err != nil {
					return merged, err
				}
				if ov == nil {
					continue
				}
				if merged == nil {
					merged = &ToolOverride{}
				}
				if ov.Result != nil {
					merged.Result = ov.Result
					return merged, nil
				}
				if ov.Args != nil {
					merged.Args, ev.Args = ov.Args, ov.Args
				}
			}
			return merged, nil
		}
	}
	if len(at) > 0 {
		out.AfterTool = func(ctx context.Context, ev AfterToolEvent) (*ToolOverride, error) {
			var merged *ToolOverride
			for _, f := range at {
				ov, err := f(ctx, ev)
				if err != nil {
					return merged, err
				}
				if ov == nil {
					continue
				}
				if merged == nil {
					merged = &ToolOverride{}
				}
				if ov.Result != nil {
					merged.Result, ev.Result = ov.Result, *ov.Result
				}
				if ov.Args != nil {
					merged.Args, ev.Args = ov.Args, ov.Args
				}
			}
			return merged, nil
		}
	}
	if len(ar) > 0 {
		out.AfterRound = func(ctx context.Context, ev AfterRoundEvent) (*RoundInjection, error) {
			var merged *RoundInjection
			for _, f := range ar {
				inj, err := f(ctx, ev)
				if err != nil {
					return merged, err
				}
				if inj == nil {
					continue
				}
				if merged == nil {
					merged = &RoundInjection{}
				}
				merged.Inject = append(merged.Inject, inj.Inject...)
			}
			return merged, nil
		}
	}
	return out
}

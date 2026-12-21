// Unified LLM client — the host loop. Give it a base URL + a style
// ("openai" | "anthropic"), and it runs the tool-calling agent loop against a
// Toolkit. Mirrors js/src/client.ts and SPEC.md §8.

package toolnexus

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math"
	"math/rand"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ClientStyle selects the wire format.
type ClientStyle string

const (
	StyleOpenAI    ClientStyle = "openai"
	StyleAnthropic ClientStyle = "anthropic"
)

// ClientOptions configures CreateClient.
type ClientOptions struct {
	// Harness (opt-in, SPEC harness seam) layers a harness style over this client: its
	// hooks chain after Hooks, its prompt is applied to SystemPrompt, and its tools
	// are added to every toolkit the loop runs. nil => behaviour is byte-identical.
	Harness Harness
	// HarnessName/HarnessConfig select a registered harness by name for CreateClientE.
	HarnessName   string
	HarnessConfig any
	// onRejected is the harnesses' ClientOverrides.OnRejected, merged by applyHarness.
	onRejected func(ctx context.Context, ev RejectedEvent) (*LLMOverride, error)
	BaseURL    string
	Style      ClientStyle
	Model      string
	// APIKey; if empty, read from APIKeyEnv, else from the ONE env var that
	// belongs to the BaseURL host: https://api.openai.com → OPENAI_API_KEY,
	// https://api.anthropic.com → ANTHROPIC_API_KEY, https://openrouter.ai →
	// OPENROUTER_API_KEY. Any other host (or plain http) needs APIKey or
	// APIKeyEnv — a key is never sent to a host it does not belong to. Never printed.
	APIKey string
	// APIKeyEnv names the env var to read the key from (the NAME, never the
	// value) when APIKey is empty — for a host not in the table above.
	APIKeyEnv string
	// Headers are extra request headers.
	Headers map[string]string
	// SystemPrompt is prepended to the toolkit's SkillsPrompt().
	SystemPrompt string
	// MaxTurns caps the tool-calling loop; 0 ⇒ 10.
	MaxTurns int
	// StopRecovery (SPEC §8 "Stop-reason recovery", default false) answers a malformed tool
	// call with a corrective message (once), a truncated reply (length/max_tokens) with a
	// continue message (up to 3 times, text joined) and an empty answer (e.g. thinking-only
	// end_turn) with a nudge (once). Off ⇒ the loop is unchanged.
	StopRecovery bool
	// CompactOnOverflow (SPEC §7F.1) is called when the provider rejects a call
	// as a context overflow (see IsContextOverflow) — typically a compactor with
	// a tighter budget than the proactive BeforeLLM one. Returning strictly fewer
	// Messages replaces the working transcript and re-sends the same turn
	// (BeforeLLM is not re-run, no turn is consumed); returning nothing or not
	// fewer messages fails the run with *ContextOverflowError, as does a breaker
	// of 3 compactions that each bought fewer than 2 successful calls. Only
	// Messages of the returned override is used. Nil ⇒ the overflow surfaces as
	// the *ProviderError, byte-identical to before.
	CompactOnOverflow func(ctx context.Context, ev BeforeLLMEvent) (*LLMOverride, error)
	// MaxToolConcurrency caps how many concurrency-safe tool calls of one model
	// response run at once (SPEC §8 "Tool scheduling"). 0 ⇒ the env var
	// TOOLNEXUS_MAX_TOOL_CONCURRENCY when it is a positive integer, else 10.
	// Unsafe calls (writes, shell, anything not marked read-only) always run alone.
	MaxToolConcurrency int
	// Hooks are optional lifecycle callbacks around the loop. A nil Hooks (or any
	// nil field) is skipped. Any hook returning an error aborts the run.
	Hooks *Hooks
	// Retries on transient LLM errors (429/500/502/503/504/529 + network). 0 ⇒ 2.
	// Widen the status set with RetryableStatuses.
	Retries int
	// FallbackModels (§8 Resilience) is an opt-in ordered model fallback chain on
	// overload. Per model call the chain is [turnModel, ...FallbackModels]; only
	// when the retry budget is exhausted on a final 503/529 does the call advance
	// to the next model with a fresh budget. Nil/empty ⇒ byte-identical. The env
	// TOOLNEXUS_DISABLE_MODEL_FALLBACK=1|true disables it at each call.
	FallbackModels []string
	// RetryBaseMs is the base backoff in ms (exponential + jitter). 0 ⇒ 500.
	RetryBaseMs int
	// RetryableStatuses are extra HTTP statuses to treat as retryable, ADDED to
	// the default set (429/500/502/503/504/529). It can only widen: a host cannot
	// remove 429 and lose Retry-After handling with it. This sets the DEFAULT
	// classification; OnError still runs per attempt and has the final say, so
	// OnError returning TierFail overrides a status listed here. Example: a
	// Cloudflare-fronted origin that answers 520–527.
	RetryableStatuses []int
	// TimeoutMs is the whole-run deadline in ms; when > 0 the run (and its
	// in-flight request) is aborted once exceeded. 0 ⇒ no deadline.
	TimeoutMs int
	// Store is the conversation provider for Ask(prompt, id). Nil ⇒ in-memory
	// (per-client, process lifetime). Supply a file/db store to persist
	// conversations across processes. Mirrors js ClientOptions.store.
	Store ConversationStore
	// OnMetric is an observability sink — it receives a semantic MetricEvent at
	// each significant point (one "llm" per LLM call, one "tool" per tool call,
	// one terminal "run" per run/ask) as the loop runs (§8 Observability).
	// Forward to statsd / logs / OTel / anything. No cost when nil. The same
	// events also feed the built-in Prometheus registry (Client.Metrics()).
	// Mirrors js ClientOptions.onMetric.
	OnMetric func(MetricEvent)
	// WaitFor is the §10 suspension resolver. When a tool returns a suspension
	// (metadata.pending = Request), the client calls WaitFor(request), and on a
	// successful (Ok) Answer re-executes the same tool once with
	// ToolContext.Answer set, then feeds that result back to the model. Its
	// interior is unconstrained (open a browser, message a channel, watch a file,
	// forward over A2A). When nil, a suspension does NOT hang the run — Run halts
	// and returns a RunResult with Status "pending" and Pending set, so a durable
	// host can deliver it out-of-band and resume later. Named WaitFor, never
	// "await" (a reserved word). Mirrors js ClientOptions.waitFor.
	//
	// IDEMPOTENCY — read this before a suspendable tool does anything
	// irreversible. A resolved suspension RE-EXECUTES the suspended tool once,
	// so that tool always runs at least twice across a resume. On the §7D agent
	// runtime the guarantee is wider: a durable resume replays the suspended turn
	// FROM ITS PRE-TURN CHECKPOINT, so EVERY tool that ran in that turn runs
	// again. Reattachment covers `task` calls only; a leaf agent's own
	// side-effecting tools are the host's responsibility. Any tool reachable in a
	// turn that can suspend MUST be idempotent — give it an externally-supplied
	// key, or check-then-act. (Replaying the stored transcript instead is
	// DEFERRED to its own change; it would narrow this requirement, never remove
	// it. ADR 0025 D4.)
	WaitFor func(Request) (Answer, error)
	// WaitForCtx is WaitFor that also receives the turn's context, so a pending
	// ask can stop when the turn is cancelled (return ctx.Err()). When both are
	// set, WaitForCtx wins. Same §10 contract otherwise.
	WaitForCtx func(context.Context, Request) (Answer, error)
	// RequestParams (§8 Gap 1) are extra top-level keys shallow-merged into EVERY
	// LLM request body after the client builds its own — a RequestParams key WINS
	// on collision (e.g. max_tokens overrides the anthropic default 4096). The keys
	// "messages"/"tools"/"stream" are forbidden here (stripped + warned) — rewrite
	// messages via BodyTransform. Applied on all four paths. Nil ⇒ body byte-identical.
	RequestParams map[string]any
	// BodyTransform (§8 Gap 1), when non-nil, receives the fully assembled request
	// body (after the RequestParams merge) just before marshal and returns the body
	// to send — the escape hatch for provider-specific rewriting without a proxy.
	// Returning nil ⇒ unchanged. Runs on every LLM call, all four paths.
	BodyTransform func(body map[string]any) map[string]any
	// PromptCache, when set, asks the provider to cache the stable request
	// prefix (see PromptCacheOptions). Nil ⇒ body byte-identical. Applied before
	// RequestParams and BodyTransform, so both can still override it.
	PromptCache *PromptCacheOptions
	// ToolTiers, when set, sends only core tool schemas up front plus a
	// tool_search tool that loads the rest on demand (see ToolTierOptions).
	// Nil ⇒ every tool is sent, as before.
	ToolTiers *ToolTierOptions
	// HTTPClient (§8 Gap 2) overrides the HTTP client for LLM requests (retries
	// included). Nil ⇒ http.DefaultClient. Scope is the LLM path only; MCP transports
	// use the MCP SDK's own clients.
	HTTPClient *http.Client
	// OnError (§8 Resilience) classifies each failed LLM attempt into TierRetry or
	// TierFail. Nil ⇒ the default classifier (retryable status/network ⇒ retry, else
	// fail) — byte-identical to today. A TierRetry is always bounded by Retries; the
	// classifier cannot loop unbounded. There is no "suspend" tier — suspension (§10)
	// stays a user-action pause, not an error path. Mirrors js ClientOptions.onError.
	OnError func(ErrorInfo) Tier
	// MaxPartBytes (§1B) caps the DECODED byte length of any content part,
	// enforced at request assembly over every part regardless of provenance;
	// 0 ⇒ no limit (DefaultMaxPartBytes). Going over follows the §8A
	// provenance rule: an ATTACHED part (RunParts) is a typed *PartError
	// before any HTTP call; a TOOL/MCP-derived one degrades to the canonical
	// placeholder and warns once, so a remote server still cannot fail the
	// run. The edge constructors additionally fail fast with the same check.
	MaxPartBytes int
	// OnUnsupportedPart (§8A) overrides the provenance rule for a part the
	// selected style cannot represent. "" (the default) ⇒ a part the CALLER
	// attached is a typed error at assembly, while a part derived from a tool or
	// MCP result degrades to a text placeholder and warns once. "error" ⇒ always
	// error; "text" ⇒ always degrade. A part is NEVER dropped silently.
	OnUnsupportedPart string
	// Verify (§8E), when set, runs each time the model finishes WITHOUT tool
	// calls. A failed outcome (OK false, or a returned error whose text becomes
	// the output) appends Output as one plain user message and continues; each
	// such retry consumes a turn. Passing gives a normal "done". Retries
	// exhausted (MaxVerifyRetries) or no turn left gives Status "incomplete",
	// Limit "verify". Works on the last allowed turn, in every loop (streaming
	// included). Nil is byte-identical to today.
	Verify func(ctx context.Context, ev VerifyEvent) (VerifyOutcome, error)
	// MaxVerifyRetries caps the verify retries; 0 means 3.
	MaxVerifyRetries int
}

// Tier (§8 Resilience) is what to do with a failed LLM call: retry it (within the
// budget) or fail now. The string values mirror the js ErrorTier wire vocabulary.
type Tier string

const (
	// TierRetry backs off and retries the LLM call, bounded by Retries.
	TierRetry Tier = "retry"
	// TierFail surfaces the failure immediately (return the non-ok response or throw
	// the transport error) without further retries.
	TierFail Tier = "fail"
)

// ErrorInfo (§8 Resilience) is the context passed to ClientOptions.OnError for each
// failed LLM attempt. Mirrors js ErrorInfo.
type ErrorInfo struct {
	// Err is the transport error, when the failure was not an HTTP response (nil on a
	// non-ok status).
	Err error
	// Status is the HTTP status, when the failure was a non-ok response (0 on a
	// transport error).
	Status int
	// Attempt is the zero-based attempt index (0 = first try).
	Attempt int
	// Retryable reports whether Status/Err is in the default retryable set
	// (429/500/502/503/504/529/network, plus anything RetryableStatuses added).
	Retryable bool
}

// MetricEvent is a semantic observability record fired as the loop runs (§8).
// It is NOT a counter/histogram primitive — it is a readable event the host can
// forward anywhere. Event discriminates which fields are meaningful:
//
//	"llm"  → Model, Status ("ok"|"error"), Ms, PromptTokens, CompletionTokens
//	"tool" → Tool, Source, IsError, Ms, Pending
//	"run"  → Model, Turns, ToolCalls, TotalTokens, Ms, Error (set only on failure)
//
// Field names follow Go's idiomatic PascalCase casing (like RunResult), so this
// struct is NOT byte-identical to the js MetricEvent union — only the Prometheus
// text from Client.Metrics() is byte-identical across ports. Mirrors js
// MetricEvent and SPEC.md §8.
type MetricEvent struct {
	// Event discriminates the record: "llm" | "tool" | "run".
	Event string
	// Model is the model used ("llm", "run").
	Model string
	// Status is "ok" | "error" ("llm").
	Status string
	// Ms is the elapsed wall-clock time in milliseconds (all events).
	Ms int64
	// PromptTokens / CompletionTokens are the per-call token counts ("llm").
	PromptTokens     int
	CompletionTokens int
	// CacheReadTokens / CacheWriteTokens are the per-call prompt-cache tokens ("llm"),
	// 0 when the provider reports none. PromptTokens stays as the provider reports it:
	// anthropic EXCLUDES cache tokens (context = prompt+cacheRead+cacheWrite), openai
	// INCLUDES the cached part in PromptTokens (do not add CacheReadTokens again).
	CacheReadTokens  int
	CacheWriteTokens int
	// CacheHitShare (§8E, "llm") is CacheReadTokens over the total input of the
	// call, 0..1 and 0 when there is no cache data. Total input is
	// PromptTokens+CacheReadTokens+CacheWriteTokens under anthropic and
	// PromptTokens under openai (which already includes the cached part).
	CacheHitShare float64
	// Tool is the tool name ("tool").
	Tool string
	// Source is where the tool came from ("mcp"/"skill"/"native"/… else "custom") ("tool").
	Source string
	// IsError flags a tool error ("tool").
	IsError bool
	// Pending marks a §10 suspension ("tool"): the tool returned a Request awaiting
	// out-of-band resolution rather than a real result. A suspension is classified
	// Pending (IsError:false), never a tool error. Mirrors js MetricEvent.pending.
	Pending bool
	// Turns is the number of LLM round trips ("run").
	Turns int
	// ToolCalls is the total number of tool calls ("run").
	ToolCalls int
	// TotalTokens is the aggregated token usage across the run ("run").
	TotalTokens int
	// Error is the failure message, set only on a failed run ("run") or on a
	// failed "classifier.evaluate". A "classifier.warning" is advisory, not a
	// failure, so it carries Warning instead and leaves this empty — a consumer
	// filtering on "Error is set" must never count a warning as a failure.
	Error string
	// Warning is the advisory text of a "classifier.warning" (§8B). Empty on
	// every other event.
	Warning string
	// Question is the classifier question KEY an event is about
	// ("classifier.warning", §8B). Empty on every other event. Neither classifier
	// event is folded into the Prometheus registry, so Client.Metrics() text is
	// unchanged by this field.
	Question string
	// Questions is the number of questions a "classifier.evaluate" asked (L1).
	Questions int
	// QuestionsHash is the sha256 hex of the canonical request (model +
	// questions) of a "classifier.evaluate" — the fixtures' canonicalSha256 (L1).
	QuestionsHash string
	// Cached marks a "classifier.evaluate" answered from the classifier cache,
	// with no request sent.
	Cached bool
}

// retryableStatuses is the default retryable set: 429 plus the 5xx worth another
// try — and 529 Overloaded, which TypeSafe documents as "retry with backoff" and
// which the older five-status set made terminal on the first attempt.
//
// It is an ENUMERATION on purpose. "Any 5xx" would sweep in permanently-broken
// statuses (501 Not Implemented, 505 HTTP Version Not Supported) and change the
// retry behaviour of every existing host without asking. A backend with its own
// transient status — a Cloudflare origin answering 520–527, say — opts in
// declaratively through the RetryableStatuses option, which ADDS to this set and
// cannot remove from it.
//
// Shared with §8B's classifier, which adds 408 to it rather than inventing a
// second policy.
var retryableStatuses = map[int]bool{429: true, 500: true, 502: true, 503: true, 504: true, 529: true}

// isRetryableStatus reports whether a status is retryable by default, optionally
// widened by a host's RetryableStatuses.
//
// extra is ADDITIVE: it can only make more statuses retryable, never fewer, so a
// host cannot accidentally drop 429 and lose Retry-After handling with it. It
// decides the DEFAULT classification only — OnError still runs afterwards and has
// the final say on every attempt, so OnError returning TierFail overrides a status
// the host itself listed here.
func isRetryableStatus(status int, extra []int) bool {
	if retryableStatuses[status] {
		return true
	}
	for _, s := range extra {
		if s == status {
			return true
		}
	}
	return false
}

// Hooks are lifecycle callbacks around the agent loop. Each may observe; the
// noted ones may mutate or short-circuit. A nil field is skipped, and any hook
// returning an error aborts the run with that error. Mirrors js Hooks
// (src/client.ts) and SPEC.md §8.
type Hooks struct {
	// BeforeLLM runs before each model call. Return a non-nil LLMOverride to
	// replace messages and/or tools (trim/inject history, swap tools).
	BeforeLLM func(ctx context.Context, ev BeforeLLMEvent) (*LLMOverride, error)
	// AfterLLM runs after each model call (observe: logging, cost, tracing).
	AfterLLM func(ctx context.Context, ev AfterLLMEvent) error
	// BeforeTool runs before a tool executes. Return an override with Result set
	// to SHORT-CIRCUIT (deny / cache hit / dry-run — the real tool never runs),
	// or with Args set to rewrite the call.
	BeforeTool func(ctx context.Context, ev BeforeToolEvent) (*ToolOverride, error)
	// AfterTool runs after a tool executes. Return an override with Result set to
	// replace (redact / annotate) the output.
	AfterTool func(ctx context.Context, ev AfterToolEvent) (*ToolOverride, error)
	// AfterRound runs at each round boundary (SPEC §8, #192): after a round's
	// tool results are appended (Final=false), or when the model answered with a
	// turn remaining (Final=true, Text = its answer). Each non-empty Inject string
	// is appended as a {role:"user", content:s} message; a non-empty Inject on a
	// final round CONTINUES the loop. It never fires on a §10 pending halt.
	AfterRound func(ctx context.Context, ev AfterRoundEvent) (*RoundInjection, error)
}

// AfterRoundEvent is passed to Hooks.AfterRound. Messages is the working
// transcript (read-only by contract).
type AfterRoundEvent struct {
	Turn     int
	Final    bool
	Text     string
	Messages []any
}

// RoundInjection is returned by Hooks.AfterRound. Each non-empty string in
// Inject becomes one plain-text user message, in order.
type RoundInjection struct {
	Inject []string
}

// roundEnd fires Hooks.AfterRound (SPEC §8 afterRound, #192) and appends its
// injections as user messages. added reports whether anything was appended. A
// final round fires only when a turn remains.
func (c *Client) roundEnd(ctx context.Context, messages []any, turn int, final bool, text string) (out []any, added bool, err error) {
	if c.opts.Hooks == nil || c.opts.Hooks.AfterRound == nil {
		return messages, false, nil
	}
	if final && turn+1 >= c.maxTurns() {
		return messages, false, nil
	}
	inj, err := c.opts.Hooks.AfterRound(ctx, AfterRoundEvent{Turn: turn, Final: final, Text: text, Messages: messages})
	if err != nil || inj == nil {
		return messages, false, err
	}
	for _, m := range inj.Inject {
		if m != "" {
			messages = append(messages, map[string]any{"role": "user", "content": m})
			added = true
		}
	}
	return messages, added, nil
}

// BeforeLLMEvent is passed to Hooks.BeforeLLM.
type BeforeLLMEvent struct {
	Messages []any
	Tools    []any
	Model    string
	Turn     int
}

// AfterLLMEvent is passed to Hooks.AfterLLM. Response is the raw, decoded
// provider payload (carries usage).
type AfterLLMEvent struct {
	Response map[string]any
	Model    string
	Turn     int
	// Usage is this call's token usage (not the run's sum), as the "llm" metric
	// reports it; zero when the provider reported none.
	Usage Usage
}

// BeforeToolEvent is passed to Hooks.BeforeTool.
type BeforeToolEvent struct {
	Name string
	Args map[string]any
	ID   string
	Turn int
	// Hints are the called tool's Tool.Hints (nil = unknown or no such tool),
	// for permission gates.
	Hints *ToolHints
	// ParentID is the id of the tool call that made this one, set only for calls a
	// harness runs on the model's behalf (codemode's inner ops calls, with the REPL
	// call as parent). Empty for every call the loop itself makes.
	ParentID string
}

// AfterToolEvent is passed to Hooks.AfterTool.
type AfterToolEvent struct {
	Name   string
	Args   map[string]any
	Result ToolResult
	ID     string
	Turn   int
	// ParentID mirrors BeforeToolEvent.ParentID.
	ParentID string
}

// LLMOverride is returned by Hooks.BeforeLLM. A nil field leaves that value
// unchanged; a non-nil (even empty) slice replaces it.
type LLMOverride struct {
	Messages []any
	Tools    []any
	// Model, when non-empty, is transmitted for THIS turn only (request body and
	// the AfterLLM event). Empty ⇒ the configured model, verbatim (SPEC §8
	// "Right-size routing"; an opt-in ModelRouterClassifier sets it).
	Model string
	// Send, when non-nil, is the message list sent for THIS call only: the working
	// transcript (RunResult.Messages, the conversation store, later BeforeLLM
	// events) keeps its messages. A harness that owns what the model sees (freehand's
	// transcript file) uses it so the host's record stays unedited. A later hook's
	// Send replaces an earlier one's; a reactive overflow compaction drops it.
	Send []any
}

// ToolOverride is returned by Hooks.BeforeTool / Hooks.AfterTool. In BeforeTool,
// a non-nil Result short-circuits the tool; otherwise a non-nil Args rewrites
// the call. In AfterTool, a non-nil Result replaces the result.
type ToolOverride struct {
	Args   map[string]any
	Result *ToolResult
}

// ToolCall records a tool the model asked for, plus its result + metadata.
type ToolCall struct {
	Name     string         `json:"name"`
	Args     map[string]any `json:"args"`
	Output   string         `json:"output"`
	IsError  bool           `json:"isError"`
	Metadata map[string]any `json:"metadata,omitempty"`
	// Parts is the tool result's non-text output (§1B, §7G) — present iff the
	// ToolResult had parts.
	Parts []ContentPart `json:"parts,omitempty"`
	// callID is the model's tool-call id; it feeds RunResult.Files[].CallID.
	callID string
}

// RunFile is one non-text part a tool produced during a run (§8 RunResult.files):
// the part's fields plus From (the tool name) and CallID (the model's tool-call id).
type RunFile struct {
	Type     string `json:"type"`
	MimeType string `json:"mimeType,omitempty"`
	URL      string `json:"url,omitempty"`
	Data     string `json:"data,omitempty"`
	Name     string `json:"name,omitempty"`
	// Path is the absolute local file of a media part (§7G.12 D20); empty otherwise.
	Path   string `json:"path,omitempty"`
	From   string `json:"from"`
	CallID string `json:"callId"`
}

// runFiles collects every non-text part of toolCalls, in call order. Never nil.
func runFiles(toolCalls []ToolCall) []RunFile {
	files := []RunFile{}
	for _, tc := range toolCalls {
		for _, p := range tc.Parts {
			if p.Type == "text" {
				continue
			}
			files = append(files, RunFile{Type: p.Type, MimeType: p.MimeType, URL: p.URL, Data: p.Data, Name: p.Name, Path: p.path, From: tc.Name, CallID: tc.callID})
		}
	}
	return files
}

// Usage is token usage, summed across every LLM round trip in the run.
type Usage struct {
	PromptTokens     int `json:"promptTokens"`
	CompletionTokens int `json:"completionTokens"`
	TotalTokens      int `json:"totalTokens"`
	// CacheReadTokens are prompt tokens served from the provider's prompt cache
	// (anthropic cache_read_input_tokens; openai prompt_tokens_details.cached_tokens).
	// CacheWriteTokens are tokens written to it (anthropic
	// cache_creation_input_tokens; openai reports none). Under anthropic,
	// PromptTokens is input_tokens as reported, which EXCLUDES both: the
	// context actually sent is PromptTokens + CacheReadTokens + CacheWriteTokens
	// — use that sum for context-window size, or a cached session looks almost
	// empty. Under openai, PromptTokens already INCLUDES the cached part (do not
	// add CacheReadTokens again).
	CacheReadTokens  int `json:"cacheReadTokens,omitempty"`
	CacheWriteTokens int `json:"cacheWriteTokens,omitempty"`
}

// RunResult is the outcome of a Run.
type RunResult struct {
	Text      string     `json:"text"`
	Messages  []any      `json:"messages"`
	ToolCalls []ToolCall `json:"toolCalls"`
	// Files is every non-text part (image/audio/file) the run's tool calls
	// produced, in call order (§8, §7G). Always non-nil ([] when none). The final
	// Text never carries markup for them.
	Files []RunFile `json:"files"`
	// ToolCallCount is the total number of tool calls (= len(ToolCalls)).
	ToolCallCount int `json:"toolCallCount"`
	// Turns is the number of LLM round trips.
	Turns int `json:"turns"`
	// Usage is the aggregated token usage across all turns.
	Usage Usage `json:"usage"`
	// Model is the model used.
	Model string `json:"model"`
	// Status is "done" normally; "pending" iff a tool suspended and no WaitFor
	// was configured (§10); "incomplete" iff a limit stopped the run loudly —
	// the turn cap (MaxTurns) was reached while the model was still emitting
	// tool calls, so there is no final answer (§7D / §8 addendum). Partial work
	// (Messages, ToolCalls, Usage) is preserved either way — never a silent
	// "done", never an error.
	Status string `json:"status"`
	// Limit names the limit that stopped the run (e.g. "maxTurns") — present iff
	// Status == "incomplete". Mirrors js RunResult.limit.
	Limit string `json:"limit,omitempty"`
	// Pending is the unresolved suspension — present iff Status == "pending" (§10).
	Pending *Request `json:"pending,omitempty"`
	// ConversationID is the id the run was stored under (Ask / AskStream /
	// StreamWithID with a non-empty id); empty for Run and id-less calls (§8E).
	ConversationID string `json:"conversationId,omitempty"`
	// Resumable is true iff Status == "incomplete" (§8E): the stored history is
	// safe to continue by calling Ask again with the same id.
	Resumable bool `json:"resumable,omitempty"`
	// Verify reports the verify-and-retry outcome; non-nil iff
	// ClientOptions.Verify was configured (§8E).
	Verify *VerifyReport `json:"verify,omitempty"`
}

// StreamEvent is one event emitted on the channel returned by Client.Stream.
// Type is one of: "text", "tool_call", "tool_result", "usage", "done", "error".
// Only the fields relevant to Type are populated. Mirrors the js StreamEvent
// union; the "error" variant (with Err set) is the Go-idiomatic way errors
// surface on a channel — see Stream.
type StreamEvent struct {
	// Type discriminates the event: "text" | "thought" | "tool_call" |
	// "tool_result" | "usage" | "retry" | "fallback" | "done" | "error". "thought" comes only from an
	// in-process stream source (ACP agent_thought_chunk, Via "acp") and is
	// never part of the answer.
	Type string
	// Delta is the incremental assistant text (Type == "text"), or the
	// agent's reasoning text (Type == "thought").
	Delta string
	// Name is the tool name (Type == "tool_call" | "tool_result"). For a
	// ToolTiers call_tool call it is the REAL tool, Args are its inner
	// arguments, and Via is "call_tool" (the transcript keeps the wrapper).
	Name string
	Via  string
	// ID is the tool-call id (Type == "tool_call" | "tool_result").
	ID string
	// Args are the parsed tool arguments (Type == "tool_call").
	Args map[string]any
	// Output is the tool output (Type == "tool_result").
	Output string
	// IsError flags a tool error (Type == "tool_result").
	IsError bool
	// Parts is the tool result's non-text output (Type == "tool_result", §1B),
	// e.g. an image an ACP agent's own tool returned.
	Parts []ContentPart
	// Metadata is the tool result's metadata (Type == "tool_result"), e.g. the
	// files/diff of an edit (SPEC §4 Edit diffs).
	Metadata map[string]any
	// Usage is the aggregated token usage (Type == "usage" | "done").
	Usage *Usage
	// Result is the final RunResult (Type == "done").
	Result *RunResult
	// Request is the suspension (Type == "pending"); emitted before WaitFor runs
	// so a channel handler can push the link in real time (§10).
	Request *Request
	// Err is the terminal error (Type == "error"); the channel closes right after.
	Err error
	// Attempt (1-based failed attempt), Max (the effective retry budget),
	// DelayMs (the exact wait about to be slept), Status (HTTP status; 0 on a
	// network error) and Reason ("HTTP <status>" | "network") describe a
	// retry (Type == "retry"), emitted just before the wait.
	Attempt int
	Max     int
	DelayMs int64
	Status  int
	Reason  string
	// From / To are the model ids of a fallback switch (Type == "fallback",
	// §8 Resilience FallbackModels): emitted before the call is re-sent to To.
	From string
	To   string
}

// addUsage sums one response's usage object into acc. Numbers arrive from JSON
// decode as float64. openai style reads prompt_tokens/completion_tokens/
// total_tokens; anthropic reads input_tokens→prompt, output_tokens→completion,
// total = input + output.
func addUsage(acc *Usage, raw map[string]any, style string) {
	if raw == nil {
		return
	}
	num := func(k string) int {
		if v, ok := raw[k].(float64); ok {
			return int(v)
		}
		return 0
	}
	if style == string(StyleAnthropic) {
		in, out := num("input_tokens"), num("output_tokens")
		acc.PromptTokens += in
		acc.CompletionTokens += out
		acc.TotalTokens += in + out
		acc.CacheReadTokens += num("cache_read_input_tokens")
		acc.CacheWriteTokens += num("cache_creation_input_tokens")
		return
	}
	if d, ok := raw["prompt_tokens_details"].(map[string]any); ok {
		if v, ok := d["cached_tokens"].(float64); ok {
			acc.CacheReadTokens += int(v)
		}
	}
	prompt, completion := num("prompt_tokens"), num("completion_tokens")
	acc.PromptTokens += prompt
	acc.CompletionTokens += completion
	if total := num("total_tokens"); total != 0 {
		acc.TotalTokens += total
	} else {
		acc.TotalTokens += prompt + completion
	}
}

// Client runs the agent loop against a Toolkit.
type Client struct {
	opts ClientOptions
	// tiers holds the frozen ToolTiers plan per toolkit (tool_tiers.go).
	tiers tierCache
	http  *http.Client
	// store is the conversation provider for Ask — from opts.Store, else a fresh
	// in-memory store.
	store ConversationStore
	// registry is the cumulative Prometheus registry fed by the same events the
	// OnMetric sink sees; rendered by Metrics().
	registry *metricsRegistry
	// harnesses are the layered harness adapters (harness.go); empty => no harness.
	harnesses []Harness
	// hostHooks are the host's own hooks, before any harness's were chained on;
	// each run carries them in RunInfo.HostHooks.
	hostHooks *Hooks
}

// CreateClient builds a Client.
func CreateClient(opts ClientOptions) *Client {
	var harnesses []Harness
	hostHooks := opts.Hooks
	if opts.Harness != nil {
		harnesses = []Harness{opts.Harness}
		opts = applyHarness(opts, opts.Harness)
	}
	store := opts.Store
	if store == nil {
		store = NewInMemoryConversationStore()
	}
	httpClient := opts.HTTPClient
	if httpClient == nil {
		httpClient = http.DefaultClient
	}
	return &Client{opts: opts, http: httpClient, store: store, registry: newMetricsRegistry(), harnesses: harnesses, hostHooks: hostHooks}
}

// Hooks returns the hooks this client runs around every tool and model call
// (the host's, chained with those of any harness already layered on it); nil
// when none are set. A harness that runs tool calls on the model's behalf uses
// them to gate those calls like the loop's own.
func (c *Client) Hooks() *Hooks { return c.opts.Hooks }

// Metrics renders the cumulative metrics as Prometheus text exposition format
// (§8). Always valid — empty-but-valid (only # HELP/# TYPE lines) before any
// activity. Byte-identical across ports. Mirrors js Client.metrics().
func (c *Client) Metrics() string {
	return c.registry.render()
}

// emit feeds a semantic metric event to the built-in registry and the optional
// OnMetric sink. Mirrors js Client.emit.
func (c *Client) emit(ev MetricEvent) {
	c.registry.record(ev)
	if c.opts.OnMetric != nil {
		c.opts.OnMetric(ev)
	}
}

// emitLLM emits an "llm" metric event for one model call.
func (c *Client) emitLLM(model, status string, start time.Time, prompt, completion int, cache ...int) {
	ev := MetricEvent{Event: "llm", Model: model, Status: status, Ms: msSince(start), PromptTokens: prompt, CompletionTokens: completion}
	if len(cache) == 2 {
		ev.CacheReadTokens, ev.CacheWriteTokens = cache[0], cache[1]
		ev.CacheHitShare = c.cacheHitShare(prompt, cache[0], cache[1])
	}
	c.emit(ev)
}

// endRun emits the terminal (success) "run" metric event and builds the
// RunResult. Mirrors js Client.endRun.
func (c *Client) endRun(model string, start time.Time, text string, messages []any, toolCalls []ToolCall, turns int, usage Usage) RunResult {
	c.emit(MetricEvent{Event: "run", Model: model, Turns: turns, ToolCalls: len(toolCalls), TotalTokens: usage.TotalTokens, Ms: msSince(start)})
	return c.result(model, text, messages, toolCalls, turns, usage)
}

// endRunExhausted is endRun for the maxTurns loop exit (§8 addendum): the turn
// cap was exhausted while the model was still emitting tool calls. With no
// final text that is a LOUD "incomplete" naming the limit — never a silent
// "done"; a capped turn that still produced text stays "done" with that text
// (mirrors js: `exhausted && text === ""`).
func (c *Client) endRunExhausted(model string, start time.Time, text string, messages []any, toolCalls []ToolCall, turns int, usage Usage) RunResult {
	res := c.endRun(model, start, text, messages, toolCalls, turns, usage)
	if text == "" {
		res.Status = "incomplete"
		res.Limit = "maxTurns"
		res.Resumable = true
	}
	return res
}

// emitRunError emits the terminal "run" metric event for a failed run (once).
// Mirrors js Client.emitRunError.
func (c *Client) emitRunError(model string, start time.Time, toolCalls []ToolCall, turns int, usage Usage, err error) {
	msg := ""
	if err != nil {
		msg = err.Error()
	}
	c.emit(MetricEvent{Event: "run", Model: model, Turns: turns, ToolCalls: len(toolCalls), TotalTokens: usage.TotalTokens, Ms: msSince(start), Error: msg})
}

// msSince returns milliseconds elapsed since start (integer, like js Date.now()).
func msSince(start time.Time) int64 {
	return time.Since(start).Milliseconds()
}

// perCall extracts the per-call prompt/completion token counts from one raw
// usage payload (not summed). Mirrors js perCall.
func perCall(raw map[string]any, style string) (prompt, completion int) {
	if raw == nil {
		return 0, 0
	}
	num := func(k string) int {
		if v, ok := raw[k].(float64); ok {
			return int(v)
		}
		return 0
	}
	if style == string(StyleAnthropic) {
		return num("input_tokens"), num("output_tokens")
	}
	return num("prompt_tokens"), num("completion_tokens")
}

func (c *Client) maxTurns() int {
	if c.opts.MaxTurns > 0 {
		return c.opts.MaxTurns
	}
	return 10
}

func (c *Client) retries() int {
	// SPIKE (ADR-0029): -1 is the "explicit zero" sentinel. It must resolve to
	// the ACTUAL retry budget (0), never be handed to the loop bound as -1 --
	// `for attempt := 0; attempt <= -1; attempt++` would never execute even
	// the FIRST attempt, which is a worse bug than the one being fixed.
	if c.opts.Retries == -1 {
		return 0
	}
	if c.opts.Retries > 0 {
		return c.opts.Retries
	}
	return 2
}

func (c *Client) retryBaseMs() int {
	if c.opts.RetryBaseMs > 0 {
		return c.opts.RetryBaseMs
	}
	return 500
}

// withDeadline derives a run-scoped context honoring TimeoutMs. The caller MUST
// invoke the returned cancel. When TimeoutMs is 0 the context is returned
// unchanged with a no-op cancel. Mirrors js makeSignal (timeout + external
// cancel are unified through context).
func (c *Client) withDeadline(ctx context.Context) (context.Context, context.CancelFunc) {
	if c.opts.TimeoutMs > 0 {
		return context.WithTimeout(ctx, time.Duration(c.opts.TimeoutMs)*time.Millisecond)
	}
	return ctx, func() {}
}

// isRunTimeout reports whether err is OUR whole-run deadline expiring, as
// opposed to caller cancellation or a caller-owned deadline. Only a configured
// TimeoutMs can produce one, which is what keeps the two distinguishable — the
// bare `context deadline exceeded` this replaced was not.
func (c *Client) isRunTimeout(ctx context.Context, err error) bool {
	return c.opts.TimeoutMs > 0 && errors.Is(ctx.Err(), context.DeadlineExceeded) && err != nil
}

// timedOutRun is what a whole-run deadline hands back. Two rules, both of them
// things this port got wrong (ADR 0027 D2, DECISIONS D5):
//
//   - NEVER a zero-value RunResult beside a non-nil error. A caller who branches
//     on Status first — which the §8 vocabulary invites — fell through every case
//     on an empty string. The status is "incomplete" with Limit "timeout": that
//     invents no new §8 status value and reuses the mechanism maxTurns already
//     has.
//   - PRESERVE the partial work. Turns, Usage, Messages and ToolCalls
//     accumulated before the deadline already exist at every return site and were
//     being discarded into RunResult{}.
//
// The error still comes back non-nil, and it now NAMES THE BUDGET
// (`run timeout after <n>ms`) instead of being indistinguishable from caller
// cancellation.
func (c *Client) timedOutRun(model string, messages []any, toolCalls []ToolCall, turns int, usage Usage) (RunResult, error) {
	res := c.result(model, "", messages, toolCalls, turns, usage)
	res.Status = "incomplete"
	res.Limit = "timeout"
	res.Resumable = true
	return res, &RunTimeoutError{TimeoutMs: c.opts.TimeoutMs}
}

// resolveKey picks the API key. An explicit APIKey is used as-is. Otherwise
// the key comes ONLY from the env var that belongs to the BaseURL's host, so a
// key is never sent to another provider's host (security, go-agent-cli ask #8). Any other host needs an explicit APIKey. The value is
// never logged.
func (c *Client) resolveKey() (string, error) {
	if c.opts.APIKey != "" {
		return c.opts.APIKey, nil
	}
	envName := c.opts.APIKeyEnv
	if envName == "" {
		envName = keyEnvForBaseURL(c.opts.BaseURL)
	}
	if envName == "" {
		return "", fmt.Errorf("no API key: set APIKey or APIKeyEnv (provider env vars are only used for https://api.openai.com, https://api.anthropic.com and https://openrouter.ai, never for %q)", c.opts.BaseURL)
	}
	if k := os.Getenv(envName); k != "" {
		return k, nil
	}
	return "", fmt.Errorf("no API key: set APIKey or %s", envName)
}

// keyEnvForBaseURL names the env var whose key may be sent to baseURL's host,
// or "" when none may.
func keyEnvForBaseURL(baseURL string) string {
	switch h := hostOf(baseURL); {
	case h == "api.openai.com":
		return "OPENAI_API_KEY"
	case h == "api.anthropic.com":
		return "ANTHROPIC_API_KEY"
	case h == "openrouter.ai" || strings.HasSuffix(h, ".openrouter.ai"):
		return "OPENROUTER_API_KEY"
	}
	return ""
}

func hostOf(baseURL string) string {
	u, err := url.Parse(baseURL)
	if err != nil || u.Scheme != "https" {
		return "" // a provider key is never sent over plain http
	}
	return strings.ToLower(u.Hostname())
}

func (c *Client) system(tk *Toolkit) string {
	if fn := tk.systemPromptFn(); fn != nil {
		return fn(c.opts.SystemPrompt)
	}
	parts := []string{}
	if c.opts.SystemPrompt != "" {
		parts = append(parts, c.opts.SystemPrompt)
	}
	if sp := tk.SkillsPrompt(); sp != "" {
		parts = append(parts, sp)
	}
	return strings.Join(parts, "\n\n")
}

// runTool runs one tool through the BeforeTool/AfterTool hooks: BeforeTool may
// short-circuit (Result) or rewrite (Args), then tk.Execute runs, then AfterTool
// may replace the result. It returns the args actually used and the final
// result. Mirrors js Client.runTool. Hook errors abort the run.
func (c *Client) runTool(ctx context.Context, tk *Toolkit, name string, args map[string]any, id string, turn int) (map[string]any, ToolResult, error) {
	if c.opts.ToolTiers != nil && name == "tool_search" {
		start := time.Now()
		r := c.toolSearch(tk, args)
		c.emitTool(name, string(SourceBuiltin), r, start)
		return args, r, nil
	}
	// call_tool (ToolTiers) is unwrapped HERE, so hooks, hints and permission
	// gates see the real tool. The returned args keep the wrapper shape (with
	// any BeforeTool rewrite inside), so a §10 re-run unwraps the same way.
	real, inner, wrapped := c.unwrapCall(name, args)
	a, r, err := c.runToolDirect(ctx, tk, real, inner, id, turn)
	if wrapped {
		a = map[string]any{"name": real, "arguments": a}
	}
	return a, r, err
}

func (c *Client) runToolDirect(ctx context.Context, tk *Toolkit, name string, args map[string]any, id string, turn int) (map[string]any, ToolResult, error) {
	h := c.opts.Hooks
	source := "custom"
	var hints *ToolHints
	if t, ok := tk.Get(name); ok {
		source = string(t.Source)
		hints = t.Hints
	}
	start := time.Now()
	a := args
	if h != nil && h.BeforeTool != nil {
		ov, err := h.BeforeTool(ctx, BeforeToolEvent{Name: name, Args: a, ID: id, Turn: turn, Hints: hints})
		if err != nil {
			return a, ToolResult{}, err
		}
		if ov != nil {
			if ov.Result != nil {
				// short-circuit (deny / cache / dry-run, or a guard-raised suspension —
				// path B) — still a tool call for metrics, but a suspension is classified
				// pending, never an error.
				c.emitTool(name, source, *ov.Result, start)
				return a, *ov.Result, nil
			}
			if ov.Args != nil {
				a = ov.Args
			}
		}
	}
	if ctx == nil {
		ctx = context.Background()
	}
	result, err := tk.executeCall(ctx, name, a, id, nil)
	if err != nil {
		return a, result, err
	}
	// A suspension (§10) is not a real result: skip AfterTool on it — the resolved
	// result (post-WaitFor) flows through AfterTool in resolvePending — and never
	// count it as a tool error.
	if h != nil && h.AfterTool != nil && PendingOf(result) == nil {
		ov, err := h.AfterTool(ctx, AfterToolEvent{Name: name, Args: a, Result: result, ID: id, Turn: turn})
		if err != nil {
			return a, result, err
		}
		if ov != nil && ov.Result != nil {
			result = *ov.Result
		}
	}
	c.emitTool(name, source, result, start)
	return a, result, nil
}

// emitTool emits the `tool` metric, classifying a §10 suspension as Pending
// (IsError:false), not a failure. Mirrors js Client.emitTool.
func (c *Client) emitTool(name, source string, result ToolResult, start time.Time) {
	if PendingOf(result) != nil {
		c.emit(MetricEvent{Event: "tool", Tool: name, Source: source, IsError: false, Pending: true, Ms: msSince(start)})
		return
	}
	c.emit(MetricEvent{Event: "tool", Tool: name, Source: source, IsError: result.IsError, Ms: msSince(start)})
}

// Run executes the agent loop for one prompt against the toolkit. It is
// RunWithHistory with no prior history.
func (c *Client) Run(ctx context.Context, prompt string, tk *Toolkit) (RunResult, error) {
	return c.RunWithHistory(ctx, prompt, tk, nil)
}

// RunWithHistory executes the agent loop, optionally continuing a prior
// transcript. When history is non-empty it is used verbatim (the system prompt
// is NOT re-added) and the new prompt is appended as the next user turn; the
// returned RunResult.Messages is the full updated transcript. Mirrors js
// Client.run(prompt, { history }). A run-level TimeoutMs (if set) and ctx
// cancellation both abort in-flight requests.
func (c *Client) RunWithHistory(ctx context.Context, prompt string, tk *Toolkit, history []any) (RunResult, error) {
	return c.runAny(ctx, prompt, tk, history)
}

// RunParts is Run with a §1B content-part prompt instead of a string — the port's
// named-sibling idiom (RunWithHistory, StreamWithID), since Go has no overloading.
// Parts keep the caller's ordering, which is semantic to a model. The first part
// carrying a deferred construction error (File on a missing or unknown-extension
// path, an oversized Bytes) is surfaced here, before any HTTP call.
func (c *Client) RunParts(ctx context.Context, parts []ContentPart, tk *Toolkit) (RunResult, error) {
	return c.RunPartsWithHistory(ctx, parts, tk, nil)
}

// RunPartsWithHistory is RunWithHistory with a §1B content-part prompt.
func (c *Client) RunPartsWithHistory(ctx context.Context, parts []ContentPart, tk *Toolkit, history []any) (RunResult, error) {
	if err := checkParts(parts, c.opts.MaxPartBytes); err != nil {
		return RunResult{}, err
	}
	return c.runAny(ctx, parts, tk, history)
}

// checkParts surfaces the first part's deferred construction error and enforces
// MaxPartBytes, so a bad part fails at the edge rather than on the wire.
func checkParts(parts []ContentPart, maxBytes int) error {
	for _, p := range parts {
		if err := p.Validate(maxBytes); err != nil {
			return err
		}
	}
	return nil
}

func (c *Client) runAny(ctx context.Context, prompt any, tk *Toolkit, history []any) (RunResult, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	ctx, cancel := c.withDeadline(ctx)
	defer cancel()
	ctx, _ = withAgentFiles(ctx)
	ctx, endRun := c.startRun(ctx)
	defer endRun()
	var res RunResult
	var err error
	if c.opts.Style == StyleAnthropic {
		res, err = c.runAnthropic(ctx, prompt, tk, history)
	} else {
		res, err = c.runOpenAI(ctx, prompt, tk, history)
	}
	withAgentFilesResult(ctx, &res)
	return res, err
}

// Ask is the stateful counterpart to Run. With a non-empty id, the client's
// conversation store remembers the exchange: it loads that id's transcript, runs
// the loop with it as history, saves the updated RunResult.Messages back under
// id, and returns the result — so the next Ask with the same id continues the
// conversation. With an empty id it is a stateless one-shot (identical to Run,
// the store untouched). Works identically for openai and anthropic. Mirrors js
// Client.ask and SPEC.md §8.
func (c *Client) Ask(ctx context.Context, prompt string, tk *Toolkit, id string) (RunResult, error) {
	return c.AskStream(ctx, prompt, tk, id, nil)
}

// AskStream is Ask with an optional block-style text callback. When onText is
// non-nil it runs the streaming path, invokes onText for each assistant text
// delta as it arrives, and STILL returns the final RunResult (the return type
// never changes) — memory (id load/save) is handled by the streaming path just
// as for Ask. When onText is nil it is exactly Ask (non-streaming). Mirrors js
// Client.ask({ on_text }) and SPEC.md §8.
func (c *Client) AskStream(ctx context.Context, prompt string, tk *Toolkit, id string, onText func(delta string)) (RunResult, error) {
	if onText != nil {
		ch, err := c.StreamWithID(ctx, prompt, tk, id)
		if err != nil {
			return RunResult{}, err
		}
		var result RunResult
		var streamErr error
		for ev := range ch {
			switch ev.Type {
			case "text":
				onText(ev.Delta)
			case "done":
				if ev.Result != nil {
					result = *ev.Result
				}
			case "error":
				streamErr = ev.Err
			}
		}
		if streamErr != nil {
			return RunResult{}, streamErr
		}
		return result, nil
	}
	if id == "" {
		return c.Run(ctx, prompt, tk)
	}
	history, err := c.store.Get(id)
	if err != nil {
		return RunResult{}, err
	}
	sink := &partialTranscript{}
	res, err := c.RunWithHistory(withPartialSink(withConversationID(ctx, id), sink), prompt, tk, history)
	res.ConversationID = id
	if err != nil {
		c.savePartial(id, history, prompt, tk, sink) // an interrupted turn is still saved; the error wins
		return res, err
	}
	if err := c.store.Save(id, res.Messages); err != nil {
		return res, err
	}
	return res, nil
}

// sleep waits d, but returns ctx.Err() early if ctx is cancelled/timed out.
func sleep(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// retryAfterSeconds honors a Retry-After header only in its delay-seconds form:
// a run of ASCII digits (RFC 9110 §10.2.3) in 0…2147483647. Fractional, signed,
// out-of-range and HTTP-date values are not delays we can honor, so the caller
// falls back to backoff rather than guessing. Zero is a real answer — the server
// is saying "retry now" — so it returns ok, not a fallback.
//
// The digit scan is not redundant with ParseInt: ParseInt accepts a leading sign,
// and "+5" must fall back so that every port agrees on the same set of inputs.
func retryAfterSeconds(v string) (time.Duration, bool) {
	s := strings.TrimSpace(v)
	if s == "" {
		return 0, false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0, false
		}
	}
	secs, err := strconv.ParseInt(s, 10, 64)
	if err != nil || secs > math.MaxInt32 {
		return 0, false
	}
	return time.Duration(secs) * time.Second, true
}

// shouldRetryHeader parses an x-should-retry value: trimmed "true"/"false"
// (case-insensitive) overrides the default classification; anything else is ignored.
func shouldRetryHeader(v string) (bool, bool) {
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "true":
		return true, true
	case "false":
		return false, true
	}
	return false, false
}

// backoff computes the exponential-backoff-with-jitter delay for an attempt, or
// honors a Retry-After header (in whole seconds) when present.
func (c *Client) backoff(attempt int, retryAfter string) time.Duration {
	if d, ok := retryAfterSeconds(retryAfter); ok {
		return d
	}
	base := c.retryBaseMs()
	ms := base*(1<<attempt) + rand.Intn(100)
	return time.Duration(ms) * time.Millisecond
}

// llmFetch issues the POST with retry + exponential backoff on the default set
// (429/500/502/503/504/529) plus network errors and anything RetryableStatuses added,
// honoring Retry-After. ctx cancellation/timeout aborts the in-flight request
// and is NOT retried. The caller owns resp.Body. Mirrors js Client.llmFetch.
//
// onRetry (streaming only, nil elsewhere) receives a Type "retry" event just
// before each retry wait, carrying the exact delay about to be slept (SPEC
// § Resilience, "Retry event"). A non-ok response's x-should-retry header
// (true/false) overrides the default retryable classification before OnError.
func (c *Client) llmFetch(ctx context.Context, endpoint string, headers map[string]string, raw []byte, onRetry func(StreamEvent)) (*http.Response, error) {
	resp, _, err := c.llmFetchBudget(ctx, endpoint, headers, raw, onRetry)
	return resp, err
}

// fallbackChain (§8 Resilience FallbackModels) is [turnModel, ...FallbackModels]
// minus empty and duplicate entries; just [turnModel] when the option is absent
// or the TOOLNEXUS_DISABLE_MODEL_FALLBACK kill switch is set (read per call).
func (c *Client) fallbackChain(turnModel string) []string {
	chain := []string{turnModel}
	if len(c.opts.FallbackModels) == 0 {
		return chain
	}
	if v := strings.ToLower(os.Getenv("TOOLNEXUS_DISABLE_MODEL_FALLBACK")); v == "1" || v == "true" {
		return chain
	}
	for _, m := range c.opts.FallbackModels {
		if m == "" || slices.Contains(chain, m) {
			continue
		}
		chain = append(chain, m)
	}
	return chain
}

// llmFetchModels runs llmFetch (retry events via onRetry, live, per model) over the model fallback chain. body is the
// finalized request body for turnModel; each fallback re-sends a shallow copy with
// only "model" replaced. It advances only when a model's retry budget ended on a
// 503/529 (never on onError "fail", 429, other statuses, network errors or
// aborts). onSwitch (may be nil) runs before each switch. Returns the response,
// the model that served (or failed last) and any error, like llmFetch.
func (c *Client) llmFetchModels(ctx context.Context, endpoint string, headers map[string]string, body map[string]any, raw []byte, turnModel string, onRetry func(StreamEvent), onSwitch func(from, to string)) (*http.Response, string, error) {
	chain := c.fallbackChain(turnModel)
	for i, m := range chain {
		if i > 0 {
			next := make(map[string]any, len(body))
			for k, v := range body {
				next[k] = v
			}
			next["model"] = m
			b, err := json.Marshal(next)
			if err != nil {
				return nil, m, err
			}
			raw = b
		}
		resp, exhausted, err := c.llmFetchBudget(ctx, endpoint, headers, raw, onRetry)
		if err != nil || resp.StatusCode < 300 || i == len(chain)-1 ||
			!exhausted || (resp.StatusCode != 503 && resp.StatusCode != 529) {
			return resp, m, err
		}
		resp.Body.Close()
		if onSwitch != nil {
			onSwitch(m, chain[i+1])
		}
	}
	return nil, turnModel, fmt.Errorf("toolnexus: empty model chain") // unreachable
}

// llmFetchBudget is llmFetch plus whether a returned non-ok response ended
// because the retry budget ran out (true) rather than OnError saying fail.
func (c *Client) llmFetchBudget(ctx context.Context, endpoint string, headers map[string]string, raw []byte, onRetry func(StreamEvent)) (*http.Response, bool, error) {
	retries := c.retries()
	// Default classifier = today's behavior, expressed as an OnError. A TierRetry is
	// always capped by the budget below (attempt == retries stops regardless).
	classify := c.opts.OnError
	if classify == nil {
		classify = func(info ErrorInfo) Tier {
			if info.Retryable {
				return TierRetry
			}
			return TierFail
		}
	}
	var lastErr error
	for attempt := 0; attempt <= retries; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(raw))
		if err != nil {
			return nil, false, err
		}
		req.Header.Set("Content-Type", "application/json")
		for k, v := range headers {
			req.Header.Set(k, v)
		}
		for k, v := range c.opts.Headers {
			req.Header.Set(k, v)
		}
		resp, err := c.http.Do(req)
		if err != nil {
			// ctx cancelled/timed out: abort, never retry.
			if ctx.Err() != nil {
				return nil, false, ctx.Err()
			}
			lastErr = err
			tier := classify(ErrorInfo{Err: err, Attempt: attempt, Retryable: true})
			if tier == TierFail || attempt == retries {
				return nil, false, err
			}
			d := c.backoff(attempt, "")
			if onRetry != nil {
				onRetry(StreamEvent{Type: "retry", Attempt: attempt + 1, Max: retries, DelayMs: d.Milliseconds(), Reason: "network"})
			}
			if werr := sleep(ctx, d); werr != nil {
				return nil, false, werr
			}
			continue
		}
		if resp.StatusCode < 300 {
			return resp, false, nil
		}
		retryable := isRetryableStatus(resp.StatusCode, c.opts.RetryableStatuses)
		if v, ok := shouldRetryHeader(resp.Header.Get("X-Should-Retry")); ok {
			retryable = v
		}
		tier := classify(ErrorInfo{Status: resp.StatusCode, Attempt: attempt, Retryable: retryable})
		if tier == TierFail || attempt == retries {
			return resp, tier != TierFail, nil // caller surfaces the non-ok status
		}
		ra := resp.Header.Get("Retry-After")
		resp.Body.Close()
		d := c.backoff(attempt, ra)
		if onRetry != nil {
			onRetry(StreamEvent{Type: "retry", Attempt: attempt + 1, Max: retries, DelayMs: d.Milliseconds(), Status: resp.StatusCode, Reason: fmt.Sprintf("HTTP %d", resp.StatusCode)})
		}
		if werr := sleep(ctx, d); werr != nil {
			return nil, false, werr
		}
	}
	if lastErr != nil {
		return nil, false, lastErr
	}
	return nil, false, fmt.Errorf("LLM request failed after %d retries", retries)
}

// ConversationStore (§8 Gap 4) returns the client's conversation provider — the
// exact instance passed in ClientOptions.Store, else the default in-memory store
// the client created. Callers may read (Get) and write (Save) it directly to
// share state with Ask, so no consumer needs a shadow copy.
func (c *Client) ConversationStore() ConversationStore {
	return c.store
}

// finalizeBody (§8 Gap 1) applies the request-shaping contract to an assembled
// body: strip forbidden keys from RequestParams, shallow-merge RequestParams
// (caller wins), then run BodyTransform last. Called at every LLM body-build site.
func (c *Client) finalizeBody(body map[string]any) map[string]any {
	if c.opts.PromptCache != nil {
		applyPromptCache(body, c.opts.Style, c.opts.PromptCache)
	}
	for k, v := range c.opts.RequestParams {
		if k == "messages" || k == "tools" || k == "stream" {
			log.Printf("[toolnexus] requestParams key %q is not allowed — ignored (use BodyTransform)", k)
			continue
		}
		body[k] = v
	}
	if c.opts.BodyTransform != nil {
		if out := c.opts.BodyTransform(body); out != nil {
			return out
		}
	}
	return body
}

// toolsWire caches the marshalled tools array for one Run, so the (static) tool
// schemas go through reflection once per Run instead of once per turn. The cache
// is used only when nothing can observe or change the array between turns: no
// BeforeLLM hook (it receives the slice and may mutate it in place), no
// BodyTransform (it receives the body map and would see a different value type),
// and body["tools"] still being the exact slice built for this Run (a prompt-cache
// marker or an override replaces it). The substituted json.RawMessage is the
// output of json.Marshal on that same slice, so the request bytes are identical.
type toolsWire struct {
	src []any
	raw json.RawMessage
}

func (w *toolsWire) apply(c *Client, body map[string]any) {
	if c.opts.BodyTransform != nil || (c.opts.Hooks != nil && c.opts.Hooks.BeforeLLM != nil) {
		return
	}
	got, ok := body["tools"].([]any)
	if !ok || len(got) == 0 || len(got) != len(w.src) || &got[0] != &w.src[0] {
		return
	}
	if w.raw == nil {
		b, err := json.Marshal(got)
		if err != nil {
			return // let postJSON surface the error exactly as before
		}
		w.raw = b
	}
	body["tools"] = w.raw
}

// postJSONModels is postJSON over the model fallback chain (§8 Resilience
// FallbackModels); it also returns the model that served (or failed last).
func (c *Client) postJSONModels(ctx context.Context, endpoint string, headers map[string]string, body map[string]any, turnModel string) ([]byte, string, error) {
	raw, err := json.Marshal(body)
	if err != nil {
		return nil, turnModel, err
	}
	resp, model, err := c.llmFetchModels(ctx, endpoint, headers, body, raw, turnModel, nil, nil)
	if err != nil {
		return nil, model, err
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, model, newProviderError(resp.StatusCode, out, resp.Header.Get("Retry-After"))
	}
	return out, model, nil
}

// ---- OpenAI-style: POST {baseURL}/chat/completions ----

func (c *Client) runOpenAI(ctx context.Context, prompt any, tk *Toolkit, history []any) (res RunResult, err error) {
	tk = c.withHarnessTools(ctx, tk)
	key, err := c.resolveKey()
	if err != nil {
		return RunResult{}, err
	}
	endpoint := strings.TrimRight(c.opts.BaseURL, "/") + "/chat/completions"
	authHeader := map[string]string{"Authorization": "Bearer " + key}

	var messages []any
	if len(history) > 0 {
		// Continue an existing transcript; the system prompt is already in it.
		messages = append(messages, history...)
	} else if sys := c.system(tk); sys != "" {
		messages = append(messages, map[string]any{"role": "system", "content": sys})
	}
	if prompt != any(resumeNoPrompt) { // a resume continues from the transcript, with no new user turn
		messages = append(messages, userMessage(prompt))
	}
	tools := ToOpenAI(c.requestTools(tk))
	toolsJSON := toolsWire{src: tools}
	var toolCalls []ToolCall
	var usage Usage
	turns := 0
	runStart := time.Now()
	lastModel := c.opts.Model // the model of the last call made (SPEC §8: reported = transmitted)
	rec := &stopRecovery{on: c.opts.StopRecovery}
	vs := c.newVerify()
	// Any error path emits the terminal "run" error event exactly once; success
	// paths emit via endRun (so err is nil here and this is a no-op).
	defer func() {
		if err != nil {
			c.emitRunError(lastModel, runStart, toolCalls, turns, usage, err)
			messages = keepPartial(ctx, messages)
			if c.isRunTimeout(ctx, err) {
				res, err = c.timedOutRun(lastModel, messages, toolCalls, turns, usage)
			}
		}
	}()

	var overflow overflowBreaker // §7F.1 per-run counters
	for turn := 0; turn < c.maxTurns(); turn++ {
		turns++
		turnModel := c.opts.Model
		var send []any       // LLMOverride.Send: this call's messages, not kept
		rejectAsked := false // ClientOverrides.OnRejected: once per turn
		if c.opts.Hooks != nil && c.opts.Hooks.BeforeLLM != nil {
			ov, err := c.opts.Hooks.BeforeLLM(ctx, BeforeLLMEvent{Messages: messages, Tools: tools, Model: c.opts.Model, Turn: turn})
			if err != nil {
				return RunResult{}, err
			}
			if ov != nil {
				if ov.Messages != nil {
					messages = ov.Messages
				}
				if ov.Tools != nil {
					tools = ov.Tools
				}
				if ov.Model != "" {
					turnModel = ov.Model
				}
				if ov.Send != nil {
					send = ov.Send
				}
			}
		}
		var raw []byte
		var t0 time.Time
		for { // one pass per attempt; only a reactive compaction (§7F.1) loops
			wire, err := c.emitMessages(sendOr(send, messages))
			if err != nil {
				return RunResult{}, err
			}
			body := map[string]any{
				"model":    turnModel,
				"messages": wire,
			}
			if len(tools) > 0 {
				body["tools"] = tools
				body["tool_choice"] = "auto"
			}
			body = c.finalizeBody(body)
			toolsJSON.apply(c, body)
			t0 = time.Now()
			var served string
			raw, served, err = c.postJSONModels(ctx, endpoint, authHeader, body, turnModel)
			turnModel = served
			lastModel = turnModel
			if err == nil {
				overflow.ok()
				break
			}
			c.emitLLM(turnModel, "error", t0, 0, 0)
			if ov, again, herr := c.harnessRejected(ctx, err, &rejectAsked, sendOr(send, messages), turn); herr != nil {
				return RunResult{}, herr
			} else if again {
				messages, send = applyRejected(ov, messages, send)
				continue
			}
			compacted, retry, rerr := c.reactOverflow(ctx, &overflow, err, messages, tools, turnModel, turn)
			if !retry {
				return RunResult{}, rerr
			}
			messages, send = compacted, nil
		}
		var data struct {
			Choices []struct {
				Message struct {
					Role      string `json:"role"`
					Content   string `json:"content"`
					ToolCalls []struct {
						ID       string `json:"id"`
						Type     string `json:"type"`
						Function struct {
							Name      string `json:"name"`
							Arguments string `json:"arguments"`
						} `json:"function"`
					} `json:"tool_calls"`
				} `json:"message"`
				FinishReason string `json:"finish_reason"`
			} `json:"choices"`
			Usage map[string]any `json:"usage"`
		}
		if err := json.Unmarshal(raw, &data); err != nil {
			c.emitLLM(turnModel, "error", t0, 0, 0)
			return RunResult{}, err
		}
		p, cp := perCall(data.Usage, string(StyleOpenAI))
		var cu Usage
		addUsage(&cu, data.Usage, string(StyleOpenAI))
		c.emitLLM(turnModel, "ok", t0, p, cp, cu.CacheReadTokens, cu.CacheWriteTokens)
		addUsage(&usage, data.Usage, string(StyleOpenAI))
		if c.opts.Hooks != nil && c.opts.Hooks.AfterLLM != nil {
			if err := c.opts.Hooks.AfterLLM(ctx, AfterLLMEvent{Response: decodeResponse(raw), Model: turnModel, Turn: turn, Usage: cu}); err != nil {
				return RunResult{}, err
			}
		}
		if len(data.Choices) == 0 {
			return c.endRun(lastModel, runStart, "", messages, toolCalls, turns, usage), nil
		}
		msg := data.Choices[0].Message

		// Append the assistant message (preserving tool_calls if any).
		asst := map[string]any{"role": "assistant", "content": msg.Content}
		if len(msg.ToolCalls) > 0 {
			var rawCalls []any
			for _, tc := range msg.ToolCalls {
				rawCalls = append(rawCalls, map[string]any{
					"id":   tc.ID,
					"type": "function",
					"function": map[string]any{
						"name":      tc.Function.Name,
						"arguments": tc.Function.Arguments,
					},
				})
			}
			asst["tool_calls"] = rawCalls
		}
		messages = append(messages, asst)

		malformed := false
		for _, tc := range msg.ToolCalls {
			malformed = malformed || malformedArgs(tc.Function.Arguments)
		}
		if nudge, drop := rec.decide(turn == c.maxTurns()-1, len(msg.ToolCalls) > 0, malformed, data.Choices[0].FinishReason == "length", msg.Content); nudge != "" {
			if drop {
				messages = messages[:len(messages)-1]
			}
			messages = append(messages, map[string]any{"role": "user", "content": nudge})
			continue
		}
		if len(msg.ToolCalls) == 0 {
			var more bool
			if messages, more, err = c.roundEnd(ctx, messages, turn, true, rec.final(msg.Content)); err != nil {
				return RunResult{}, err
			} else if more {
				rec.carry = ""
				continue
			}
			if v := rec.final(msg.Content); vs != nil {
				var vmore bool
				if messages, vmore = c.verifyTurn(ctx, vs, messages, turn, v); vmore {
					rec.carry = ""
					continue
				}
			}
			return c.endRunVerified(vs, c.endRun(lastModel, runStart, rec.final(msg.Content), messages, toolCalls, turns, usage)), nil
		}
		rec.carry = ""

		// Execute all tool calls in this turn concurrently (true parallel tool
		// calling). Each call writes its outcome to its own slot, so the transcript
		// is assembled in the order the model emitted the calls (deterministic,
		// independent of completion order).
		results := make([]any, len(msg.ToolCalls))
		records := make([]ToolCall, len(msg.ToolCalls))
		haltedAt := make([]*Request, len(msg.ToolCalls))
		sched := c.newToolSched()
		var mu sync.Mutex
		var hookErr error
		for i, tc := range msg.ToolCalls {
			sched.Go(c.callSafe(tk, tc.Function.Name, safeJSONArgs(tc.Function.Arguments)), func() {
				args, result, err := c.runTool(ctx, tk, tc.Function.Name, safeJSONArgs(tc.Function.Arguments), tc.ID, turn)
				if err == nil {
					if req := PendingOf(result); req != nil {
						stampRelayCallID(req, tc.ID) // the tool cannot know its own call id
						r, h, rerr := c.resolvePending(ctx, tk, tc.Function.Name, args, *req, tc.ID, turn)
						err, result = rerr, r
						haltedAt[i] = h
					}
				}
				if err == nil && ctx.Err() != nil {
					err = ctx.Err() // finished after cancellation: interrupted, not a result
				}
				if err != nil {
					mu.Lock()
					if hookErr == nil {
						hookErr = err
					}
					mu.Unlock()
					return
				}
				records[i] = c.toolCallRecord(tc.ID, tc.Function.Name, args, result)
				results[i] = withToolParts(map[string]any{
					"role":         "tool",
					"tool_call_id": tc.ID,
					"content":      result.Output,
				}, tc.Function.Name, toolPartsForModel(result))
			})
		}
		sched.Wait()
		if hookErr != nil {
			for i := range msg.ToolCalls { // keep the finished pairs; the rest are sealed as interrupted
				if results[i] != nil {
					toolCalls = append(toolCalls, records[i])
					messages = append(messages, results[i])
				}
			}
			return RunResult{}, hookErr
		}
		// Record in tool-call order; on the FIRST durable halt, surface it and stop —
		// deterministic, and the later suspensions' placeholder results never enter the
		// transcript (they re-suspend on resume). Mirrors the streaming path (G3).
		// Fold every relay suspension of this turn into the first (§10, ADR-0010 F2-a);
		// the first-in-order halt rule below is untouched.
		mergeRelayCalls(haltedAt)
		for i := range msg.ToolCalls {
			toolCalls = append(toolCalls, records[i])
			messages = append(messages, results[i])
			if haltedAt[i] != nil {
				return c.pendingRun(lastModel, runStart, *haltedAt[i], messages, toolCalls, turns, usage), nil
			}
		}
		if messages, _, err = c.roundEnd(ctx, messages, turn, false, ""); err != nil {
			return RunResult{}, err
		}
	}
	return c.endRunExhausted(lastModel, runStart, lastText(messages), messages, toolCalls, turns, usage), nil
}

// result assembles a RunResult, filling in the derived telemetry fields.
func (c *Client) result(model, text string, messages []any, toolCalls []ToolCall, turns int, usage Usage) RunResult {
	return RunResult{
		Text:          text,
		Messages:      messages,
		ToolCalls:     toolCalls,
		Files:         runFiles(toolCalls),
		ToolCallCount: len(toolCalls),
		Turns:         turns,
		Usage:         usage,
		Model:         model,
		Status:        "done",
	}
}

// pendingRun builds the terminal RunResult for a run that halted because a tool
// suspended and no WaitFor was configured (§10). Mirrors js Client.pendingRun.
func (c *Client) pendingRun(model string, runStart time.Time, request Request, messages []any, toolCalls []ToolCall, turns int, usage Usage) RunResult {
	c.emit(MetricEvent{Event: "run", Model: model, Turns: turns, ToolCalls: len(toolCalls), TotalTokens: usage.TotalTokens, Ms: msSince(runStart)})
	req := request
	return RunResult{
		Text:          request.Prompt,
		Messages:      messages,
		ToolCalls:     toolCalls,
		Files:         runFiles(toolCalls),
		ToolCallCount: len(toolCalls),
		Turns:         turns,
		Usage:         usage,
		Model:         model,
		Status:        "pending",
		Pending:       &req,
	}
}

// resolvePending resolves a suspended tool result (§10). It calls WaitFor(request),
// and on an Ok Answer re-executes the same tool once with ToolContext.Answer set,
// feeding that result back. When WaitFor is not configured it returns halted set to
// the request so the run stops and surfaces it. On !Ok (declined/expired) or a
// second suspension (unresolved) it returns an error ToolResult — never looping
// forever on the same request. Mirrors js Client.resolvePending.
func (c *Client) resolvePending(ctx context.Context, tk *Toolkit, name string, args map[string]any, request Request, id string, turn int) (result ToolResult, halted *Request, err error) {
	name, args, _ = c.unwrapCall(name, args)
	if c.opts.WaitFor == nil && c.opts.WaitForCtx == nil {
		req := request
		return ToolResult{Output: request.Prompt, IsError: true}, &req, nil
	}
	var answer Answer
	if c.opts.WaitForCtx != nil {
		answer, err = c.opts.WaitForCtx(ctx, request)
	} else {
		answer, err = c.opts.WaitFor(request)
	}
	if err != nil {
		return ToolResult{}, nil, err
	}
	if !answer.Ok {
		return ToolResult{Output: "declined/expired: " + request.Prompt, IsError: true}, nil, nil
	}
	start := time.Now()
	result, err = tk.executeCall(ctx, name, args, id, &answer)
	if err != nil {
		return ToolResult{}, nil, err
	}
	if c.opts.Hooks != nil && c.opts.Hooks.AfterTool != nil {
		ov, herr := c.opts.Hooks.AfterTool(ctx, AfterToolEvent{Name: name, Args: args, Result: result, ID: id, Turn: turn})
		if herr != nil {
			return ToolResult{}, nil, herr
		}
		if ov != nil && ov.Result != nil {
			result = *ov.Result
		}
	}
	source := "custom"
	if t, ok := tk.Get(name); ok {
		source = string(t.Source)
	}
	c.emitTool(name, source, result, start)
	if PendingOf(result) != nil {
		result = ToolResult{Output: "unresolved: " + request.Prompt, IsError: true} // never loop forever
	}
	return result, nil, nil
}

// ---- Anthropic-style: POST {baseURL}/messages ----

func (c *Client) runAnthropic(ctx context.Context, prompt any, tk *Toolkit, history []any) (res RunResult, err error) {
	tk = c.withHarnessTools(ctx, tk)
	key, err := c.resolveKey()
	if err != nil {
		return RunResult{}, err
	}
	base := strings.TrimRight(c.opts.BaseURL, "/")
	endpoint := base + "/v1/messages"
	if strings.HasSuffix(base, "/v1") {
		endpoint = base + "/messages"
	}
	system := c.system(tk)
	var messages []any
	if len(history) > 0 {
		messages = append(messages, history...)
	}
	if prompt != any(resumeNoPrompt) { // a resume continues from the transcript, with no new user turn
		messages = append(messages, userMessage(prompt))
	}
	tools := ToAnthropic(c.requestTools(tk))
	toolsJSON := toolsWire{src: tools}
	var toolCalls []ToolCall
	var usage Usage
	turns := 0
	runStart := time.Now()
	rec := &stopRecovery{on: c.opts.StopRecovery}
	vs := c.newVerify()
	lastModel := c.opts.Model // the model of the last call made (SPEC §8: reported = transmitted)
	defer func() {
		if err != nil {
			c.emitRunError(lastModel, runStart, toolCalls, turns, usage, err)
			messages = keepPartial(ctx, messages)
			if c.isRunTimeout(ctx, err) {
				res, err = c.timedOutRun(lastModel, messages, toolCalls, turns, usage)
			}
		}
	}()

	headers := map[string]string{
		"x-api-key":         key,
		"anthropic-version": "2023-06-01",
	}

	var overflow overflowBreaker // §7F.1 per-run counters
	for turn := 0; turn < c.maxTurns(); turn++ {
		turns++
		turnModel := c.opts.Model
		var send []any       // LLMOverride.Send: this call's messages, not kept
		rejectAsked := false // ClientOverrides.OnRejected: once per turn
		if c.opts.Hooks != nil && c.opts.Hooks.BeforeLLM != nil {
			ov, err := c.opts.Hooks.BeforeLLM(ctx, BeforeLLMEvent{Messages: messages, Tools: tools, Model: c.opts.Model, Turn: turn})
			if err != nil {
				return RunResult{}, err
			}
			if ov != nil {
				if ov.Messages != nil {
					messages = ov.Messages
				}
				if ov.Tools != nil {
					tools = ov.Tools
				}
				if ov.Model != "" {
					turnModel = ov.Model
				}
				if ov.Send != nil {
					send = ov.Send
				}
			}
		}
		var raw []byte
		var t0 time.Time
		for { // one pass per attempt; only a reactive compaction (§7F.1) loops
			wire, err := c.emitMessages(sendOr(send, messages))
			if err != nil {
				return RunResult{}, err
			}
			body := map[string]any{
				"model":      turnModel,
				"max_tokens": 4096,
				"messages":   wire,
			}
			if system != "" {
				body["system"] = system
			}
			if len(tools) > 0 {
				body["tools"] = tools
			}
			body = c.finalizeBody(body)
			toolsJSON.apply(c, body)
			t0 = time.Now()
			var served string
			raw, served, err = c.postJSONModels(ctx, endpoint, headers, body, turnModel)
			turnModel = served
			lastModel = turnModel
			if err == nil {
				overflow.ok()
				break
			}
			c.emitLLM(turnModel, "error", t0, 0, 0)
			if ov, again, herr := c.harnessRejected(ctx, err, &rejectAsked, sendOr(send, messages), turn); herr != nil {
				return RunResult{}, herr
			} else if again {
				messages, send = applyRejected(ov, messages, send)
				continue
			}
			compacted, retry, rerr := c.reactOverflow(ctx, &overflow, err, messages, tools, turnModel, turn)
			if !retry {
				return RunResult{}, rerr
			}
			messages, send = compacted, nil
		}
		var data struct {
			Content []struct {
				Type  string `json:"type"`
				Text  string `json:"text"`
				ID    string `json:"id"`
				Name  string `json:"name"`
				Input any    `json:"input"`
			} `json:"content"`
			StopReason string         `json:"stop_reason"`
			Usage      map[string]any `json:"usage"`
		}
		if err := json.Unmarshal(raw, &data); err != nil {
			c.emitLLM(turnModel, "error", t0, 0, 0)
			return RunResult{}, err
		}
		p, cp := perCall(data.Usage, string(StyleAnthropic))
		var cu Usage
		addUsage(&cu, data.Usage, string(StyleAnthropic))
		c.emitLLM(turnModel, "ok", t0, p, cp, cu.CacheReadTokens, cu.CacheWriteTokens)
		addUsage(&usage, data.Usage, string(StyleAnthropic))
		if c.opts.Hooks != nil && c.opts.Hooks.AfterLLM != nil {
			if err := c.opts.Hooks.AfterLLM(ctx, AfterLLMEvent{Response: decodeResponse(raw), Model: turnModel, Turn: turn, Usage: cu}); err != nil {
				return RunResult{}, err
			}
		}

		// Re-marshal the content blocks as the assistant message.
		var content []any
		var uses []struct {
			ID    string
			Name  string
			Input map[string]any
		}
		var textParts []string
		malformed := false
		for _, b := range data.Content {
			switch b.Type {
			case "text":
				if b.Text == "" { // §8.x: Anthropic rejects empty text blocks in history
					continue
				}
				content = append(content, map[string]any{"type": "text", "text": b.Text})
				textParts = append(textParts, b.Text)
			case "tool_use":
				malformed = malformed || malformedInput(b.Input)
				input, _ := b.Input.(map[string]any)
				content = append(content, map[string]any{
					"type":  "tool_use",
					"id":    b.ID,
					"name":  b.Name,
					"input": input,
				})
				uses = append(uses, struct {
					ID    string
					Name  string
					Input map[string]any
				}{b.ID, b.Name, input})
			}
		}
		appended := len(content) > 0 // §8.x: an all-empty reply is not stored
		if appended {
			messages = append(messages, map[string]any{"role": "assistant", "content": content})
		}

		if nudge, drop := rec.decide(turn == c.maxTurns()-1, len(uses) > 0, malformed, data.StopReason == "max_tokens", strings.Join(textParts, "")); nudge != "" {
			if drop && appended {
				messages = messages[:len(messages)-1]
			}
			messages = append(messages, map[string]any{"role": "user", "content": nudge})
			continue
		}
		if len(uses) == 0 {
			var more bool
			if messages, more, err = c.roundEnd(ctx, messages, turn, true, rec.final(strings.Join(textParts, ""))); err != nil {
				return RunResult{}, err
			} else if more {
				rec.carry = ""
				continue
			}
			if v := rec.final(strings.Join(textParts, "")); vs != nil {
				var vmore bool
				if messages, vmore = c.verifyTurn(ctx, vs, messages, turn, v); vmore {
					rec.carry = ""
					continue
				}
			}
			return c.endRunVerified(vs, c.endRun(lastModel, runStart, rec.final(strings.Join(textParts, "")), messages, toolCalls, turns, usage)), nil
		}
		rec.carry = ""

		// Execute all tool_use blocks in this turn concurrently. Each block writes its
		// outcome to its own slot so the tool_result blocks map deterministically to
		// their tool_use ids (independent of completion order).
		results := make([]any, len(uses))
		records := make([]ToolCall, len(uses))
		haltedAt := make([]*Request, len(uses))
		sched := c.newToolSched()
		var mu sync.Mutex
		var hookErr error
		for i, u := range uses {
			sched.Go(c.callSafe(tk, u.Name, u.Input), func() {
				in := u.Input
				if in == nil {
					in = map[string]any{}
				}
				args, result, err := c.runTool(ctx, tk, u.Name, in, u.ID, turn)
				if err == nil {
					if req := PendingOf(result); req != nil {
						stampRelayCallID(req, u.ID) // the tool cannot know its own call id
						r, h, rerr := c.resolvePending(ctx, tk, u.Name, args, *req, u.ID, turn)
						err, result = rerr, r
						haltedAt[i] = h
					}
				}
				if err == nil && ctx.Err() != nil {
					err = ctx.Err() // finished after cancellation: interrupted, not a result
				}
				if err != nil {
					mu.Lock()
					if hookErr == nil {
						hookErr = err
					}
					mu.Unlock()
					return
				}
				records[i] = c.toolCallRecord(u.ID, u.Name, args, result)
				results[i] = withToolParts(map[string]any{
					"type":        "tool_result",
					"tool_use_id": u.ID,
					"content":     result.Output,
					"is_error":    result.IsError,
				}, u.Name, toolPartsForModel(result))
			})
		}
		sched.Wait()
		if hookErr != nil {
			messages = appendFinishedBlocks(messages, results)
			return RunResult{}, hookErr
		}
		// Assemble the tool_result blocks in call order; on the FIRST durable halt,
		// include up to and including that block, surface it and stop — the later
		// suspensions' placeholder results never enter the transcript (they re-suspend
		// on resume). Mirrors the streaming path (G3).
		// Fold every relay suspension of this turn into the first one, so a single
		// surfaced Request carries all N calls (§10, ADR-0010 F2-a). The first-in-order
		// halt rule below is untouched — only the Request's payload grows.
		mergeRelayCalls(haltedAt)
		blocks := make([]any, 0, len(uses))
		var haltReq *Request
		for i := range uses {
			toolCalls = append(toolCalls, records[i])
			blocks = append(blocks, results[i])
			if haltedAt[i] != nil {
				haltReq = haltedAt[i]
				break
			}
		}
		messages = append(messages, map[string]any{"role": "user", "content": blocks})
		if haltReq != nil {
			return c.pendingRun(lastModel, runStart, *haltReq, messages, toolCalls, turns, usage), nil
		}
		if messages, _, err = c.roundEnd(ctx, messages, turn, false, ""); err != nil {
			return RunResult{}, err
		}
	}
	return c.endRunExhausted(lastModel, runStart, "", messages, toolCalls, turns, usage), nil
}

// decodeResponse decodes a raw provider response body into a map for AfterLLM.
// Returns nil on failure (the hook still observes the model/turn).
func decodeResponse(raw []byte) map[string]any {
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil
	}
	return out
}

// safeJSONArgs parses a tool-call arguments JSON string into a map, defaulting to
// an empty map on failure.
func safeJSONArgs(s string) map[string]any {
	if s == "" {
		return map[string]any{}
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(s), &out); err != nil || out == nil {
		return map[string]any{}
	}
	return out
}

// ---- Streaming ----

// Stream runs the agent loop and returns a channel of StreamEvent. The loop runs
// in a goroutine that sends events (text deltas, tool_call, tool_result, usage)
// and closes the channel when done. The final event is always either a
// {Type:"done", Result, Usage} (success) or a {Type:"error", Err} (failure) —
// errors surface as a terminal "error" event rather than a separate return so a
// single range-over-channel sees the whole stream. A run-level TimeoutMs and ctx
// cancellation both abort the in-flight request and end the stream with an
// "error" event carrying ctx.Err(). Mirrors js Client.stream.
func (c *Client) Stream(ctx context.Context, prompt string, tk *Toolkit) (<-chan StreamEvent, error) {
	return c.StreamWithID(ctx, prompt, tk, "")
}

// StreamWithID is the stateful counterpart to Stream. With a non-empty id it is
// stateful (like Ask): the thread's transcript is loaded as history before
// streaming, and the updated RunResult.Messages is saved back to the
// ConversationStore on the terminal "done" event — so the next call with the
// same id continues the conversation. An empty id ⇒ stateless (identical to
// Stream, the store untouched). Mirrors js Client.stream(prompt, { id }).
func (c *Client) StreamWithID(ctx context.Context, prompt string, tk *Toolkit, id string) (<-chan StreamEvent, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	var history []any
	if id != "" {
		h, err := c.store.Get(id)
		if err != nil {
			return nil, err
		}
		history = h
	}
	ch := make(chan StreamEvent, 16)
	stream := func(dctx context.Context, out chan<- StreamEvent) error {
		// Side channel for in-process GenerateStream events that are not text
		// (e.g. an ACP agent's own tool calls). Guarded so a late event after
		// the loop returned is dropped instead of sent on a closed channel.
		var sideMu sync.Mutex
		sideOpen := true
		defer func() { sideMu.Lock(); sideOpen = false; sideMu.Unlock() }()
		dctx, _ = withAgentFiles(dctx)
		dctx, endRun := c.startRun(withConversationID(dctx, id))
		defer endRun()
		dctx = withStreamSide(dctx, func(ev StreamEvent) {
			sideMu.Lock()
			defer sideMu.Unlock()
			if sideOpen {
				out <- ev
			}
		})
		if c.opts.Style == StyleAnthropic {
			return c.streamAnthropic(dctx, prompt, tk, history, out)
		}
		return c.streamOpenAI(dctx, prompt, tk, history, out)
	}
	go func() {
		dctx, cancel := c.withDeadline(ctx)
		defer cancel()
		defer close(ch)
		// Stateless: stream straight through.
		if id == "" {
			if err := stream(dctx, ch); err != nil {
				ch <- StreamEvent{Type: "error", Err: err}
			}
			return
		}
		// Stateful: intercept the terminal "done" event to persist the transcript
		// (mirrors js stream() saving on done when an id is set).
		inner := make(chan StreamEvent, 16)
		sink := &partialTranscript{}
		go func() {
			defer close(inner)
			if err := stream(withPartialSink(dctx, sink), inner); err != nil {
				inner <- StreamEvent{Type: "error", Err: err}
			}
		}()
		for ev := range inner {
			if ev.Type == "done" && ev.Result != nil {
				ev.Result.ConversationID = id
			}
			if ev.Type == "error" {
				c.savePartial(id, history, prompt, tk, sink) // interrupted turn: save, still emit the error
			}
			if ev.Type == "done" && ev.Result != nil {
				if err := c.store.Save(id, ev.Result.Messages); err != nil {
					ch <- StreamEvent{Type: "error", Err: err}
					return
				}
			}
			ch <- ev
		}
	}()
	return ch, nil
}

// ---- Streaming: OpenAI-style ----

func (c *Client) streamOpenAI(ctx context.Context, prompt any, tk *Toolkit, history []any, ch chan<- StreamEvent) (err error) {
	tk = c.withHarnessTools(ctx, tk)
	key, err := c.resolveKey()
	if err != nil {
		return err
	}
	endpoint := strings.TrimRight(c.opts.BaseURL, "/") + "/chat/completions"

	var messages []any
	if len(history) > 0 {
		// Continue an existing transcript; the system prompt is already in it.
		messages = append(messages, history...)
	} else if sys := c.system(tk); sys != "" {
		messages = append(messages, map[string]any{"role": "system", "content": sys})
	}
	if prompt != any(resumeNoPrompt) { // a resume continues from the transcript, with no new user turn
		messages = append(messages, userMessage(prompt))
	}
	tools := ToOpenAI(c.requestTools(tk))
	var toolCalls []ToolCall
	var usage Usage
	turns := 0
	runStart := time.Now()
	rec := &stopRecovery{on: c.opts.StopRecovery}
	vs := c.newVerify()
	lastModel := c.opts.Model // the model of the last call made (SPEC §8: reported = transmitted)
	defer func() {
		if err != nil {
			c.emitRunError(lastModel, runStart, toolCalls, turns, usage, err)
			messages = keepPartial(ctx, messages)
			if c.isRunTimeout(ctx, err) {
				// The streaming paths have no RunResult to populate here (the
				// terminal one rides the channel), but the message must still
				// name the budget rather than read as caller cancellation.
				err = &RunTimeoutError{TimeoutMs: c.opts.TimeoutMs}
			}
		}
	}()

	var overflow overflowBreaker // §7F.1 per-run counters
	for turn := 0; turn < c.maxTurns(); turn++ {
		turns++
		turnModel := c.opts.Model
		var send []any       // LLMOverride.Send: this call's messages, not kept
		rejectAsked := false // ClientOverrides.OnRejected: once per turn
		if c.opts.Hooks != nil && c.opts.Hooks.BeforeLLM != nil {
			ov, err := c.opts.Hooks.BeforeLLM(ctx, BeforeLLMEvent{Messages: messages, Tools: tools, Model: c.opts.Model, Turn: turn})
			if err != nil {
				return err
			}
			if ov != nil {
				if ov.Messages != nil {
					messages = ov.Messages
				}
				if ov.Tools != nil {
					tools = ov.Tools
				}
				if ov.Model != "" {
					turnModel = ov.Model
				}
				if ov.Send != nil {
					send = ov.Send
				}
			}
		}
		var resp *http.Response
		var t0 time.Time
		for { // one pass per attempt; only a reactive compaction (§7F.1) loops
			wire, err := c.emitMessages(sendOr(send, messages))
			if err != nil {
				return err
			}
			sbody := map[string]any{
				"model":          turnModel,
				"messages":       wire,
				"stream":         true,
				"stream_options": map[string]any{"include_usage": true},
			}
			if len(tools) > 0 {
				sbody["tools"] = tools
				sbody["tool_choice"] = "auto"
			}
			fbody := c.finalizeBody(sbody)
			body, err := json.Marshal(fbody)
			if err != nil {
				return err
			}
			t0 = time.Now()
			var served string
			resp, served, err = c.llmFetchModels(ctx, endpoint, map[string]string{"Authorization": "Bearer " + key}, fbody, body, turnModel, func(e StreamEvent) { ch <- e }, func(from, to string) {
				ch <- StreamEvent{Type: "fallback", From: from, To: to}
			})
			turnModel = served
			lastModel = turnModel
			if err != nil {
				c.emitLLM(turnModel, "error", t0, 0, 0)
				return err
			}
			if resp.StatusCode >= 200 && resp.StatusCode < 300 {
				overflow.ok()
				break
			}
			out, _ := io.ReadAll(resp.Body)
			ra := resp.Header.Get("Retry-After")
			resp.Body.Close()
			c.emitLLM(turnModel, "error", t0, 0, 0)
			perr := newProviderError(resp.StatusCode, out, ra)
			if ov, again, herr := c.harnessRejected(ctx, perr, &rejectAsked, sendOr(send, messages), turn); herr != nil {
				return herr
			} else if again {
				messages, send = applyRejected(ov, messages, send)
				continue
			}
			compacted, retry, rerr := c.reactOverflow(ctx, &overflow, perr, messages, tools, turnModel, turn)
			if !retry {
				return rerr
			}
			messages, send = compacted, nil
		}
		beforeP, beforeC := usage.PromptTokens, usage.CompletionTokens
		beforeCR, beforeCW := usage.CacheReadTokens, usage.CacheWriteTokens

		var content strings.Builder
		// acc maps tool_call index -> assembled call; order preserves first-seen index.
		acc := map[int]*streamCall{}
		var order []int
		finish := ""
		sErr := scanSSE(ctx, resp.Body, func(line string) (bool, error) {
			if !strings.HasPrefix(line, "data:") {
				return true, nil
			}
			payload := strings.TrimSpace(line[5:])
			if payload == "[DONE]" {
				return false, nil
			}
			j := safeParseMap(payload)
			if j == nil {
				return true, nil
			}
			if u, ok := j["usage"].(map[string]any); ok {
				addUsage(&usage, u, string(StyleOpenAI))
			}
			choice := firstChoice(j)
			if fr, ok := choice["finish_reason"].(string); ok && fr != "" {
				finish = fr
			}
			d, _ := choice["delta"].(map[string]any)
			if d == nil {
				return true, nil
			}
			if txt, ok := d["content"].(string); ok && txt != "" {
				content.WriteString(txt)
				ch <- StreamEvent{Type: "text", Delta: txt}
			}
			tcs, _ := d["tool_calls"].([]any)
			for _, raw := range tcs {
				tc, ok := raw.(map[string]any)
				if !ok {
					continue
				}
				idx := 0
				if f, ok := tc["index"].(float64); ok {
					idx = int(f)
				}
				slot := acc[idx]
				if slot == nil {
					slot = &streamCall{}
					acc[idx] = slot
					order = append(order, idx)
				}
				if id, ok := tc["id"].(string); ok && id != "" {
					slot.id = id
				}
				if fn, ok := tc["function"].(map[string]any); ok {
					if n, ok := fn["name"].(string); ok {
						slot.name += n
					}
					if a, ok := fn["arguments"].(string); ok {
						slot.args += a
					}
				}
			}
			return true, nil
		})
		resp.Body.Close()
		if sErr != nil {
			c.emitLLM(turnModel, "error", t0, 0, 0)
			return sErr
		}
		c.emitLLM(turnModel, "ok", t0, usage.PromptTokens-beforeP, usage.CompletionTokens-beforeC, usage.CacheReadTokens-beforeCR, usage.CacheWriteTokens-beforeCW)
		if c.opts.Hooks != nil && c.opts.Hooks.AfterLLM != nil {
			if err := c.opts.Hooks.AfterLLM(ctx, AfterLLMEvent{Response: map[string]any{"streamed": true}, Model: turnModel, Turn: turn, Usage: streamUsage(usage, beforeP, beforeC, beforeCR, beforeCW)}); err != nil {
				return err
			}
		}

		calls := make([]*streamCall, 0, len(order))
		for _, idx := range order {
			calls = append(calls, acc[idx])
		}
		malformed := false
		for _, cc := range calls {
			malformed = malformed || malformedArgs(cc.args)
		}
		if nudge, drop := rec.decide(turn == c.maxTurns()-1, len(calls) > 0, malformed, finish == "length", content.String()); nudge != "" {
			if !drop { // only a truncated text reply is kept
				messages = append(messages, map[string]any{"role": "assistant", "content": content.String()})
			}
			messages = append(messages, map[string]any{"role": "user", "content": nudge})
			continue
		}
		if len(calls) == 0 {
			text := content.String()
			messages = append(messages, map[string]any{"role": "assistant", "content": text})
			var more bool
			if messages, more, err = c.roundEnd(ctx, messages, turn, true, rec.final(text)); err != nil {
				return err
			} else if more {
				rec.carry = ""
				continue
			}
			if v := rec.final(text); vs != nil {
				var vmore bool
				if messages, vmore = c.verifyTurn(ctx, vs, messages, turn, v); vmore {
					rec.carry = ""
					continue
				}
			}
			u := usage
			ch <- StreamEvent{Type: "usage", Usage: &u}
			res := c.endRunVerified(vs, c.endRun(lastModel, runStart, rec.final(text), messages, toolCalls, turns, usage))
			withAgentFilesResult(ctx, &res)
			ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
			return nil
		}

		rec.carry = ""
		// Append the assistant message with assembled tool_calls.
		var rawCalls []any
		for _, cc := range calls {
			rawCalls = append(rawCalls, map[string]any{
				"id":       cc.id,
				"type":     "function",
				"function": map[string]any{"name": cc.name, "arguments": cc.args},
			})
		}
		asst := map[string]any{"role": "assistant", "tool_calls": rawCalls}
		if content.Len() > 0 {
			asst["content"] = content.String()
		} else {
			asst["content"] = nil
		}
		messages = append(messages, asst)

		for _, cc := range calls {
			ch <- c.callEvent(cc.id, cc.name, safeJSONArgs(cc.args))
		}
		// Execute tool calls concurrently; results[] keeps call order.
		results := make([]any, len(calls))
		records := make([]ToolCall, len(calls))
		events := make([]StreamEvent, len(calls))
		haltedAt := make([]*Request, len(calls))
		sched := c.newToolSched()
		var hookErr error
		var mu sync.Mutex
		for i, cc := range calls {
			sched.Go(c.callSafe(tk, cc.name, safeJSONArgs(cc.args)), func() {
				args, result, err := c.runTool(ctx, tk, cc.name, safeJSONArgs(cc.args), cc.id, turn)
				if err == nil {
					if req := PendingOf(result); req != nil {
						stampRelayCallID(req, cc.id)                     // the tool cannot know its own call id
						ch <- StreamEvent{Type: "pending", Request: req} // surface BEFORE WaitFor so a channel can push the link
						r, h, rerr := c.resolvePending(ctx, tk, cc.name, args, *req, cc.id, turn)
						err, result = rerr, r
						haltedAt[i] = h
					}
				}
				if err == nil && ctx.Err() != nil {
					err = ctx.Err() // finished after cancellation: interrupted, not a result
				}
				if err != nil {
					mu.Lock()
					if hookErr == nil {
						hookErr = err
					}
					mu.Unlock()
					return
				}
				records[i] = c.toolCallRecord(cc.id, cc.name, args, result)
				results[i] = withToolParts(map[string]any{"role": "tool", "tool_call_id": cc.id, "content": result.Output}, cc.name, toolPartsForModel(result))
				events[i] = c.resultEvent(cc.id, cc.name, safeJSONArgs(cc.args), result)
			})
		}
		sched.Wait()
		if hookErr != nil {
			for i := range calls { // keep the finished pairs; the rest are sealed as interrupted
				if results[i] != nil {
					toolCalls = append(toolCalls, records[i])
					messages = append(messages, results[i])
				}
			}
			return hookErr
		}
		// Record in tool-call order; on the FIRST durable halt, append that one tool
		// result, surface it and stop — later suspensions' placeholder results never
		// enter the transcript (they re-suspend on resume). Mirrors js streamOpenAI (G3).
		// Relay suspensions of this turn are folded into the first (§10, ADR-0010 F2-a);
		// the first-in-order halt rule is untouched.
		mergeRelayCalls(haltedAt)
		for i := range calls {
			toolCalls = append(toolCalls, records[i])
			messages = append(messages, results[i])
			if haltedAt[i] != nil {
				res := c.pendingRun(lastModel, runStart, *haltedAt[i], messages, toolCalls, turns, usage)
				u := usage
				withAgentFilesResult(ctx, &res)
				ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
				return nil
			}
			ch <- events[i]
		}
		if messages, _, err = c.roundEnd(ctx, messages, turn, false, ""); err != nil {
			return err
		}
	}
	res := c.endRunExhausted(lastModel, runStart, lastText(messages), messages, toolCalls, turns, usage)
	u := usage
	withAgentFilesResult(ctx, &res)
	ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
	return nil
}

// lastText returns the last assistant message's string content, or "".
func lastText(messages []any) string {
	for i := len(messages) - 1; i >= 0; i-- {
		m, ok := messages[i].(map[string]any)
		if !ok || m["role"] != "assistant" {
			continue
		}
		if s, ok := m["content"].(string); ok {
			return s
		}
	}
	return ""
}

// ---- Streaming: Anthropic-style ----

func (c *Client) streamAnthropic(ctx context.Context, prompt any, tk *Toolkit, history []any, ch chan<- StreamEvent) (err error) {
	tk = c.withHarnessTools(ctx, tk)
	key, err := c.resolveKey()
	if err != nil {
		return err
	}
	base := strings.TrimRight(c.opts.BaseURL, "/")
	endpoint := base + "/v1/messages"
	if strings.HasSuffix(base, "/v1") {
		endpoint = base + "/messages"
	}
	system := c.system(tk)
	var messages []any
	if len(history) > 0 {
		messages = append(messages, history...)
	}
	if prompt != any(resumeNoPrompt) { // a resume continues from the transcript, with no new user turn
		messages = append(messages, userMessage(prompt))
	}
	tools := ToAnthropic(c.requestTools(tk))
	var toolCalls []ToolCall
	var usage Usage
	turns := 0
	runStart := time.Now()
	rec := &stopRecovery{on: c.opts.StopRecovery}
	vs := c.newVerify()
	lastModel := c.opts.Model // the model of the last call made (SPEC §8: reported = transmitted)
	defer func() {
		if err != nil {
			c.emitRunError(lastModel, runStart, toolCalls, turns, usage, err)
			messages = keepPartial(ctx, messages)
			if c.isRunTimeout(ctx, err) {
				// The streaming paths have no RunResult to populate here (the
				// terminal one rides the channel), but the message must still
				// name the budget rather than read as caller cancellation.
				err = &RunTimeoutError{TimeoutMs: c.opts.TimeoutMs}
			}
		}
	}()

	headers := map[string]string{"x-api-key": key, "anthropic-version": "2023-06-01"}

	var overflow overflowBreaker // §7F.1 per-run counters
	for turn := 0; turn < c.maxTurns(); turn++ {
		turns++
		turnModel := c.opts.Model
		var send []any       // LLMOverride.Send: this call's messages, not kept
		rejectAsked := false // ClientOverrides.OnRejected: once per turn
		if c.opts.Hooks != nil && c.opts.Hooks.BeforeLLM != nil {
			ov, err := c.opts.Hooks.BeforeLLM(ctx, BeforeLLMEvent{Messages: messages, Tools: tools, Model: c.opts.Model, Turn: turn})
			if err != nil {
				return err
			}
			if ov != nil {
				if ov.Messages != nil {
					messages = ov.Messages
				}
				if ov.Tools != nil {
					tools = ov.Tools
				}
				if ov.Model != "" {
					turnModel = ov.Model
				}
				if ov.Send != nil {
					send = ov.Send
				}
			}
		}
		var resp *http.Response
		var t0 time.Time
		for { // one pass per attempt; only a reactive compaction (§7F.1) loops
			wire, err := c.emitMessages(sendOr(send, messages))
			if err != nil {
				return err
			}
			reqBody := map[string]any{
				"model":      turnModel,
				"max_tokens": 4096,
				"messages":   wire,
				"stream":     true,
			}
			if system != "" {
				reqBody["system"] = system
			}
			if len(tools) > 0 {
				reqBody["tools"] = tools
			}
			fbody := c.finalizeBody(reqBody)
			body, err := json.Marshal(fbody)
			if err != nil {
				return err
			}
			t0 = time.Now()
			var served string
			resp, served, err = c.llmFetchModels(ctx, endpoint, headers, fbody, body, turnModel, func(e StreamEvent) { ch <- e }, func(from, to string) {
				ch <- StreamEvent{Type: "fallback", From: from, To: to}
			})
			turnModel = served
			lastModel = turnModel
			if err != nil {
				c.emitLLM(turnModel, "error", t0, 0, 0)
				return err
			}
			if resp.StatusCode >= 200 && resp.StatusCode < 300 {
				overflow.ok()
				break
			}
			out, _ := io.ReadAll(resp.Body)
			ra := resp.Header.Get("Retry-After")
			resp.Body.Close()
			c.emitLLM(turnModel, "error", t0, 0, 0)
			perr := newProviderError(resp.StatusCode, out, ra)
			if ov, again, herr := c.harnessRejected(ctx, perr, &rejectAsked, sendOr(send, messages), turn); herr != nil {
				return herr
			} else if again {
				messages, send = applyRejected(ov, messages, send)
				continue
			}
			compacted, retry, rerr := c.reactOverflow(ctx, &overflow, perr, messages, tools, turnModel, turn)
			if !retry {
				return rerr
			}
			messages, send = compacted, nil
		}
		beforeP, beforeC := usage.PromptTokens, usage.CompletionTokens
		beforeCR, beforeCW := usage.CacheReadTokens, usage.CacheWriteTokens

		blocks := map[int]*streamBlock{}
		var order []int
		stopReason := ""
		sErr := scanSSE(ctx, resp.Body, func(line string) (bool, error) {
			if !strings.HasPrefix(line, "data:") {
				return true, nil
			}
			j := safeParseMap(strings.TrimSpace(line[5:]))
			if j == nil {
				return true, nil
			}
			switch j["type"] {
			case "message_start":
				if m, ok := j["message"].(map[string]any); ok {
					if u, ok := m["usage"].(map[string]any); ok {
						addUsage(&usage, u, string(StyleAnthropic))
					}
				}
			case "content_block_start":
				idx := intField(j, "index")
				cb, _ := j["content_block"].(map[string]any)
				b := &streamBlock{}
				if cb != nil {
					b.typ, _ = cb["type"].(string)
					b.id, _ = cb["id"].(string)
					b.name, _ = cb["name"].(string)
				}
				blocks[idx] = b
				order = append(order, idx)
			case "content_block_delta":
				idx := intField(j, "index")
				b := blocks[idx]
				if b == nil {
					return true, nil
				}
				d, _ := j["delta"].(map[string]any)
				switch d["type"] {
				case "text_delta":
					if t, ok := d["text"].(string); ok {
						b.text += t
						ch <- StreamEvent{Type: "text", Delta: t}
					}
				case "input_json_delta":
					if p, ok := d["partial_json"].(string); ok {
						b.json += p
					}
				}
			case "message_delta":
				if d, ok := j["delta"].(map[string]any); ok {
					if sr, ok := d["stop_reason"].(string); ok && sr != "" {
						stopReason = sr
					}
				}
				if u, ok := j["usage"].(map[string]any); ok {
					addUsage(&usage, u, string(StyleAnthropic))
				}
			}
			return true, nil
		})
		resp.Body.Close()
		if sErr != nil {
			c.emitLLM(turnModel, "error", t0, 0, 0)
			return sErr
		}
		c.emitLLM(turnModel, "ok", t0, usage.PromptTokens-beforeP, usage.CompletionTokens-beforeC, usage.CacheReadTokens-beforeCR, usage.CacheWriteTokens-beforeCW)
		if c.opts.Hooks != nil && c.opts.Hooks.AfterLLM != nil {
			if err := c.opts.Hooks.AfterLLM(ctx, AfterLLMEvent{Response: map[string]any{"streamed": true}, Model: turnModel, Turn: turn, Usage: streamUsage(usage, beforeP, beforeC, beforeCR, beforeCW)}); err != nil {
				return err
			}
		}

		var content []any
		type useBlock struct {
			id, name string
			input    map[string]any
		}
		var uses []useBlock
		var textParts []string
		malformed := false
		for _, idx := range order {
			b := blocks[idx]
			if b.typ == "tool_use" {
				malformed = malformed || malformedArgs(b.json)
				in := safeJSONArgs(b.json)
				content = append(content, map[string]any{"type": "tool_use", "id": b.id, "name": b.name, "input": in})
				uses = append(uses, useBlock{b.id, b.name, in})
			} else if b.text != "" { // §8.x: Anthropic rejects empty text blocks in history
				content = append(content, map[string]any{"type": "text", "text": b.text})
				textParts = append(textParts, b.text)
			}
		}
		appended := len(content) > 0 // §8.x: an all-empty reply is not stored
		if appended {
			messages = append(messages, map[string]any{"role": "assistant", "content": content})
		}

		if nudge, drop := rec.decide(turn == c.maxTurns()-1, len(uses) > 0, malformed, stopReason == "max_tokens", strings.Join(textParts, "")); nudge != "" {
			if drop && appended {
				messages = messages[:len(messages)-1]
			}
			messages = append(messages, map[string]any{"role": "user", "content": nudge})
			continue
		}
		if stopReason != "tool_use" || len(uses) == 0 {
			text := rec.final(strings.Join(textParts, ""))
			var more bool
			if messages, more, err = c.roundEnd(ctx, messages, turn, true, text); err != nil {
				return err
			} else if more {
				rec.carry = ""
				continue
			}
			if vs != nil {
				var vmore bool
				if messages, vmore = c.verifyTurn(ctx, vs, messages, turn, text); vmore {
					rec.carry = ""
					continue
				}
			}
			u := usage
			ch <- StreamEvent{Type: "usage", Usage: &u}
			res := c.endRunVerified(vs, c.endRun(lastModel, runStart, text, messages, toolCalls, turns, usage))
			withAgentFilesResult(ctx, &res)
			ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
			return nil
		}

		rec.carry = ""
		for _, u := range uses {
			ch <- c.callEvent(u.id, u.name, u.input)
		}
		results := make([]any, len(uses))
		records := make([]ToolCall, len(uses))
		events := make([]StreamEvent, len(uses))
		haltedAt := make([]*Request, len(uses))
		sched := c.newToolSched()
		var hookErr error
		var mu sync.Mutex
		for i, u := range uses {
			sched.Go(c.callSafe(tk, u.name, u.input), func() {
				in := u.input
				if in == nil {
					in = map[string]any{}
				}
				args, result, err := c.runTool(ctx, tk, u.name, in, u.id, turn)
				if err == nil {
					if req := PendingOf(result); req != nil {
						stampRelayCallID(req, u.id)                      // the tool cannot know its own call id
						ch <- StreamEvent{Type: "pending", Request: req} // surface BEFORE WaitFor so a channel can push the link
						r, h, rerr := c.resolvePending(ctx, tk, u.name, args, *req, u.id, turn)
						err, result = rerr, r
						haltedAt[i] = h
					}
				}
				if err == nil && ctx.Err() != nil {
					err = ctx.Err() // finished after cancellation: interrupted, not a result
				}
				if err != nil {
					mu.Lock()
					if hookErr == nil {
						hookErr = err
					}
					mu.Unlock()
					return
				}
				records[i] = c.toolCallRecord(u.id, u.name, args, result)
				results[i] = withToolParts(map[string]any{"type": "tool_result", "tool_use_id": u.id, "content": result.Output, "is_error": result.IsError}, u.name, toolPartsForModel(result))
				events[i] = c.resultEvent(u.id, u.name, u.input, result)
			})
		}
		sched.Wait()
		if hookErr != nil {
			messages = appendFinishedBlocks(messages, results)
			return hookErr
		}
		// Assemble tool_result blocks in call order; on the FIRST durable halt, include
		// up to and including that block, push the user message, surface it and stop —
		// later suspensions' placeholder results never enter the transcript (they
		// re-suspend on resume). Mirrors js streamAnthropic (G3).
		// Fold every relay suspension of this turn into the first (§10, ADR-0010 F2-a);
		// the first-in-order halt rule below is untouched.
		mergeRelayCalls(haltedAt)
		resultBlocks := make([]any, 0, len(uses))
		for i := range uses {
			toolCalls = append(toolCalls, records[i])
			resultBlocks = append(resultBlocks, results[i])
			if haltedAt[i] != nil {
				messages = append(messages, map[string]any{"role": "user", "content": resultBlocks})
				res := c.pendingRun(lastModel, runStart, *haltedAt[i], messages, toolCalls, turns, usage)
				u := usage
				withAgentFilesResult(ctx, &res)
				ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
				return nil
			}
			ch <- events[i]
		}
		messages = append(messages, map[string]any{"role": "user", "content": resultBlocks})
		if messages, _, err = c.roundEnd(ctx, messages, turn, false, ""); err != nil {
			return err
		}
	}
	res := c.endRunExhausted(lastModel, runStart, "", messages, toolCalls, turns, usage)
	u := usage
	withAgentFilesResult(ctx, &res)
	ch <- StreamEvent{Type: "done", Result: &res, Usage: &u}
	return nil
}

// streamCall accumulates an OpenAI streamed tool call across delta chunks.
type streamCall struct {
	id, name, args string
}

// streamBlock accumulates an Anthropic streamed content block across deltas.
type streamBlock struct {
	typ, text, id, name, json string
}

// scanSSE reads an SSE body line-by-line with bufio.Scanner, invoking fn per
// line. fn returns (keepGoing, err); a false keepGoing stops cleanly (e.g.
// [DONE]). ctx cancellation aborts and returns ctx.Err(). Mirrors js sseLines.
func scanSSE(ctx context.Context, body io.Reader, fn func(line string) (bool, error)) error {
	sc := bufio.NewScanner(body)
	sc.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for sc.Scan() {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		line := strings.TrimRight(sc.Text(), "\r")
		cont, err := fn(line)
		if err != nil {
			return err
		}
		if !cont {
			return nil
		}
	}
	if err := sc.Err(); err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return err
	}
	return nil
}

// safeParseMap JSON-parses s into a map, returning nil on failure.
func safeParseMap(s string) map[string]any {
	var out map[string]any
	if err := json.Unmarshal([]byte(s), &out); err != nil {
		return nil
	}
	return out
}

// firstChoice returns choices[0] as a map, or an empty map.
func firstChoice(j map[string]any) map[string]any {
	cs, _ := j["choices"].([]any)
	if len(cs) == 0 {
		return map[string]any{}
	}
	c0, _ := cs[0].(map[string]any)
	if c0 == nil {
		return map[string]any{}
	}
	return c0
}

// intField reads an integer JSON field (decoded as float64), defaulting to 0.
func intField(j map[string]any, k string) int {
	if f, ok := j[k].(float64); ok {
		return int(f)
	}
	return 0
}

// ---- Conversation memory ----

// ConversationStore is where Ask(prompt, id) conversations are remembered — two
// methods. Ship InMemoryConversationStore; implement this for a file/db/redis
// provider to persist across processes. Mirrors js ConversationStore. Get
// returns a nil slice (like the JS `undefined`) when id has no stored
// transcript, and an error only on an unexpected failure a custom store wants to
// surface.
type ConversationStore interface {
	// Get returns the stored transcript for id, or nil when none exists.
	Get(id string) ([]any, error)
	// Save persists the (updated) transcript for id.
	Save(id string, messages []any) error
}

// InMemoryConversationStore is the default conversation provider — it keeps
// transcripts in memory for the client's lifetime. Safe for concurrent use;
// copies on get/save so callers can't mutate stored slices. Mirrors js
// InMemoryConversationStore.
type InMemoryConversationStore struct {
	mu      sync.Mutex
	msgs    map[string][]any
	updated map[string]time.Time
}

// NewInMemoryConversationStore builds an empty in-memory conversation store.
func NewInMemoryConversationStore() *InMemoryConversationStore {
	return &InMemoryConversationStore{msgs: map[string][]any{}, updated: map[string]time.Time{}}
}

// Get returns a copy of the stored transcript for id, or (nil, nil) when absent.
func (s *InMemoryConversationStore) Get(id string) ([]any, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, ok := s.msgs[id]
	if !ok {
		return nil, nil
	}
	clone := make([]any, len(m))
	copy(clone, m)
	return clone, nil
}

// Save stores a copy of the transcript under id.
func (s *InMemoryConversationStore) Save(id string, messages []any) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	clone := make([]any, len(messages))
	copy(clone, messages)
	s.msgs[id] = clone
	if s.updated == nil {
		s.updated = map[string]time.Time{}
	}
	s.updated[id] = time.Now()
	return nil
}

// Conversation is a stateful multi-turn conversation: each Send continues the
// same transcript (memory). Mirrors js Conversation. Not safe for concurrent
// Send calls.
type Conversation struct {
	client *Client
	tk     *Toolkit
	// Messages is the full running transcript (system + user + assistant + tool).
	Messages []any
}

// Conversation builds a Conversation bound to this client and toolkit.
func (c *Client) Conversation(tk *Toolkit) *Conversation {
	return &Conversation{client: c, tk: tk}
}

// Send sends the next user turn; prior history is retained automatically and the
// returned RunResult.Messages becomes the new transcript.
func (conv *Conversation) Send(ctx context.Context, prompt string) (RunResult, error) {
	res, err := conv.client.RunWithHistory(ctx, prompt, conv.tk, conv.Messages)
	if err != nil {
		return res, err
	}
	conv.Messages = res.Messages
	return res, nil
}

// Reset clears the conversation memory.
func (conv *Conversation) Reset() {
	conv.Messages = nil
}

// toolCallRecord builds the RunResult.ToolCalls entry. A ToolTiers call_tool
// call is recorded as the REAL tool with its inner arguments, the same name
// hooks and stream events see (the transcript keeps the wrapper).
func (c *Client) toolCallRecord(callID, name string, args map[string]any, result ToolResult) ToolCall {
	real, inner, _ := c.unwrapCall(name, args)
	return ToolCall{Name: real, Args: inner, Output: result.Output, IsError: result.IsError, Metadata: result.Metadata, Parts: result.Parts, callID: callID}
}

// callEvent / resultEvent build the stream's tool events, naming the real tool
// for a ToolTiers call_tool call (Via = "call_tool").
func (c *Client) callEvent(id, name string, args map[string]any) StreamEvent {
	real, inner, wrapped := c.unwrapCall(name, args)
	ev := StreamEvent{Type: "tool_call", ID: id, Name: real, Args: inner}
	if wrapped {
		ev.Via = "call_tool"
	}
	return ev
}

func (c *Client) resultEvent(id, name string, args map[string]any, result ToolResult) StreamEvent {
	real, _, wrapped := c.unwrapCall(name, args)
	ev := StreamEvent{Type: "tool_result", ID: id, Name: real, Output: result.Output, IsError: result.IsError, Metadata: result.Metadata}
	if wrapped {
		ev.Via = "call_tool"
	}
	return ev
}

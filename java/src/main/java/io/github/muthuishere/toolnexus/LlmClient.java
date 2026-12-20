package io.github.muthuishere.toolnexus;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Unified LLM client — the host loop. Give it a base URL + a style
 * ({@code "openai" | "anthropic"}) and it runs the tool-calling agent loop against
 * a {@link Toolkit}. Mirrors the JS reference ({@code js/src/client.ts}).
 */
public final class LlmClient {
    /**
     * Shared default LLM transport. {@code executor(Runnable::run)} completes the response
     * future on the client's selector thread instead of hopping to the default cached pool:
     * {@link #llmSend} blocks in {@code send()} and every body handler used here only buffers
     * or enqueues, so nothing user-supplied ever runs on that thread. It removes one thread
     * hand-off per LLM round-trip (~0.15 ms on loopback). A host that supplies
     * {@code opts.httpClient} keeps its own client unchanged.
     *
     * <p>Built lazily (holder idiom): constructing a JDK {@code HttpClient} initialises the default
     * {@code SSLContext} — ~100 ms of class loading on a cold JVM — which a client that never sends
     * (or always sends through {@code opts.httpClient}) should not pay at {@code create()}.
     */
    private static final class DefaultHttp {
        static final HttpClient CLIENT = HttpClient.newBuilder().executor(Runnable::run).build();
    }

    /**
     * The default retryable set: {@code 429} plus the 5xx worth another try — and
     * {@code 529 Overloaded}, which TypeSafe documents as "retry with backoff" and which an
     * enumeration made terminal on the first attempt.
     *
     * <p>It is an ENUMERATION on purpose. "Any 5xx" would sweep in permanently-broken statuses
     * ({@code 501 Not Implemented}, {@code 505 HTTP Version Not Supported}) and change the retry
     * behaviour of every existing host without asking. A backend with its own transient status —
     * a Cloudflare origin answering {@code 520}–{@code 527}, say — opts in declaratively through
     * {@link Options#retryableStatuses}, which ADDS to this set and cannot remove from it.
     *
     * <p>Shared with §8B's classifier, which adds {@code 408} to it rather than inventing a
     * second policy.
     */
    private static final Set<Integer> RETRYABLE = Set.of(429, 500, 502, 503, 504, 529);

    /**
     * Whether a status is retryable by default, optionally widened by a host's
     * {@code retryableStatuses}.
     *
     * <p>{@code extra} is ADDITIVE: it can only make more statuses retryable, never fewer, so a
     * host cannot accidentally drop {@code 429} and lose {@code Retry-After} handling with it. It
     * decides the DEFAULT classification only — {@code onError} still runs afterwards and has the
     * final say on every attempt, so {@code onError} returning {@link Tier#FAIL} overrides a
     * status the host itself listed here.
     */
    static boolean isRetryableStatus(int status, Collection<Integer> extra) {
        return RETRYABLE.contains(status) || (extra != null && extra.contains(status));
    }

    /** §8 Resilience. What to do with a failed LLM call. Mirrors JS {@code ErrorTier}. */
    public enum Tier { RETRY, FAIL }

    /**
     * §8 Resilience. Context passed to {@link Options#onError} for each failed LLM attempt.
     * Mirrors the JS {@code ErrorInfo}.
     *
     * @param error      the thrown network/transport error, or {@code null} when the failure was a
     *                   non-ok HTTP response
     * @param status     the HTTP status on a non-ok response, or {@code 0} on a transport throw
     * @param attempt    zero-based attempt index (0 = first try)
     * @param retryable  whether {@code status}/the error is in the default retryable set
     *                   ({@code 429}/{@code 500}/{@code 502}/{@code 503}/{@code 504}/{@code 529}
     *                   /network, plus any {@code retryableStatuses})
     */
    public record ErrorInfo(Throwable error, int status, int attempt, boolean retryable) {}

    /** SPEC 8E: what {@link Options#verify} receives. */
    public record VerifyInput(String text, List<Object> messages, int turn) {}
    /** SPEC 8E: what {@link Options#verify} returns. */
    public record VerifyResult(boolean ok, String output) {}
    /** SPEC 8E: {@link RunResult#verify} - present iff verify was configured. */
    public record VerifyReport(boolean passed, int retries, String output) {}

    public static final class Options implements Cloneable {
        public String baseUrl;
        public String style; // "openai" | "anthropic"
        public String model;
        /** The API key. When null, it is read from {@link #apiKeyEnv}, else from the ONE env var
         * that belongs to the {@code baseUrl} host: {@code https://api.openai.com} →
         * {@code OPENAI_API_KEY}, {@code https://api.anthropic.com} → {@code ANTHROPIC_API_KEY},
         * {@code https://openrouter.ai} (and subdomains) → {@code OPENROUTER_API_KEY}. Any other
         * host, or plain http, needs {@code apiKey} or {@code apiKeyEnv} — a key is never sent to
         * a host it does not belong to (SPEC §4C). Never printed. */
        public String apiKey;
        /** The NAME of the env var to read the key from (never the value) when {@code apiKey} is
         * null — for a host not in the table above. */
        public String apiKeyEnv;
        public Map<String, String> headers;
        public String systemPrompt;
        public Integer maxTurns;       // default 10
        /** SPEC 8E verify-and-retry: runs when the model finishes WITHOUT tool calls. {@code ok=false}
         * appends {@code output} as one user message and continues (a throw counts as
         * {@code ok=false} with the error text). Null (default) => unchanged. */
        public Function<VerifyInput, VerifyResult> verify;
        /** Verify retries before the run stops {@code incomplete}/{@code "verify"}. Default 3. */
        public Integer maxVerifyRetries;
        /** SPEC §8 "Stop-reason recovery" (default false): answer a malformed tool call with a
         * corrective message (once), a truncated reply (length/max_tokens) with a continue message
         * (up to 3 times, text joined) and an empty answer with a nudge (once). Off ⇒ unchanged. */
        public boolean stopRecovery;
        /** Cap on concurrency-safe tool calls of one response running at once (SPEC §8 "Tool
         * scheduling"). null ⇒ env {@code TOOLNEXUS_MAX_TOOL_CONCURRENCY} when a positive
         * integer, else 10. Unsafe calls (anything not read-only) always run alone. */
        public Integer maxToolConcurrency;
        public Hooks hooks;            // optional lifecycle middleware; null = no hooks
        /** Retries on transient LLM errors (429/500/502/503/504/529 + network). Default 2.
         * Widen the status set with {@link #retryableStatuses}. */
        public Integer retries;        // default 2
        /** Base backoff in ms (exponential + jitter). Default 500. */
        public Integer retryBaseMs;    // default 500
        /** Extra HTTP statuses to treat as retryable, ADDED to the default set
         * ({@code 429}/{@code 500}/{@code 502}/{@code 503}/{@code 504}/{@code 529}). It can only
         * widen: a host cannot remove {@code 429} and lose {@code Retry-After} handling with it.
         * This sets the DEFAULT classification; {@link #onError} still runs per attempt and has
         * the final say, so an {@code onError} returning {@link Tier#FAIL} overrides a status
         * listed here. Example: a Cloudflare-fronted origin that answers {@code 520}–{@code 527}.
         * Null ⇒ the defaults alone. {@code Retry-After} handling is untouched. */
        public List<Integer> retryableStatuses; // optional; null = defaults only
        /** Whole-run deadline in ms; aborts the run (and its in-flight request) when exceeded. */
        public Long timeoutMs;         // optional; null = no deadline
        /** Conversation provider for {@link LlmClient#ask}. Default: in-memory (process lifetime).
         * Supply a file/db store to persist conversations across processes. */
        public ConversationStore store; // optional; null = in-memory default
        /** Observability sink — receives semantic {@link MetricEvent}s as the loop runs (§8
         * Observability). Forward to statsd/logs/OTel/anything. No cost when unset. The same
         * events also feed the built-in Prometheus registry ({@link LlmClient#metrics()}). */
        public Consumer<MetricEvent> onMetric; // optional; null = no sink
        /** §10 Suspension resolver. When a tool returns Pending ({@code metadata.pending}), the
         * client calls {@code waitFor(request)} to obtain an {@link Answer}, then re-executes the
         * SAME tool once with {@code Context.answer} set. Signature is data -> data; its interior is
         * unconstrained (open a browser + poll, message a channel + poll, forward over A2A). Runs
         * synchronously on the calling thread (same rule as hooks). Without it, a suspended run does
         * NOT hang: {@link #run} returns {@code status="pending"} + the {@code pending} request so a
         * durable host can resolve it out-of-band and resume by calling {@code run} again later. */
        public Function<Request, Answer> waitFor; // optional; null = durable/halt posture
        /** {@link #waitFor} that also receives the turn's {@link CancelToken}, so a pending ask can
         * stop when the turn is cancelled (SPEC §4C). The token is the one passed to
         * {@code run}/{@code ask}, or a never-cancelled one when the run has none; a cancel also
         * interrupts the thread running it. Wins over {@code waitFor} when both are set. */
        public java.util.function.BiFunction<Request, CancelToken, Answer> waitForCtx; // optional
        /** Ask the provider to cache the stable request prefix (SPEC "Prompt caching"). Null ⇒
         * body byte-identical. Applied before {@link #requestParams} and {@link #bodyTransform}. */
        public PromptCache promptCache; // optional
        /** Send only core tool schemas up front plus a {@code tool_search} tool that loads the
         * rest on demand (SPEC "Tool tiers"). Null ⇒ every tool is sent, as before. */
        public ToolTiers toolTiers; // optional
        /** §8 Gap 1: extra top-level keys shallow-merged into EVERY LLM request body after the
         * client builds its own — a {@code requestParams} key WINS on collision (e.g. {@code max_tokens}
         * overrides the anthropic default 4096). The keys {@code messages}/{@code tools}/{@code stream}
         * are forbidden here (stripped + warned) — rewrite messages via {@link #bodyTransform}. Applied
         * on all four paths (run/stream × openai/anthropic). Null ⇒ body byte-identical. */
        public Map<String, Object> requestParams; // optional; null = no change
        /** §8 Gap 1: when non-null, receives the fully assembled request body (AFTER the
         * {@code requestParams} merge) just before marshal and returns the body to send — the escape
         * hatch for provider-specific rewriting (e.g. tool-role preprocessing) without a proxy.
         * Returning null ⇒ unchanged. Runs on every LLM call, all four paths. */
        public Function<Map<String, Object>, Map<String, Object>> bodyTransform; // optional; null = no transform
        /** §8 Gap 2: overrides the {@link HttpClient} used for LLM requests (retries included).
         * Null ⇒ the shared default client. Scope is the LLM path only; MCP transports use their own
         * clients. */
        public HttpClient httpClient; // optional; null = default
        /** §8 Resilience: classify each LLM-call failure into {@link Tier#RETRY} or {@link Tier#FAIL}.
         * Null ⇒ the default classifier ({@code retryable ? RETRY : FAIL}) — byte-identical to today.
         * A {@code RETRY} is always bounded by {@link #retries} (the classifier cannot loop unbounded);
         * a {@code FAIL} surfaces the error immediately, skipping remaining retries. There is no
         * "suspend" tier — a failure is never a §10 {@code Pending}. Aborts (timeout/cancel) bypass it. */
        public Function<ErrorInfo, Tier> onError; // optional; null = default classifier
        /** SPEC §7F.1: on a context-overflow provider error, compact via this hook (the
         * {@code beforeLLM} signature, typically a {@code Compaction.compactor} with a tighter
         * budget) and re-send the same turn, guarded by the rapid-refill breaker. Null ⇒ an
         * overflow surfaces as {@link ProviderException}, byte-identical to before. */
        public Function<BeforeLLMEvent, LLMOverride> compactOnOverflow;
        /** §8 Resilience: opt-in model fallback chain on overload. When a model call's retry
         * budget is exhausted and the final status is 503 or 529, the same request is re-sent
         * with the next model here (fresh budget). Empty/absent = unchanged behaviour. Disabled
         * at runtime by env {@code TOOLNEXUS_DISABLE_MODEL_FALLBACK=1|true}. */
        public List<String> fallbackModels; // optional; null/empty = no fallback
        /** §1B: reject a content part larger than this many <b>decoded</b> bytes (not the base64
         * string, which is +33%) at request assembly. Null ⇒ unlimited. The edge constructors
         * enforce the same limit process-wide via {@link ContentPart#setMaxPartBytes(long)};
         * this catches parts that never passed an edge constructor (an MCP server's, say). */
        public Long maxPartBytes;      // optional; null = unlimited
        /** §8A: override the provenance-based handling of a part the provider style cannot
         * represent. {@code "error"} ⇒ always a typed error at assembly, before any HTTP call;
         * {@code "text"} ⇒ always a text placeholder naming the type and mime type, warned once.
         * Null (the default) ⇒ by provenance: a part the CALLER attached errors, a part derived
         * from a tool/MCP result degrades to a placeholder (failing a run because a server
         * volunteered an audio clip would be a regression). A part is NEVER dropped silently. */
        public String onUnsupportedPart; // optional; null = by provenance

        /** SPEC 8D.1: a harness layered over this client (see {@link Harness}): its tools are added to the
         * toolkit each run, its prompt is applied to {@link #systemPrompt}, its hooks chain after
         * {@link #hooks}. Null (default) ⇒ byte-identical to a client without the seam. */
        public Harness harness; // optional
        /** SPEC 8D.1: the harnesses' {@link ClientOverrides#onRejected}, merged by {@link Harnesses#apply}. */
        java.util.function.Function<RejectedEvent, LLMOverride> onRejected;
        /** SPEC 8D.1: a registered harness name, resolved at {@link LlmClient#create} (an unknown name
         * throws {@link UnknownHarnessException}, naming it). Ignored when {@link #harness} is set. */
        public String harnessName; // optional
        /** Style-specific config handed to the factory of {@link #harnessName}. */
        public Object harnessConfig; // optional

        /** A shallow copy (the fields are shared; the object is not). */
        public Options copy() {
            try {
                return (Options) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }

        public Options harness(Harness v) { this.harness = v; return this; }
        public Options harnessName(String v) { this.harnessName = v; return this; }
        public Options harnessConfig(Object v) { this.harnessConfig = v; return this; }
        public Options baseUrl(String v) { this.baseUrl = v; return this; }
        public Options style(String v) { this.style = v; return this; }
        public Options model(String v) { this.model = v; return this; }
        public Options apiKey(String v) { this.apiKey = v; return this; }
        public Options apiKeyEnv(String v) { this.apiKeyEnv = v; return this; }
        public Options waitForCtx(java.util.function.BiFunction<Request, CancelToken, Answer> v) { this.waitForCtx = v; return this; }
        public Options promptCache(PromptCache v) { this.promptCache = v; return this; }
        public Options toolTiers(ToolTiers v) { this.toolTiers = v; return this; }
        public Options headers(Map<String, String> v) { this.headers = v; return this; }
        public Options systemPrompt(String v) { this.systemPrompt = v; return this; }
        public Options maxTurns(int v) { this.maxTurns = v; return this; }
        public Options verify(Function<VerifyInput, VerifyResult> v) { this.verify = v; return this; }
        public Options maxVerifyRetries(int v) { this.maxVerifyRetries = v; return this; }
        public Options stopRecovery(boolean v) { this.stopRecovery = v; return this; }
        public Options maxToolConcurrency(int v) { this.maxToolConcurrency = v; return this; }
        public Options hooks(Hooks v) { this.hooks = v; return this; }
        public Options retries(int v) { this.retries = v; return this; }
        public Options retryBaseMs(int v) { this.retryBaseMs = v; return this; }
        public Options retryableStatuses(List<Integer> v) { this.retryableStatuses = v; return this; }
        public Options timeoutMs(long v) { this.timeoutMs = v; return this; }
        public Options store(ConversationStore v) { this.store = v; return this; }
        public Options onMetric(Consumer<MetricEvent> v) { this.onMetric = v; return this; }
        public Options waitFor(Function<Request, Answer> v) { this.waitFor = v; return this; }
        public Options requestParams(Map<String, Object> v) { this.requestParams = v; return this; }
        public Options bodyTransform(Function<Map<String, Object>, Map<String, Object>> v) { this.bodyTransform = v; return this; }
        public Options httpClient(HttpClient v) { this.httpClient = v; return this; }
        public Options onError(Function<ErrorInfo, Tier> v) { this.onError = v; return this; }
        public Options compactOnOverflow(Function<BeforeLLMEvent, LLMOverride> v) { this.compactOnOverflow = v; return this; }
        public Options fallbackModels(List<String> v) { this.fallbackModels = v; return this; }
        public Options maxPartBytes(long v) { this.maxPartBytes = v; return this; }
        public Options onUnsupportedPart(String v) { this.onUnsupportedPart = v; return this; }
    }

    // ------------------------------------------------------------------
    // Observability (§8) — semantic metric events + a zero-dependency
    // Prometheus registry fed by the same events. Mirrors the JS `MetricEvent`
    // union / `MetricsRegistry` (js/src/client.ts). Field names use idiomatic
    // Java camelCase (promptTokens/isError/toolCalls) — NOT byte-identical to
    // the JS event object; only the `metrics()` Prometheus TEXT is byte-identical.
    // ------------------------------------------------------------------

    /**
     * Semantic observability events (§8). NOT counter/histogram primitives — readable records the
     * host can forward anywhere. The same events also feed the built-in Prometheus registry
     * ({@link #metrics()}). Modeled as a sealed interface (the type is the discriminator; the
     * {@link #event()} string mirrors the JS {@code event} field for convenience).
     */
    public sealed interface MetricEvent permits MetricEvent.Llm, MetricEvent.Tool, MetricEvent.Run,
            MetricEvent.ClassifierEvaluate, MetricEvent.ClassifierWarning {
        /** The event kind: {@code "llm"}, {@code "tool"}, {@code "run"},
         * {@code "classifier.evaluate"} or {@code "classifier.warning"}. */
        String event();

        /** One LLM round trip. */
        record Llm(String model, String status, long ms, long promptTokens, long completionTokens,
                   long cacheReadTokens, long cacheWriteTokens, double cacheHitShare) implements MetricEvent {
            /** Cache fields but no share (0.0; the loop sites pass the computed share). */
            public Llm(String model, String status, long ms, long promptTokens, long completionTokens,
                       long cacheReadTokens, long cacheWriteTokens) {
                this(model, status, ms, promptTokens, completionTokens, cacheReadTokens, cacheWriteTokens, 0.0);
            }
            /** Without cache data (both cache fields 0). */
            public Llm(String model, String status, long ms, long promptTokens, long completionTokens) {
                this(model, status, ms, promptTokens, completionTokens, 0, 0);
            }
            // cacheHitShare (SPEC 8E): cacheRead / total input in 0..1, 0 when no cache data. Total input
            // = promptTokens + cacheRead + cacheWrite for anthropic, = promptTokens for openai.
            // cacheReadTokens / cacheWriteTokens: per-call prompt-cache tokens, 0 when the provider
            // reports none. promptTokens stays as the provider reports it: anthropic EXCLUDES cache
            // tokens (context = prompt + cacheRead + cacheWrite), openai INCLUDES the cached part in
            // promptTokens (do not add cacheReadTokens again).
            @Override public String event() { return "llm"; }
        }

        /** SPEC 8E cache-hit share of one call: 0..1, 0 when there is no cache data. */
        static double cacheShare(String style, long promptTokens, long cacheRead, long cacheWrite) {
            long total = "anthropic".equals(style) ? promptTokens + cacheRead + cacheWrite : promptTokens;
            if (cacheRead <= 0 || total <= 0) return 0.0;
            return Math.min(1.0, (double) cacheRead / (double) total);
        }

        /** One tool call. {@code pending} marks a §10 suspension (never counted as an error). */
        record Tool(String tool, String source, boolean isError, long ms, boolean pending) implements MetricEvent {
            /** Convenience: a non-pending tool event. */
            Tool(String tool, String source, boolean isError, long ms) {
                this(tool, source, isError, ms, false);
            }
            @Override public String event() { return "tool"; }
        }

        /** One completed {@code run}/{@code ask}. {@code error} is null on success. */
        record Run(String model, int turns, int toolCalls, long totalTokens, long ms, String error)
                implements MetricEvent {
            @Override public String event() { return "run"; }
        }

        /** §8B: one {@link Classifier#evaluate} call. {@code status} is {@code "ok"} or
         * {@code "error"}; {@code error} is null on success. {@code questions} is the count asked,
         * {@code questionsHash} the sha256 hex of {@link Classifier#canonicalRequest} (empty when
         * the questions could not be encoded), {@code cached} marks an answer served from
         * {@link Classifier.Options#cache} with no request sent (L1). NOT folded into the Prometheus
         * registry, so {@link LlmClient#metrics()} text stays byte-identical. */
        record ClassifierEvaluate(String model, String status, long ms,
                                  long promptTokens, long completionTokens, String error,
                                  int questions, String questionsHash, boolean cached)
                implements MetricEvent {
            /** The pre-L1 shape: no question count, no hash, not cached. */
            public ClassifierEvaluate(String model, String status, long ms,
                                      long promptTokens, long completionTokens, String error) {
                this(model, status, ms, promptTokens, completionTokens, error, 0, "", false);
            }
            @Override public String event() { return "classifier.evaluate"; }
        }

        /** §8B: a degenerate-criteria warning, naming the question KEY. Emitted once per key per
         * classifier; the request goes out byte-unchanged (detection, never repair). The advisory
         * text is {@code warning}, NOT an {@code error}: this event is not a failure, and no
         * consumer counting failures may count it as one. */
        record ClassifierWarning(String question, String warning) implements MetricEvent {
            @Override public String event() { return "classifier.warning"; }
        }
    }

    // ------------------------------------------------------------------
    // Conversation memory (§8 "Conversation memory") — where ask() remembers
    // transcripts. Mirrors the JS `ConversationStore` / `InMemoryConversationStore`
    // (js/src/client.ts). Shaped like the A2A TaskStore for consistency: an
    // interface + an in-memory default, keyed by a string id, nullable get().
    // ------------------------------------------------------------------

    /**
     * Where {@link #ask} conversations are remembered — two methods. Ship the in-memory
     * default; implement this for a file/db/redis provider to persist across processes.
     */
    public interface ConversationStore {
        /** Return the stored transcript for {@code id}, or {@code null} if none. */
        List<Object> get(String id);

        /** Persist the (updated) transcript for {@code id}. */
        void save(String id, List<Object> messages);
    }

    /**
     * A {@link ConversationStore} that can enumerate its conversations — what
     * {@link TranscriptSearch#transcriptSearchTool} requires (SPEC §7E). Both shipped stores
     * implement it.
     */
    public interface ListableConversationStore extends ConversationStore {
        /** Every stored conversation, newest first (ties by id ascending). */
        List<ConversationInfo> list();
    }

    /** Default conversation provider — keeps transcripts in memory for the client's lifetime. */
    public static final class InMemoryConversationStore implements ListableConversationStore {
        private final Map<String, List<Object>> map = new ConcurrentHashMap<>();
        private final Map<String, java.time.Instant> updated = new ConcurrentHashMap<>();

        @Override
        public List<Object> get(String id) {
            List<Object> m = map.get(id);
            return m != null ? new ArrayList<>(m) : null;
        }

        @Override
        public synchronized void save(String id, List<Object> messages) {
            map.put(id, new ArrayList<>(messages));
            updated.put(id, java.time.Instant.now());
        }

        /** Every stored conversation, newest first (ties by id ascending). */
        @Override
        public synchronized List<ConversationInfo> list() {
            List<ConversationInfo> out = new ArrayList<>();
            for (Map.Entry<String, java.time.Instant> e : updated.entrySet()) {
                out.add(new ConversationInfo(e.getKey(), e.getValue()));
            }
            out.sort(ConversationInfo.NEWEST_FIRST);
            return out;
        }

        /** Remove {@code id}; succeeds when it is absent. */
        public synchronized void delete(String id) {
            map.remove(id);
            updated.remove(id);
        }
    }

    /** One entry of a store's {@code list()}: the conversation id and when it was last saved. */
    public record ConversationInfo(String id, java.time.Instant updatedAt) {
        /** Newest first, ties by id ascending (§8 Conversation memory). */
        public static final java.util.Comparator<ConversationInfo> NEWEST_FIRST =
                java.util.Comparator.comparing(ConversationInfo::updatedAt).reversed()
                        .thenComparing(ConversationInfo::id);
    }

    /**
     * Durable {@link ConversationStore}: one file {@code <root>/<id>.json} per conversation holding
     * {@code {"version":1,"messages":[...]}}. Saves go through a temp file in {@code root} (0600 where
     * POSIX), fsync, then an atomic rename, so a reader sees the old or the new transcript, never a
     * torn one (power-loss durability of the rename is best-effort: the parent dir is fsynced where the
     * OS allows). Same-id saves are serialized in-process; across processes the last rename wins.
     * Ids must match {@code ^[A-Za-z0-9._-]{1,128}$} and not be {@code .}/{@code ..}.
     */
    public static final class FileConversationStore implements ListableConversationStore {
        private static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
        private final java.nio.file.Path root;
        private final Sync sync;
        private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

        /**
         * Durability mode (SPEC §8). Every mode keeps temp-then-rename; they differ only in what
         * survives power loss. {@code FULL} (default): {@code FileChannel.force} (on macOS the JDK
         * issues {@code F_FULLFSYNC}) then a best-effort directory fsync. {@code FSYNC}: the same
         * file flush, no directory fsync (the JDK exposes no plainer flush). {@code NONE}: no flush.
         */
        public enum Sync {
            FULL, FSYNC, NONE;

            /** Parses {@code full|fsync|none}; anything else is an {@link IllegalArgumentException}. */
            public static Sync of(String mode) {
                if (mode != null) {
                    switch (mode) {
                        case "full": return FULL;
                        case "fsync": return FSYNC;
                        case "none": return NONE;
                        default: break;
                    }
                }
                throw new IllegalArgumentException("FileConversationStore: unknown sync mode " + mode);
            }
        }

        /** @param root required, non-empty; created (0700 where POSIX) on first save. */
        public FileConversationStore(java.nio.file.Path root) {
            this(root, Sync.FULL);
        }

        /** @param sync durability mode; null means {@link Sync#FULL}. */
        public FileConversationStore(java.nio.file.Path root, Sync sync) {
            if (root == null || root.toString().isEmpty()) {
                throw new IllegalArgumentException("FileConversationStore: root is required");
            }
            this.root = root;
            this.sync = sync == null ? Sync.FULL : sync;
        }

        /** @param sync {@code "full"|"fsync"|"none"}; anything else throws. */
        public FileConversationStore(java.nio.file.Path root, String sync) {
            this(root, Sync.of(sync));
        }

        /** @param root required, non-empty directory path. */
        public FileConversationStore(String root) {
            this(root == null || root.isEmpty() ? null : java.nio.file.Path.of(root));
        }

        public java.nio.file.Path root() {
            return root;
        }

        private static String checkId(String id) {
            if (id == null || !ID.matcher(id).matches() || id.equals(".") || id.equals("..")) {
                throw new IllegalArgumentException("FileConversationStore: invalid conversation id: " + id);
            }
            return id;
        }

        private java.nio.file.Path fileOf(String id) {
            return root.resolve(checkId(id) + ".json");
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<Object> get(String id) {
            java.nio.file.Path f = fileOf(id);
            String text;
            try {
                text = java.nio.file.Files.readString(f, StandardCharsets.UTF_8);
            } catch (java.nio.file.NoSuchFileException e) {
                return null;
            } catch (IOException e) {
                throw new RuntimeException("FileConversationStore: cannot read " + f + ": " + e.getMessage(), e);
            }
            Object parsed;
            try {
                parsed = Json.MAPPER.readValue(text, Object.class);
            } catch (Exception e) {
                throw new RuntimeException("FileConversationStore: corrupt conversation file " + f, e);
            }
            if (!(parsed instanceof Map<?, ?> body)) {
                throw new RuntimeException("FileConversationStore: corrupt conversation file " + f);
            }
            Object version = body.get("version");
            if (!(version instanceof Number n) || n.doubleValue() != 1.0) {
                throw new RuntimeException("FileConversationStore: unsupported version " + version + " in " + f);
            }
            if (!(body.get("messages") instanceof List<?> messages)) {
                throw new RuntimeException("FileConversationStore: corrupt conversation file " + f);
            }
            return new ArrayList<>((List<Object>) messages);
        }

        @Override
        public void save(String id, List<Object> messages) {
            java.nio.file.Path target = fileOf(id);
            Object lock = locks.computeIfAbsent(id, k -> new Object());
            synchronized (lock) {
                java.nio.file.Path tmp = null;
                try {
                    createRoot();
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("version", 1);
                    body.put("messages", messages == null ? List.of() : messages);
                    byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
                    String rnd = Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong());
                    tmp = root.resolve("." + id + "." + rnd + ".tmp");
                    if (posix()) {
                        java.nio.file.Files.createFile(tmp, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                    } else {
                        java.nio.file.Files.createFile(tmp);
                    }
                    try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(tmp,
                            java.nio.file.StandardOpenOption.WRITE)) {
                        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
                        while (buf.hasRemaining()) ch.write(buf);
                        if (sync != Sync.NONE) ch.force(true);
                    }
                    java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    tmp = null;
                    if (sync == Sync.FULL) fsyncDir();
                } catch (IOException e) {
                    throw new RuntimeException("FileConversationStore: cannot save " + target + ": " + e.getMessage(), e);
                } finally {
                    if (tmp != null) {
                        try {
                            java.nio.file.Files.deleteIfExists(tmp);
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }

        /** Every {@code <id>.json} with a valid id, newest mtime first (ties by id). Bodies are not parsed. */
        @Override
        public List<ConversationInfo> list() {
            List<ConversationInfo> out = new ArrayList<>();
            if (!java.nio.file.Files.isDirectory(root)) return out;
            try (java.nio.file.DirectoryStream<java.nio.file.Path> ds = java.nio.file.Files.newDirectoryStream(root, "*.json")) {
                for (java.nio.file.Path f : ds) {
                    String name = f.getFileName().toString();
                    String id = name.substring(0, name.length() - ".json".length());
                    if (!ID.matcher(id).matches() || id.equals(".") || id.equals("..")) continue;
                    if (!java.nio.file.Files.isRegularFile(f)) continue;
                    try {
                        out.add(new ConversationInfo(id, java.nio.file.Files.getLastModifiedTime(f).toInstant()));
                    } catch (java.nio.file.NoSuchFileException gone) {
                        // deleted while listing
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("FileConversationStore: cannot list " + root + ": " + e.getMessage(), e);
            }
            out.sort(ConversationInfo.NEWEST_FIRST);
            return out;
        }

        /** Remove {@code id}'s file; succeeds when it is absent. */
        public void delete(String id) {
            java.nio.file.Path f = fileOf(id);
            Object lock = locks.computeIfAbsent(id, k -> new Object());
            synchronized (lock) {
                try {
                    java.nio.file.Files.deleteIfExists(f);
                } catch (IOException e) {
                    throw new RuntimeException("FileConversationStore: cannot delete " + f + ": " + e.getMessage(), e);
                }
            }
        }

        private boolean posix() {
            return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
        }

        private void createRoot() throws IOException {
            if (java.nio.file.Files.isDirectory(root)) return;
            if (posix()) {
                java.nio.file.Files.createDirectories(root, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            } else {
                java.nio.file.Files.createDirectories(root);
            }
        }

        private void fsyncDir() {
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(root,
                    java.nio.file.StandardOpenOption.READ)) {
                ch.force(true);
            } catch (Exception ignored) {
                // best-effort: not every OS lets a directory be opened/fsynced
            }
        }
    }

    /** Thrown when a run exceeds {@link Options#timeoutMs} (or its in-flight request times out). */
    public static final class TimeoutException extends RuntimeException {
        public TimeoutException(String message) { super(message); }
    }

    // ---- what we hand back when the provider fails (ADR 0027) -------------

    /** The token an account identifier is replaced with in any error text that leaves this library. */
    public static final String REDACTED = "\u00ABredacted\u00BB";

    /** Account identifiers a provider routinely echoes into its own 4xx body. */
    private static final java.util.List<String> ACCOUNT_KEYS =
            java.util.List.of("user_id", "account_id", "org_id", "organization");

    /** The cap on a provider body carried out of this library. A CAP IS NOT REDACTION — the
     * leaking OpenRouter body is 96 bytes, well inside it — so the two policies are separate. */
    static final int ERROR_BODY_CAP = 200;

    /**
     * The ONE error-body policy, shared by the §8 client path and the §8B classifier path so
     * there is not one rule in each. Three independent steps, in order:
     * <ol>
     *   <li>a {@code 401}/{@code 403} body is BLANKED — a gateway happily reflects the
     *       Authorization header it rejected into its own error text;</li>
     *   <li>account identifiers ({@code user_id}, {@code account_id}, {@code org_id},
     *       {@code organization}) are replaced with {@link #REDACTED};</li>
     *   <li>the remainder is capped at {@link #ERROR_BODY_CAP} characters.</li>
     * </ol>
     */
    static String redactErrorBody(int status, String body) {
        if (status == 401 || status == 403 || body == null) return "";
        String out = body.strip();
        if (out.isEmpty()) return "";
        for (String key : ACCOUNT_KEYS) {
            // JSON shape: "key" : "value" | 123 | null — the VALUE goes, the key stays, so a
            // reader can still see WHICH identifier was withheld.
            out = out.replaceAll("(?i)(\"" + key + "\"\\s*:\\s*)(\"[^\"]*\"|-?[0-9.]+|null)",
                    "$1\"" + REDACTED + "\"");
            // Bare `key=value` / `key: value` shapes (some gateways answer text/plain).
            out = out.replaceAll("(?i)\\b(" + key + "\\s*[=:]\\s*)([^\\s,;}\"]+)", "$1" + REDACTED);
        }
        return out;
    }

    /**
     * {@link #redactErrorBody} plus the {@link #ERROR_BODY_CAP} cap. The cap is a MESSAGE policy
     * only: a host that opted into the typed error asked for the whole (redacted) body, so
     * {@link ProviderException#body} is never truncated.
     */
    static String safeErrorBody(int status, String body) {
        String out = redactErrorBody(status, body);
        if (out.length() > ERROR_BODY_CAP) out = out.substring(0, ERROR_BODY_CAP) + "\u2026";
        return out;
    }

    /**
     * A non-2xx from the model provider, as DATA rather than a parsed message: the {@code status},
     * the {@code body} (already through {@link #safeErrorBody}) and the raw {@code Retry-After}
     * header when the provider sent one. A host that wants to branch on 402-vs-429 no longer has
     * to regex {@code getMessage()}.
     */
    public static final class ProviderException extends RuntimeException {
        /** The HTTP status the provider answered with. */
        public final int status;
        /** The provider's body, blanked on 401/403 and with account identifiers redacted.
         * NOT capped — the cap is a message policy (A5); this is the whole thing. */
        public final String body;
        /** The raw {@code Retry-After} header value, or null. */
        public final String retryAfter;

        ProviderException(int status, String body, String message, String retryAfter) {
            super(message);
            this.status = status;
            this.body = body == null ? "" : body;
            this.retryAfter = retryAfter;
        }
    }

    /**
     * SPEC §7F.1: true iff {@code status} is 400 or 413 AND the lowercased body carries one of the
     * pinned context-overflow markers (OpenAI, Anthropic, OpenAI-compatible gateways).
     */
    public static boolean isContextOverflow(int status, String body) {
        if (status != 400 && status != 413) return false;
        String b = body == null ? "" : body.toLowerCase(java.util.Locale.ROOT);
        for (String m : OVERFLOW_MARKERS) if (b.contains(m)) return true;
        return false;
    }

    private static final List<String> OVERFLOW_MARKERS = List.of(
            "context_length_exceeded", "maximum context length", "prompt is too long",
            "prompt_too_long", "request_too_large", "context window");

    /**
     * SPEC §7F.1: reactive compaction gave up — the hook made no progress, or three compactions
     * in a rapid chain each overflowed again within fewer than two successful LLM calls.
     */
    public static final class ContextOverflowError extends RuntimeException {
        /** Reactive compactions in the chain that failed (3 from the breaker). */
        public final int compactions;
        /** Status of the last provider error. */
        public final int status;
        /** Redacted body of the last provider error. */
        public final String body;

        ContextOverflowError(int compactions, int status, String body) {
            super("context overflow: " + compactions + " reactive compaction(s) did not make the prompt fit");
            this.compactions = compactions;
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    /** Per-run breaker state for reactive compaction (SPEC §7F.1). */
    private final class Overflow {
        int okSince;
        int streak;
        boolean retrying;
        String model;

        /** The compacted transcript to re-send the same turn with; rethrows {@code e} otherwise. */
        List<Object> react(RuntimeException e, List<Object> messages, List<Map<String, Object>> tools,
                           String turnModel, int turn) {
            if (opts.compactOnOverflow == null || !(e instanceof ProviderException pe)
                    || !isContextOverflow(pe.status, pe.body)) throw e;
            if (!(streak > 0 && okSince < 2)) streak = 0;
            if (streak == 3) throw new ContextOverflowError(3, pe.status, pe.body);
            LLMOverride ov = opts.compactOnOverflow.apply(new BeforeLLMEvent(messages, tools, turnModel, turn));
            if (ov == null || ov.messages() == null || ov.messages().size() >= messages.size()) {
                throw new ContextOverflowError(streak, pe.status, pe.body);
            }
            streak++;
            okSince = 0;
            retrying = true;
            model = turnModel;
            return new ArrayList<>(ov.messages());
        }
    }

    /**
     * SPEC 8D.1: offers a refused request to the harnesses' {@code onRejected}, at most once per turn and never
     * for a context overflow (that stays with {@code compactOnOverflow}). Non-null = retry the call with it.
     */
    private LLMOverride harnessRejected(RuntimeException e, boolean[] asked, List<Object> sent, int turn) {
        if (opts.onRejected == null || asked[0]) return null;
        if (!(e instanceof ProviderException pe) || isContextOverflow(pe.status, pe.body)) return null;
        asked[0] = true;
        LLMOverride ov = opts.onRejected.apply(new RejectedEvent(turn, pe.status, pe.body, sent));
        if (ov == null || (ov.messages() == null && ov.send() == null)) return null;
        return ov;
    }

    /** One call's usage from its raw response. */
    @SuppressWarnings("unchecked")
    private static Usage callUsage(Map<String, Object> data, String style) {
        Usage u = new Usage();
        addUsage(u, data == null ? null : (Map<String, Object>) data.get("usage"), style);
        return u;
    }

    /** One streamed call's usage: the run's sums minus their values before the call. */
    private static Usage streamUsage(Usage u, long p, long c, long cr, long cw) {
        Usage out = new Usage();
        out.promptTokens = u.promptTokens - p;
        out.completionTokens = u.completionTokens - c;
        out.cacheReadTokens = u.cacheReadTokens - cr;
        out.cacheWriteTokens = u.cacheWriteTokens - cw;
        out.totalTokens = out.promptTokens + out.completionTokens;
        return out;
    }

    /** Build a {@link ProviderException} from a response, applying {@link #safeErrorBody}. */
    private static ProviderException providerError(int status, String rawBody, String retryAfter) {
        // A5: the typed field carries the FULL redacted body; only the message is capped.
        String capped = safeErrorBody(status, rawBody);
        return new ProviderException(status, redactErrorBody(status, rawBody),
                "LLM " + status + (capped.isEmpty() ? "" : ": " + capped), retryAfter);
    }

    /**
     * §7D cancellation seam (Java row of the per-port contract table): a <b>cooperative cancel
     * token</b> backed by virtual-thread interruption. Pass one to
     * {@link #run(String, Toolkit, List, CancelToken)} / {@link #ask(String, Toolkit, String, CancelToken)}
     * and call {@link #cancel()} from any thread to abort the run.
     *
     * <p>The documented contract (SPEC §7D "Cancellation contract"):
     * <ul>
     *   <li><b>Minimum guarantee</b> — the run aborts <i>between attempts</i>: the token is checked
     *       before every LLM attempt and after every backoff sleep.</li>
     *   <li><b>Typical latency</b> — mid-request: the token interrupts the run's (virtual) thread,
     *       and the JDK {@link HttpClient#send} + backoff {@code Thread.sleep} are interruptible,
     *       so an in-flight LLM request aborts promptly.</li>
     *   <li><b>Observable outcome</b> — the run throws {@link CancelledException}. A cancellation is
     *       never retried and bypasses {@link Options#onError} (an abort is not a failure to
     *       classify). Cancellation is classified by <i>token state</i>, so a genuine stray
     *       interrupt is still surfaced as an error, not a cancel.</li>
     * </ul>
     * Only abort <i>latency</i> differs from ports with transport-level abort (JS/Go/C#); the
     * observable outcome is identical.
     */
    public static final class CancelToken {
        private volatile boolean cancelled;
        private volatile Thread runner;

        /** Request cancellation: flips the token and interrupts the registered run thread. */
        public void cancel() {
            cancelled = true;
            Thread t = runner;
            if (t != null) t.interrupt();
        }

        public boolean isCancelled() { return cancelled; }

        /** Bind the run's thread so {@link #cancel()} can interrupt it (already-cancelled tokens
         * interrupt immediately, so a pre-cancelled token aborts at the first check). */
        void register(Thread t) {
            runner = t;
            if (cancelled) t.interrupt();
        }

        void unregister() { runner = null; }
    }

    /** Thrown when a run is aborted through a {@link CancelToken}. Never retried; bypasses
     * {@link Options#onError}. */
    public static final class CancelledException extends RuntimeException {
        public CancelledException(String message) { super(message); }
    }

    // ------------------------------------------------------------------
    // Hooks (lifecycle middleware) — see SPEC.md §8 "Hooks". Mirrors the JS
    // `Hooks` interface (js/src/client.ts). Each callback is optional: a null
    // field on the Hooks object = skip that callback. Where JS callbacks are
    // async, the Java equivalents run synchronously on the calling thread.
    // ------------------------------------------------------------------

    /** Event passed to {@link Hooks#beforeLLM}: the about-to-be-sent request. */
    public record BeforeLLMEvent(List<Object> messages, List<Map<String, Object>> tools,
                                 String model, int turn) {}

    /**
     * Return value of {@link Hooks#beforeLLM}: non-null fields replace the request's.
     * {@code model}, when non-empty, is transmitted for THIS turn only (request body and the
     * {@code afterLLM} event); null/empty ⇒ the configured model, verbatim (SPEC §8).
     */
    public record LLMOverride(List<Object> messages, List<Map<String, Object>> tools, String model, List<Object> send) {
        public LLMOverride(List<Object> messages, List<Map<String, Object>> tools, String model) { this(messages, tools, model, null); }
        public LLMOverride(List<Object> messages, List<Map<String, Object>> tools) { this(messages, tools, null, null); }

        /**
         * SPEC 8D.1: the messages sent for THIS call only. Unlike {@code messages}, which replaces the loop's
         * working messages (and so reaches the conversation store), {@code send} is never kept.
         */
        public static LLMOverride withSend(List<Object> send) { return new LLMOverride(null, null, null, send); }

        /** An override that only routes this turn to {@code model}. */
        public static LLMOverride withModel(String model) { return new LLMOverride(null, null, model); }
    }

    /** Event passed to {@link Hooks#afterLLM}: the raw provider response (carries usage). */
    public record AfterLLMEvent(Map<String, Object> response, String model, int turn, Usage usage) {
        public AfterLLMEvent(Map<String, Object> response, String model, int turn) { this(response, model, turn, new Usage()); }
    }

    /**
     * SPEC 8D.1: what {@link ClientOverrides#onRejected} is offered: a request the provider refused with a
     * status that is not a context overflow (e.g. 400 or 422). {@code messages} is what the refused request carried.
     */
    public record RejectedEvent(int turn, int status, String body, List<Object> messages) {}

    /** Event passed to {@link Hooks#beforeTool}: the call the model wants to make. */
    public record BeforeToolEvent(String name, Map<String, Object> args, String id, int turn, ToolHints hints,
                                  String parentId) {
        /** A top-level call (no parent). */
        public BeforeToolEvent(String name, Map<String, Object> args, String id, int turn, ToolHints hints) {
            this(name, args, id, turn, hints, "");
        }

        /** Without hints (unknown tool, or a host building the event by hand). */
        public BeforeToolEvent(String name, Map<String, Object> args, String id, int turn) {
            this(name, args, id, turn, null, "");
        }
    }

    /**
     * Event passed to {@link Hooks#afterRound} (SPEC §8, #192): fired after a round's tool results
     * ({@code isFinal=false}, text ""), or when the model answered with no tool call and a turn
     * remains ({@code isFinal=true}, text = the answer). {@code messages} is the working transcript.
     */
    public record AfterRoundEvent(int turn, boolean isFinal, String text, List<Object> messages) {}

    /** Return value of {@link Hooks#afterRound}: each non-empty string becomes a user message;
     *  a non-empty injection on a final round continues the loop. */
    public record RoundInjection(List<String> inject) {
        public static RoundInjection of(String... inject) { return new RoundInjection(List.of(inject)); }
    }

    /** Event passed to {@link Hooks#afterTool}: the call plus the result it produced. */
    public record AfterToolEvent(String name, Map<String, Object> args, ToolResult result,
                                 String id, int turn, String parentId) {
        /** A top-level call (no parent). */
        public AfterToolEvent(String name, Map<String, Object> args, ToolResult result, String id, int turn) {
            this(name, args, result, id, turn, "");
        }
    }

    /**
     * Return value of {@link Hooks#beforeTool} / {@link Hooks#afterTool}.
     * <ul>
     *   <li>{@code result} — non-null SHORT-CIRCUITS (beforeTool: deny/cache, the real
     *       tool never runs) or REPLACES the result (afterTool: redact/annotate).</li>
     *   <li>{@code args} — non-null rewrites the call's arguments (beforeTool only).</li>
     * </ul>
     */
    public record ToolOverride(Map<String, Object> args, ToolResult result) {
        public static ToolOverride withResult(ToolResult result) { return new ToolOverride(null, result); }
        public static ToolOverride withArgs(Map<String, Object> args) { return new ToolOverride(args, null); }
    }

    /**
     * Four optional callbacks around the agent loop. Build with the static factory
     * methods or set the public fields directly; any unset field is skipped.
     */
    public static final class Hooks {
        public Function<BeforeLLMEvent, LLMOverride> beforeLLM;   // may return null
        public Consumer<AfterLLMEvent> afterLLM;                  // observe only
        public Function<BeforeToolEvent, ToolOverride> beforeTool; // may return null
        public Function<AfterToolEvent, ToolOverride> afterTool;   // may return null
        /** §8 round boundary (#192): may return null; non-empty inject is appended as user messages. */
        public Function<AfterRoundEvent, RoundInjection> afterRound;

        public Hooks beforeLLM(Function<BeforeLLMEvent, LLMOverride> v) { this.beforeLLM = v; return this; }
        public Hooks afterLLM(Consumer<AfterLLMEvent> v) { this.afterLLM = v; return this; }
        public Hooks beforeTool(Function<BeforeToolEvent, ToolOverride> v) { this.beforeTool = v; return this; }
        public Hooks afterTool(Function<AfterToolEvent, ToolOverride> v) { this.afterTool = v; return this; }
        public Hooks afterRound(Function<AfterRoundEvent, RoundInjection> v) { this.afterRound = v; return this; }
    }

    /** Carries the (possibly rewritten) args and the final result of a {@link #runTool} call. */
    private record ToolRun(Map<String, Object> args, ToolResult result) {}

    /**
     * Run one tool through the beforeTool/afterTool hooks, mirroring JS {@code runTool}:
     * beforeTool may rewrite args or short-circuit with a result; otherwise the toolkit
     * executes; afterTool may replace the result.
     */
    private ToolRun runTool(Toolkit toolkit, String name, Map<String, Object> args, String id, int turn) {
        if (opts.toolTiers != null && "tool_search".equals(name)) {
            // Engine-internal and read-only: no beforeTool/afterTool (SPEC "Tool tiers").
            long t0 = System.currentTimeMillis();
            ToolResult r = ToolTiers.search(toolkit, args);
            emitTool(name, "builtin", r, t0);
            return new ToolRun(args, r);
        }
        // call_tool (tool tiers) is unwrapped HERE, so hooks, hints and permission gates see the
        // real tool. The returned args keep the wrapper shape (with any beforeTool rewrite
        // inside), so a §10 re-run unwraps the same way.
        Unwrapped u = unwrapCall(name, args);
        ToolRun run = runToolDirect(toolkit, u.name(), u.args(), id, turn);
        if (!u.wrapped()) return run;
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("name", u.name());
        wrapper.put("arguments", run.args());
        return new ToolRun(wrapper, run.result());
    }

    /** The RunResult entry for one executed call: a tool-tiers {@code call_tool} call is recorded
     * as the REAL tool with its inner (post-beforeTool) arguments, as hooks and stream events see
     * it; the transcript keeps the wrapper. */
    private ToolCall toolCallRecord(String name, ToolRun run, String callId) {
        Unwrapped u = unwrapCall(name, run.args());
        return new ToolCall(u.name(), u.args(), run.result().output(), run.result().isError(),
                run.result().metadata(), run.result().parts(), callId, run.result().partPaths());
    }

    /** {@code call_tool {name, arguments}} mapped to the real call ({@code wrapped=false} when tiers
     * are off or the name is not {@code call_tool}). */
    private record Unwrapped(String name, Map<String, Object> args, boolean wrapped) {}

    /** One call's safety; looks through {@code call_tool} to the tool it names. Unknown ⇒ unsafe. */
    private boolean callSafe(Toolkit toolkit, String name, Map<String, Object> args) {
        if (opts.toolTiers != null && "tool_search".equals(name)) return true;
        Unwrapped u = unwrapCall(name, args == null ? new LinkedHashMap<>() : args);
        Tool tool = toolkit == null ? null : toolkit.get(u.name());
        return ToolScheduler.isConcurrencySafe(tool, u.args());
    }

    private ToolScheduler newToolScheduler(Deadline deadline, ExecutorService executor) {
        return new ToolScheduler(ToolScheduler.resolveMaxToolConcurrency(opts.maxToolConcurrency),
                f -> awaitTools(new CompletableFuture<?>[] {f}, deadline, executor),
                () -> {
                    if (deadline.cancelled()) {
                        executor.shutdownNow();
                        throw new CancelledException("run cancelled");
                    }
                });
    }

    @SuppressWarnings("unchecked")
    private Unwrapped unwrapCall(String name, Map<String, Object> args) {
        if (opts.toolTiers == null || !"call_tool".equals(name)) return new Unwrapped(name, args, false);
        String real = args != null && args.get("name") instanceof String s ? s : "";
        Map<String, Object> inner = args != null && args.get("arguments") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new LinkedHashMap<>();
        return new Unwrapped(real, inner, true);
    }

    private ToolRun runToolDirect(Toolkit toolkit, String name, Map<String, Object> args, String id, int turn) {
        Hooks h = opts.hooks;
        Tool tool = toolkit.get(name);
        String source = tool != null ? tool.source() : "custom";
        ToolHints hints = tool != null ? tool.hints() : null;
        long t0 = System.currentTimeMillis();
        Map<String, Object> a = args;
        if (h != null && h.beforeTool != null) {
            ToolOverride ov = h.beforeTool.apply(new BeforeToolEvent(name, a, id, turn, hints));
            if (ov != null && ov.result() != null) {
                // short-circuit (deny/cache/dry-run, or a guard-raised suspension — path B); still a
                // tool call for metrics, but a suspension is classified pending, never an error.
                emitTool(name, source, ov.result(), t0);
                return new ToolRun(a, ov.result());
            }
            if (ov != null && ov.args() != null) a = ov.args();
        }
        ToolResult result = toolkit.execute(name, a, new ToolContext(null, null, null, id));
        // A suspension (§10) is not a real result: skip afterTool on it — the resolved result
        // (post-waitFor) still flows through afterTool in resolvePending — and never count it as
        // a tool error.
        if (h != null && h.afterTool != null && ToolResult.pendingOf(result) == null) {
            ToolOverride ov = h.afterTool.apply(new AfterToolEvent(name, a, result, id, turn));
            if (ov != null && ov.result() != null) result = ov.result();
        }
        emitTool(name, source, result, t0);
        return new ToolRun(a, result);
    }

    /** Emit the {@code tool} metric, classifying a §10 suspension as {@code pending} (isError:false), not a failure. */
    private void emitTool(String name, String source, ToolResult result, long t0) {
        Request req = ToolResult.pendingOf(result);
        emit(new MetricEvent.Tool(name, source, req != null ? false : result.isError(),
                System.currentTimeMillis() - t0, req != null));
    }

    /** Outcome of resolving one tool call: the (possibly still-suspended) result, plus the
     * {@code halted} request set when no {@code waitFor} is configured (§10). */
    private record Resolved(ToolResult result, Request halted) {}

    /** Outcome of {@link #runToolResolved}: the resolved run, plus this call's own {@code halted}
     * request (set when THIS tool suspended and no {@code waitFor} was configured, §10). Per-call —
     * so the loop can surface the FIRST suspension in call order deterministically (G3). */
    private record ToolOutcome(ToolRun run, Request halted) {}

    /**
     * §10: run one tool AND resolve any suspension it returns. Mirrors JS {@code runTool} +
     * {@code resolvePending}: execute through the hooks; if the result is a suspension
     * ({@code metadata.pending}), call {@code waitFor} and, on {@code ok}, re-execute the SAME
     * tool once with {@code Context.answer} set. Returns the resolved run and this call's own
     * {@code halted} request (non-null iff it suspended with no {@code waitFor}); the caller
     * surfaces the first halt in call order.
     */
    private ToolOutcome runToolResolved(Toolkit toolkit, String name, Map<String, Object> args,
                                        String id, int turn, Deadline deadline) {
        ToolRun run = runTool(toolkit, name, args, id, turn);
        Request req = ToolResult.pendingOf(run.result());
        if (req == null) return new ToolOutcome(run, null);
        Resolved r = resolvePending(toolkit, name, run.args(), req, id, turn, deadline);
        return new ToolOutcome(new ToolRun(run.args(), r.result()), r.halted());
    }

    /**
     * §10: resolve a suspended tool result. Calls {@code waitFor(request)}, and on {@code ok}
     * re-executes the tool once with {@code Context.answer = answer}. Returns the resolved result,
     * or {@code {halted}} when no {@code waitFor} is configured (the run should stop and surface
     * the request). A second suspension on retry is never looped — it becomes an error result.
     */
    private Resolved resolvePending(Toolkit toolkit, String name, Map<String, Object> args,
                                    Request request, String id, int turn, Deadline deadline) {
        Unwrapped u = unwrapCall(name, args);
        name = u.name();
        args = u.args();
        if (opts.waitFor == null && opts.waitForCtx == null) {
            return new Resolved(ToolResult.error(request.prompt()), request);
        }
        Answer answer;
        if (opts.waitForCtx != null) {
            CancelToken token = deadline != null && deadline.cancel != null ? deadline.cancel : new CancelToken();
            answer = opts.waitForCtx.apply(request, token);
            if (token.isCancelled()) throw new CancelledException("run cancelled");
        } else {
            answer = opts.waitFor.apply(request);
        }
        if (answer == null || !answer.ok()) {
            return new Resolved(ToolResult.error("declined/expired: " + request.prompt()), null);
        }
        Tool tool = toolkit.get(name);
        String source = tool != null ? tool.source() : "custom";
        long t0 = System.currentTimeMillis();
        ToolResult result = toolkit.execute(name, args, new ToolContext(null, null, answer, id));
        if (opts.hooks != null && opts.hooks.afterTool != null) {
            ToolOverride ov = opts.hooks.afterTool.apply(new AfterToolEvent(name, args, result, id, turn));
            if (ov != null && ov.result() != null) result = ov.result();
        }
        emitTool(name, source, result, t0);
        if (ToolResult.pendingOf(result) != null) {
            result = ToolResult.error("unresolved: " + request.prompt()); // never loop forever
        }
        return new Resolved(result, null);
    }

    /** A tool call the model made, plus its result + metadata. */
    public static final class ToolCall {
        public final String name;
        public final Map<String, Object> args;
        public final String output;
        public final boolean isError;
        public final Map<String, Object> metadata;
        /** §8: the tool result's non-text parts — non-null iff the ToolResult had parts. */
        public final List<ContentPart> parts;
        /** The model's tool-call id for this call (may be null when the model sent none). */
        public final String callId;
        /** §7G.12 D20: local path behind each part (port-internal; only feeds RunFile.path). */
        final List<String> partPaths;

        ToolCall(String name, Map<String, Object> args,
                 String output, boolean isError, Map<String, Object> metadata) {
            this(name, args, output, isError, metadata, null, null);
        }

        ToolCall(String name, Map<String, Object> args, String output, boolean isError,
                 Map<String, Object> metadata, List<ContentPart> parts, String callId) {
            this.name = name;
            this.args = args;
            this.output = output;
            this.isError = isError;
            this.metadata = metadata;
            this.parts = parts == null || parts.isEmpty() ? null : List.copyOf(parts);
            this.callId = callId;
            this.partPaths = null;
        }

        ToolCall(String name, Map<String, Object> args, String output, boolean isError,
                 Map<String, Object> metadata, List<ContentPart> parts, String callId, List<String> partPaths) {
            this.name = name;
            this.args = args;
            this.output = output;
            this.isError = isError;
            this.metadata = metadata;
            this.parts = parts == null || parts.isEmpty() ? null : List.copyOf(parts);
            this.callId = callId;
            this.partPaths = this.parts == null || partPaths == null || partPaths.size() != this.parts.size()
                    ? null : java.util.Collections.unmodifiableList(new ArrayList<>(partPaths));
        }
    }

    /** §8 {@code RunResult.files} entry: one non-text part a tool call produced this run. */
    public record RunFile(String type, String mimeType, String url, String data, String from, String callId,
                          String name, String path) {
        public RunFile(String type, String mimeType, String url, String data, String from, String callId) {
            this(type, mimeType, url, data, from, callId, null, null);
        }

        public RunFile(String type, String mimeType, String url, String data, String from, String callId,
                       String name) {
            this(type, mimeType, url, data, from, callId, name, null);
        }
    }

    /** Token usage, summed across every LLM round trip in the run. */
    public static final class Usage {
        public long promptTokens;
        public long completionTokens;
        public long totalTokens;
        /** Prompt tokens served from the provider's prompt cache (anthropic
         * {@code cache_read_input_tokens}; openai {@code prompt_tokens_details.cached_tokens}).
         * Under anthropic {@code promptTokens} EXCLUDES cached tokens, so the context actually sent
         * is {@code promptTokens + cacheReadTokens + cacheWriteTokens}; under openai
         * {@code promptTokens} already includes them (do not add again). */
        public long cacheReadTokens;
        /** Tokens written to the prompt cache (anthropic {@code cache_creation_input_tokens};
         * openai reports none). */
        public long cacheWriteTokens;
    }

    public static final class RunResult {
        // The CLIENT status vocabulary — THREE values (SPEC §8). It is NOT the agent-runtime
        // vocabulary, which has seven and includes "timeout" (SPEC §7D). The two sets share a
        // field name and nothing else; naming both is the fix for that collision (ADR 0027).
        /** The run finished and the model answered. */
        public static final String STATUS_DONE = "done";
        /** A tool suspended (§10) and no {@code waitFor} was configured. */
        public static final String STATUS_PENDING = "pending";
        /** A limit stopped the run loudly; see {@link #limit}. */
        public static final String STATUS_INCOMPLETE = "incomplete";

        public final String text;
        public final List<Object> messages;
        /** Every tool call made, with its output, error flag, and metadata. */
        public final List<ToolCall> toolCalls;
        /** Total number of tool calls (= toolCalls.size()). */
        public final int toolCallCount;
        /** Number of LLM round trips. */
        public final int turns;
        /** Aggregated token usage across all turns. */
        public final Usage usage;
        /** The model used. */
        public final String model;
        /** §10/§7D: {@code "done"} normally; {@code "pending"} iff a tool suspended and no
         * {@code waitFor} was configured; {@code "incomplete"} iff a limit stopped the run loudly
         * (the turn cap was reached while the model was still emitting tool calls) — never a
         * silent {@code "done"}. Partial work + the transcript are preserved either way. */
        public final String status;
        /** §10: the unresolved suspension — present (non-null) iff {@code status == "pending"}. */
        public final Request pending;
        /** §7D: which limit stopped the run (e.g. {@code "maxTurns"}) — set ONLY when
         * {@code status == "incomplete"}; {@code null} otherwise. */
        public final String limit;
        /** §8/§7G: every non-text part produced by tool calls this run, in call order
         * ({@code from} = tool name, {@code callId} = the model's tool-call id). Never null. */
        public final List<RunFile> files;
        /** SPEC 8E: the conversation id used by ask/stream; {@code ""} for a run without an id. */
        public String conversationId = "";
        /** SPEC 8E: true iff {@code status == "incomplete"} (ask again with the same id continues). */
        public final boolean resumable;
        /** SPEC 8E: verify outcome - non-null iff {@link Options#verify} was configured. */
        public VerifyReport verify;

        RunResult(String text, List<Object> messages, List<ToolCall> toolCalls,
                  int turns, Usage usage, String model) {
            this(text, messages, toolCalls, turns, usage, model, "done", null, null);
        }

        RunResult(String text, List<Object> messages, List<ToolCall> toolCalls,
                  int turns, Usage usage, String model, String status, Request pending) {
            this(text, messages, toolCalls, turns, usage, model, status, pending, null);
        }

        RunResult(String text, List<Object> messages, List<ToolCall> toolCalls,
                  int turns, Usage usage, String model, String status, Request pending,
                  String limit) {
            this.text = text;
            this.messages = messages;
            this.toolCalls = toolCalls;
            this.toolCallCount = toolCalls.size();
            this.turns = turns;
            this.usage = usage;
            this.model = model;
            this.status = status;
            this.pending = pending;
            this.limit = limit;
            this.resumable = "incomplete".equals(status);
            List<RunFile> fs = runFiles(toolCalls);
            List<RunFile> agent = InProcess.AGENT_FILES.get();
            if (agent != null) {
                synchronized (agent) {
                    if (!agent.isEmpty()) {
                        List<RunFile> all = new ArrayList<>(fs);
                        all.addAll(agent);
                        fs = List.copyOf(all);
                    }
                }
            }
            this.files = fs;
        }
    }

    /**
     * §8 {@code RunResult.files}: every non-text part of the given tool calls, in call order; a
     * media file with a local path carries it as {@code path} (§7G.12 D20).
     */
    static List<RunFile> runFiles(List<ToolCall> toolCalls) {
        List<RunFile> fs = new ArrayList<>();
        for (ToolCall c : toolCalls) {
            if (c.parts == null) continue;
            for (int i = 0; i < c.parts.size(); i++) {
                ContentPart p = c.parts.get(i);
                if (ContentPart.TEXT.equals(p.type())) continue;
                String path = c.partPaths == null ? null : c.partPaths.get(i);
                fs.add(new RunFile(p.type(), p.mimeType(), p.url(), p.data(), c.name, c.callId, p.name(), path));
            }
        }
        return List.copyOf(fs);
    }

    /**
     * An event emitted by {@link #stream}. Modeled as a single record with a {@code type}
     * discriminator + nullable fields (the JS reference uses a discriminated union). Use the
     * static factories to construct, and {@link Kind} to switch on.
     *
     * <ul>
     *   <li>{@code TEXT} — an assistant text token delta ({@code delta} set).</li>
     *   <li>{@code TOOL_CALL} — a tool about to run ({@code id}, {@code name}, {@code args} set).</li>
     *   <li>{@code TOOL_RESULT} — after it ran ({@code id}, {@code name}, {@code output},
     *       {@code isError}, {@code metadata} set).</li>
     *   <li>{@code THOUGHT} — a model's reasoning delta reported by an in-process/ACP model
     *       ({@code delta}, {@code via} set). Never part of the answer or {@link RunResult#text}.</li>
     *   <li>{@code TOOL_CALL_ARGS} — an ACP agent reported a call's input after the call began
     *       ({@code id}, {@code name}, {@code args}, {@code via} set; SPEC §8C, issue #188).</li>
     *   <li>{@code USAGE} — token usage so far ({@code usage} set).</li>
     *   <li>{@code RETRY} — the LLM request failed retryably and the loop is about to wait
     *       {@link RetryInfo#delayMs} and try again ({@code retry} set). Streaming only.</li>
     *   <li>{@code FALLBACK} — only with {@code fallbackModels}: switching model after overload
     *       ({@link #from()}, {@link #to()}).</li>
     *   <li>{@code DONE} — terminal event carrying the final {@link RunResult} ({@code result} set).</li>
     * </ul>
     */
    public record StreamEvent(Kind type, String delta, String id, String name,
                              Map<String, Object> args, String output, boolean isError,
                              Usage usage, RunResult result, Request request,
                              List<Map<String, Object>> parts, Map<String, Object> metadata,
                              String via, RetryInfo retry) {
        public enum Kind { TEXT, TOOL_CALL, TOOL_RESULT, USAGE, PENDING, DONE, THOUGHT, TOOL_CALL_ARGS, RETRY, FALLBACK }

        /**
         * Payload of a {@link Kind#RETRY} event (§8 "Retry event"): {@code attempt} is the 1-based
         * retry about to happen, {@code max} the configured {@code retries}, {@code delayMs} the exact
         * wait about to be slept, {@code status} the HTTP status (null on a network error), and
         * {@code reason} {@code "HTTP <status>"} or {@code "network"}.
         */
        public record RetryInfo(int attempt, int max, long delayMs, Integer status, String reason) {}

        /** Without {@code retry} (every event that is not a {@link Kind#RETRY}). */
        public StreamEvent(Kind type, String delta, String id, String name,
                           Map<String, Object> args, String output, boolean isError,
                           Usage usage, RunResult result, Request request,
                           List<Map<String, Object>> parts, Map<String, Object> metadata, String via) {
            this(type, delta, id, name, args, output, isError, usage, result, request, parts, metadata, via, null);
        }

        static StreamEvent retry(int attempt, int max, long delayMs, Integer status) {
            return new StreamEvent(Kind.RETRY, null, null, null, null, null, false, null, null, null, null, null,
                    null, new RetryInfo(attempt, max, delayMs, status, status == null ? "network" : "HTTP " + status));
        }

        /** {@code FALLBACK}: the model being switched away from (else null). */
        public String from() { return type == Kind.FALLBACK && metadata != null ? (String) metadata.get("from") : null; }
        /** {@code FALLBACK}: the model being switched to (else null). */
        public String to() { return type == Kind.FALLBACK && metadata != null ? (String) metadata.get("to") : null; }

        /** §8 Resilience: the call is switching from model {@code from} to {@code to} after overload. */
        static StreamEvent fallback(String from, String to) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", from);
            m.put("to", to);
            return new StreamEvent(Kind.FALLBACK, null, null, null, null, null, false, null, null, null, null,
                    java.util.Collections.unmodifiableMap(m));
        }

        /** Without {@code via} (every event that is not a tool-tiers {@code call_tool} call). */
        public StreamEvent(Kind type, String delta, String id, String name,
                           Map<String, Object> args, String output, boolean isError,
                           Usage usage, RunResult result, Request request,
                           List<Map<String, Object>> parts, Map<String, Object> metadata) {
            this(type, delta, id, name, args, output, isError, usage, result, request, parts, metadata, null);
        }

        /** A copy naming the real tool for a tool-tiers {@code call_tool} call: {@code via = "call_tool"}. */
        StreamEvent viaCallTool(String realName, Map<String, Object> innerArgs) {
            return new StreamEvent(type, delta, id, realName, type == Kind.TOOL_CALL ? innerArgs : args, output,
                    isError, usage, result, request, parts, metadata, "call_tool");
        }

        /** A copy carrying {@code via} (e.g. {@code "acp"} for events an ACP agent reported). */
        public StreamEvent withVia(String v) {
            return new StreamEvent(type, delta, id, name, args, output, isError, usage, result, request, parts,
                    metadata, v);
        }

        /** A reasoning delta from a streaming in-process model; passed to the consumer, never answer text. */
        public static StreamEvent thought(String delta, String via) {
            return new StreamEvent(Kind.THOUGHT, delta, null, null, null, null, false, null, null, null, null, null, via);
        }

        /** A call's input, reported by an ACP agent's {@code tool_call_update} after the call began. */
        public static StreamEvent toolCallArgs(String id, String name, Map<String, Object> args, String via) {
            return new StreamEvent(Kind.TOOL_CALL_ARGS, null, id, name, args, null, false, null, null, null, null, null, via);
        }

        public static StreamEvent text(String delta) {
            return new StreamEvent(Kind.TEXT, delta, null, null, null, null, false, null, null, null, null, null);
        }
        public static StreamEvent toolCall(String id, String name, Map<String, Object> args) {
            return new StreamEvent(Kind.TOOL_CALL, null, id, name, args, null, false, null, null, null, null, null);
        }
        public static StreamEvent toolResult(String id, String name, String output, boolean isError) {
            return toolResult(id, name, output, isError, null);
        }
        /** §9: parts are rendered as {@code {type, mimeType, bytes}} — a part's {@code data}
         * never appears in an event payload. */
        public static StreamEvent toolResult(String id, String name, String output, boolean isError,
                                      List<ContentPart> parts) {
            return toolResult(id, name, output, isError, parts, null);
        }
        /** A tool result whose {@code parts} carry the full §1B part — {@code data} or {@code url}
         * included — as an ACP agent's tool result does (SPEC §8C): an event value, not a log line. */
        public static StreamEvent toolResultWithData(String id, String name, String output, boolean isError,
                                                     List<ContentPart> parts) {
            List<Map<String, Object>> full = null;
            if (parts != null && !parts.isEmpty()) {
                full = new java.util.ArrayList<>(parts.size());
                for (ContentPart p : parts) {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("type", p.type());
                    m.put("mimeType", p.mimeType());
                    if (p.data() != null) m.put("data", p.data());
                    if (p.url() != null) m.put("url", p.url());
                    if (p.name() != null) m.put("name", p.name());
                    full.add(m);
                }
            }
            return new StreamEvent(Kind.TOOL_RESULT, null, id, name, null, output, isError, null, null,
                    null, full, null);
        }
        /** The result's {@code metadata} rides on the event (e.g. edit diffs, SPEC §5). */
        static StreamEvent toolResult(String id, String name, String output, boolean isError,
                                      List<ContentPart> parts, Map<String, Object> metadata) {
            return new StreamEvent(Kind.TOOL_RESULT, null, id, name, null, output, isError, null, null,
                    null, ContentPart.describeAll(parts), metadata);
        }
        static StreamEvent usage(Usage usage) {
            return new StreamEvent(Kind.USAGE, null, null, null, null, null, false, usage, null, null, null, null);
        }
        /** §10: a tool is waiting on an out-of-band resolution — emitted BEFORE {@code waitFor}
         * runs so a channel handler can push the link in real time. */
        static StreamEvent pending(Request request) {
            return new StreamEvent(Kind.PENDING, null, null, null, null, null, false, null, null, request, null, null);
        }
        static StreamEvent done(RunResult result) {
            return new StreamEvent(Kind.DONE, null, null, null, null, null, false, null, result, null, null, null);
        }
    }

    /**
     * Sum the {@code usage} object from one LLM response into {@code acc}.
     * openai reads {@code prompt_tokens}/{@code completion_tokens}/{@code total_tokens};
     * anthropic reads {@code input_tokens}->prompt, {@code output_tokens}->completion,
     * total=input+output.
     */
    static void addUsage(Usage acc, Map<String, Object> raw, String style) {
        if (raw == null) return;
        if ("anthropic".equals(style)) {
            long in = asLong(raw.get("input_tokens"));
            long out = asLong(raw.get("output_tokens"));
            acc.promptTokens += in;
            acc.completionTokens += out;
            acc.totalTokens += in + out;
            acc.cacheReadTokens += asLong(raw.get("cache_read_input_tokens"));
            acc.cacheWriteTokens += asLong(raw.get("cache_creation_input_tokens"));
        } else {
            if (raw.get("prompt_tokens_details") instanceof Map<?, ?> d) {
                acc.cacheReadTokens += asLong(d.get("cached_tokens"));
            }
            long in = asLong(raw.get("prompt_tokens"));
            long out = asLong(raw.get("completion_tokens"));
            Object total = raw.get("total_tokens");
            acc.promptTokens += in;
            acc.completionTokens += out;
            acc.totalTokens += total != null ? asLong(total) : in + out;
        }
    }

    private static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v == null) return 0;
        try {
            return (long) Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private final Options opts;
    /** Conversation provider for {@link #ask} — from {@code opts.store}, else in-memory. */
    private final ConversationStore store;
    /** §8 Gap 2: HTTP client for LLM requests — from {@code opts.httpClient}, else the shared default. */
    private final HttpClient http; // null ⇒ the lazily-built shared default (see DefaultHttp)
    /** Cumulative Prometheus registry fed by the same events {@code onMetric} sees. */
    private final MetricsRegistry registry;
    /** SPEC 8D.1: the harnesses layered on this client, in order (empty = the plain loop). */
    private final List<Harness> harnesses;
    /** SPEC 8D.1: the host's own hooks, before any harness's were chained on; each run carries them in {@link RunInfo}. */
    private final Hooks hostHooks;

    private LlmClient(Options opts) {
        this(opts, List.of(), opts.hooks);
    }

    private LlmClient(Options opts, List<Harness> harnesses, Hooks hostHooks) {
        this.hostHooks = hostHooks;
        this.opts = opts;
        this.store = opts.store != null ? opts.store : new InMemoryConversationStore();
        this.http = opts.httpClient;
        this.registry = new MetricsRegistry();
        this.harnesses = harnesses;
    }

    /** A client sharing {@code parent}'s transport, store and metrics, with its options replaced. */
    private LlmClient(Options opts, LlmClient parent, List<Harness> harnesses, Hooks hostHooks) {
        this.hostHooks = hostHooks;
        this.opts = opts;
        this.store = parent.store;
        this.http = parent.http;
        this.registry = parent.registry;
        this.harnesses = harnesses;
    }

    /**
     * SPEC 8D.1: a client that runs {@code h} over this one: same transport, store and metrics, host
     * options intact, {@code h}'s hooks chained after the host's, its prompt applied and its tools
     * added. The receiver is not modified. Layering several harnesses applies them in call order.
     */
    public LlmClient withHarness(Harness h) {
        if (h == null) return this;
        List<Harness> hs = new ArrayList<>(harnesses);
        hs.add(h);
        return new LlmClient(Harnesses.apply(opts, h), this, List.copyOf(hs), harnesses.isEmpty() ? opts.hooks : hostHooks);
    }

    /** The harnesses layered on this client, in order. */
    public List<Harness> harnesses() {
        return harnesses;
    }

    /** Closes every harness layered on this client (harnesses are idempotent, so this is). It does not close toolkits. */
    public void close() {
        RuntimeException first = null;
        for (Harness h : harnesses) {
            try {
                h.close();
            } catch (RuntimeException e) {
                if (first == null) first = e;
            }
        }
        if (first != null) throw first;
    }

    /** The host's own hooks, before any harness's were chained on (null when none). */
    public Hooks hostHooks() {
        return hostHooks;
    }

    /** The hooks this client runs around every tool and model call: the host's, chained with any harness's. */
    public Hooks hooks() {
        return opts.hooks;
    }

    /** The client's provider style, "openai" or "anthropic". */
    public String style() {
        return "anthropic".equals(opts.style) ? "anthropic" : "openai";
    }

    /** Starts a run: a fresh {@link RunInfo} for the calling thread (an outer one is replaced until {@link #endRun}). */
    @SuppressWarnings("unchecked")
    private RunInfo[] startRun(String conversationId, Object prompt) {
        RunInfo ri = new RunInfo(conversationId, style(), hostHooks);
        if (prompt instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof ContentPart) ri.setPromptParts((List<ContentPart>) l);
        return new RunInfo[] {ri, RunInfo.set(ri)};
    }

    /** Ends a run: harnesses that asked are told synchronously, then the previous run info is restored. */
    private void endRun(RunInfo[] run) {
        try {
            for (Harness h : harnesses) {
                if (h instanceof RunEnder re) {
                    try {
                        re.endRun(run[0]);
                    } catch (RuntimeException ignored) {
                        // a harness must not mask the run's result
                    }
                }
            }
            run[0].end();
        } finally {
            RunInfo.set(run[1]);
        }
    }

    private Toolkit withHarnessTools(RunInfo ri, Toolkit tk) {
        for (Harness h : harnesses) {
            Toolkit out = h instanceof RunTools rt ? rt.toolsForRun(ri, tk) : h.tools(tk);
            if (out != null) tk = out;
        }
        return tk;
    }

    /**
     * §8 Gap 4: the client's conversation provider — the exact instance passed in
     * {@code Options.store}, else the default in-memory store the client created. Callers may read
     * ({@link ConversationStore#get}) and write ({@link ConversationStore#save}) it directly to share
     * state with {@link #ask}, so no consumer needs a shadow copy.
     */
    public ConversationStore conversationStore() {
        return store;
    }

    /**
     * §8 Gap 1: apply the request-shaping contract to an assembled body — strip forbidden keys from
     * {@code requestParams}, shallow-merge {@code requestParams} (caller wins), then run
     * {@code bodyTransform} last. Called at every LLM body-build site (run/stream × openai/anthropic).
     */
    private Map<String, Object> finalizeBody(Map<String, Object> body) {
        if (opts.promptCache != null) {
            PromptCache.apply(body, "anthropic".equals(opts.style) ? "anthropic" : "openai", opts.promptCache);
        }
        if (opts.requestParams != null) {
            for (Map.Entry<String, Object> e : opts.requestParams.entrySet()) {
                String k = e.getKey();
                if ("messages".equals(k) || "tools".equals(k) || "stream".equals(k)) {
                    System.err.println("[toolnexus] requestParams key \"" + k
                            + "\" is not allowed — ignored (use bodyTransform)");
                    continue;
                }
                body.put(k, e.getValue());
            }
        }
        if (opts.bodyTransform != null) {
            Map<String, Object> out = opts.bodyTransform.apply(body);
            if (out != null) return out;
        }
        return body;
    }

    public static LlmClient create(Options opts) {
        Harness h = opts.harness;
        if (h == null && opts.harnessName != null && !opts.harnessName.isEmpty()) {
            h = Harnesses.lookup(opts.harnessName, opts.harnessConfig);
        }
        if (h == null) return new LlmClient(opts);
        return new LlmClient(Harnesses.apply(opts, h), List.of(h), opts.hooks);
    }

    /**
     * Prometheus text exposition of cumulative metrics (§8). Always valid, empty-but-valid
     * before any activity (only {@code # HELP}/{@code # TYPE} lines). The rendered text is
     * byte-identical across all ports.
     */
    public String metrics() {
        return registry.render();
    }

    /** Feed a semantic metric event to the built-in registry and the optional {@code onMetric} sink. */
    private void emit(MetricEvent ev) {
        registry.record(ev);
        if (opts.onMetric != null) opts.onMetric.accept(ev);
    }

    /** Per-call token counts from one raw usage payload (not summed). Mirrors JS {@code perCall}. */
    private static long[] perCall(Map<String, Object> raw, String style) {
        if (raw == null) return new long[]{0, 0};
        if ("anthropic".equals(style)) {
            return new long[]{asLong(raw.get("input_tokens")), asLong(raw.get("output_tokens"))};
        }
        return new long[]{asLong(raw.get("prompt_tokens")), asLong(raw.get("completion_tokens"))};
    }


    // ------------------------------------------------------------------
    // §1B/§8A — content parts: loop input, tool-result emission, relocation.
    // Emission lives HERE, in message assembly, not in Adapters (schema only).
    // ------------------------------------------------------------------

    /**
     * A content part the provider style cannot represent, or one over
     * {@link Options#maxPartBytes}. Raised at request assembly — before any HTTP call — so a
     * caller's attached part never silently becomes something else.
     */
    public static final class UnsupportedPartException extends RuntimeException {
        public UnsupportedPartException(String message) {
            super(message);
        }
    }

    /** §8A warn-once for a degraded (tool/MCP-derived) part. */
    private final java.util.concurrent.atomic.AtomicBoolean warnedUnsupportedPart =
            new java.util.concurrent.atomic.AtomicBoolean();

    private String styleName() {
        return ContentParts.isAnthropic(opts.style) ? "anthropic" : "openai";
    }

    /**
     * §8A: encode parts into this style's blocks, asserted against the positive allowlist.
     * {@code attached} marks provenance — a part the CALLER supplied errors when unrepresentable
     * OR oversized; one derived from a tool/MCP result degrades to a text placeholder and warns
     * once in either case. {@link Options#onUnsupportedPart} overrides both uniformly. A part is
     * NEVER dropped silently.
     *
     * <p>§1B: {@link Options#maxPartBytes} is enforced HERE — at assembly, over every part
     * regardless of provenance — not only in the edge constructors, which a tool/MCP-derived part
     * never passes through. A limit an MCP server can walk straight around is not a limit.
     */
    private List<Object> encodeParts(List<ContentPart> parts, boolean attached) {
        List<Object> blocks = new ArrayList<>();
        for (ContentPart p : parts == null ? List.<ContentPart>of() : parts) {
            if (p == null) continue;
            String oversize = oversizeReason(p);
            if (oversize != null) {
                blocks.add(unrepresentable(p, attached, oversize));
                continue;
            }
            Map<String, Object> block = ContentParts.toBlock(opts.style, p);
            if (block != null) {
                blocks.add(block);
                continue;
            }
            blocks.add(unrepresentable(p, attached, "content part of type \"" + p.type()
                    + "\" (" + p.mimeType() + ") is not representable in the " + styleName()
                    + " style"));
        }
        return blocks;
    }

    /**
     * The provenance rule, shared by "unrepresentable in this style" and "over maxPartBytes": an
     * ATTACHED part (or {@link Options#onUnsupportedPart} {@code "error"}) throws the typed
     * {@link UnsupportedPartException} before any HTTP call; a tool/MCP-derived one degrades to
     * the canonical {@link ContentParts#placeholder} text, warned once per client.
     */
    private Object unrepresentable(ContentPart p, boolean attached, String reason) {
        boolean asError = "error".equals(opts.onUnsupportedPart)
                || (opts.onUnsupportedPart == null && attached);
        if (asError) {
            throw new UnsupportedPartException(reason);
        }
        if (warnedUnsupportedPart.compareAndSet(false, true)) {
            System.err.println("[toolnexus] " + reason + " — sending a text placeholder instead");
        }
        return ContentParts.textBlock(ContentParts.placeholder(p));
    }

    /** {@code null} within {@link Options#maxPartBytes}, else the reason it is over the limit. */
    private String oversizeReason(ContentPart p) {
        if (opts.maxPartBytes == null) return null;
        long bytes = p.bytes();
        if (bytes <= opts.maxPartBytes) return null;
        return "content part is " + bytes + " decoded bytes, over the maxPartBytes limit of " + opts.maxPartBytes;
    }

    /**
     * The seed user message's content: a plain {@code String} prompt stays a string — the
     * assembled message is BYTE-IDENTICAL to a pre-multimodal port — while a list of
     * {@link ContentPart} becomes provider blocks in the caller's order (ordering is semantic).
     */
    @SuppressWarnings("unchecked")
    private Object seed(Object prompt) {
        // With a harness set the seed degrades an unsupported kind to a placeholder (SPEC 8D: never a typed error); the
        // harness reads the original parts from RunInfo.promptParts().
        if (prompt instanceof List<?> list) return encodeParts((List<ContentPart>) list, harnesses.isEmpty());
        return prompt;
    }

    /**
     * SPEC 8D.1: the wire form of a {@code send} message list (LLMOverride.send). Messages arrive in the canonical
     * shape a harness works in: user and tool parts as §1B maps ({@code type, mimeType, data|url, name}), a tool
     * message's attachments under {@code parts}. User parts are encoded for the style; under openai a tool
     * message's attachments move to a synthetic user message after the turn's last tool message, under anthropic
     * they sit natively in the tool_result. A block that is already a wire block passes through.
     */
    @SuppressWarnings("unchecked")
    private List<Object> emitSend(List<Object> send) {
        boolean anthropic = "anthropic".equals(opts.style);
        List<Object> out = new ArrayList<>(send.size());
        List<Object> sink = new ArrayList<>();
        for (int i = 0; i < send.size(); i++) {
            Object o = send.get(i);
            if (!(o instanceof Map<?, ?> mm)) {
                out.add(o);
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) mm;
            Object role = m.get("role");
            if ("user".equals(role) && m.get("content") instanceof List<?> blocks) {
                Map<String, Object> copy = new LinkedHashMap<>(m);
                List<Object> enc = new ArrayList<>();
                for (Object b : blocks) {
                    if (b instanceof Map<?, ?> bm && "tool_result".equals(bm.get("type"))) {
                        Map<String, Object> tr = new LinkedHashMap<>((Map<String, Object>) bm);
                        Object parts = tr.remove("parts");
                        if (parts instanceof List<?> pl && !pl.isEmpty()) {
                            List<Object> cb = new ArrayList<>();
                            cb.add(ContentParts.textBlock(String.valueOf(tr.get("content"))));
                            for (Object p : pl) cb.add(encodeCanonical((Map<String, Object>) p));
                            tr.put("content", cb);
                        }
                        enc.add(tr);
                    } else {
                        enc.add(b instanceof Map<?, ?> bm2 ? encodeCanonical((Map<String, Object>) bm2) : b);
                    }
                }
                copy.put("content", enc);
                out.add(copy);
            } else if ("tool".equals(role) && m.get("parts") instanceof List<?> pl && !pl.isEmpty()) {
                Map<String, Object> copy = new LinkedHashMap<>(m);
                copy.remove("parts");
                Object name = copy.remove("name");
                out.add(copy);
                sink.add(ContentParts.textBlock("Output of tool " + name + " (" + m.get("tool_call_id") + "):"));
                for (Object p : pl) sink.add(encodeCanonical((Map<String, Object>) p));
            } else if ("tool".equals(role) && m.containsKey("parts")) {
                Map<String, Object> copy = new LinkedHashMap<>(m);
                copy.remove("parts");
                copy.remove("name");
                out.add(copy);
            } else {
                out.add(o);
            }
            boolean nextIsTool = i + 1 < send.size() && send.get(i + 1) instanceof Map<?, ?> nm && "tool".equals(nm.get("role"));
            if (!sink.isEmpty() && !nextIsTool) {
                out.add(syntheticUserMessage(sink));
                sink = new ArrayList<>();
            }
        }
        return out;
    }

    /** One §1B part map to this style's block; anything else (text, a wire block) passes through. */
    @SuppressWarnings("unchecked")
    private Object encodeCanonical(Map<String, Object> b) {
        Object type = b.get("type");
        boolean part = ("image".equals(type) || "file".equals(type) || "audio".equals(type))
                && !b.containsKey("source") && !b.containsKey("file") && !b.containsKey("image_url") && !b.containsKey("input_audio");
        if (!part) return b;
        ContentPart cp;
        try {
            String mime = b.get("mimeType") instanceof String s ? s : "";
            if (mime.isEmpty()) mime = "image".equals(type) ? "image/png" : "audio".equals(type) ? "audio/wav" : "application/octet-stream";
            String name = b.get("name") instanceof String s ? s : "";
            if (b.get("data") instanceof String d && !d.isEmpty()) {
                cp = ContentPart.ofBase64(String.valueOf(type), mime, d);
            } else {
                cp = ContentPart.ofUrl(String.valueOf(type), mime, String.valueOf(b.get("url")));
            }
            if (!name.isEmpty()) cp = cp.withName(name);
        } catch (RuntimeException e) {
            return ContentParts.textBlock("[" + type + " could not be sent: " + e.getMessage() + "]");
        }
        return encodeParts(List.of(cp), false).get(0);
    }

    /** Text on the seed, for {@code RunResult}/pending prompts. */
    private static String promptText(Object prompt) {
        if (prompt instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object o : list) {
                if (o instanceof ContentPart p && ContentPart.TEXT.equals(p.type())) sb.append(p.text());
            }
            return sb.toString();
        }
        return prompt == null ? "" : String.valueOf(prompt);
    }

    private static List<ContentPart> partsOfKind(ToolResult r, boolean text) {
        if (!text) return modelParts(r);
        List<ContentPart> out = new ArrayList<>();
        // §7G.12 D8: only image parts of a media result reach the model — text parts included.
        if (r.parts() == null || (r.metadata() != null && "media".equals(r.metadata().get("source")))) return out;
        for (ContentPart p : r.parts()) {
            if (ContentPart.TEXT.equals(p.type())) out.add(p);
        }
        return out;
    }

    /**
     * §8A + §7G.6 model visibility: the non-text parts of a tool result that message assembly
     * emits to the model. For a {@code source:"media"} result only {@code image} parts reach the
     * model — video ({@code file}) and {@code audio} parts stay in {@code toolCalls[].parts} and
     * {@code RunResult.files} (no placeholder, no warning); the model sees just {@code output}.
     */
    static List<ContentPart> modelParts(ToolResult r) {
        List<ContentPart> out = new ArrayList<>();
        if (r.parts() == null) return out;
        boolean media = r.metadata() != null && "media".equals(r.metadata().get("source"));
        for (ContentPart p : r.parts()) {
            if (ContentPart.TEXT.equals(p.type())) continue;
            if (media && !ContentPart.IMAGE.equals(p.type())) continue;
            out.add(p);
        }
        return out;
    }

    /** The tool-result content this client's style sends for {@code r} (§8A, §7G.12 D9). */
    Object toolResultContent(ToolResult r) {
        return "anthropic".equals(opts.style) ? anthropicToolContent(r) : openAIToolContent(r);
    }

    /**
     * §8A relocation rule: the {@code openai} {@code tool} message carries {@code output} plus
     * TEXT parts only — an image there is a hard 400 ("Image URLs are only allowed for messages
     * with role 'user'").
     */
    private Object openAIToolContent(ToolResult r) {
        List<ContentPart> texts = partsOfKind(r, true);
        if (texts.isEmpty()) return r.output();   // byte-identical to a text-only result
        List<Object> blocks = new ArrayList<>();
        blocks.add(ContentParts.textBlock(r.output()));
        for (ContentPart t : texts) blocks.add(ContentParts.textBlock(t.text()));
        return blocks;
    }

    /**
     * §8A: {@code anthropic} defines a shape for content inside {@code tool_result}, so parts are
     * emitted NATIVELY there, keyed to the {@code tool_use_id} — no synthetic message, no lost
     * association, no broken cache breakpoint.
     */
    private Object anthropicToolContent(ToolResult r) {
        if (r.parts() == null) return r.output();  // byte-identical to a text-only result
        List<ContentPart> texts = partsOfKind(r, true);
        List<ContentPart> nonText = partsOfKind(r, false);
        // §7G.6: a media result whose only parts are video/audio reaches the model as its output alone.
        if (texts.isEmpty() && nonText.isEmpty()) return r.output();
        List<Object> blocks = new ArrayList<>();
        blocks.add(ContentParts.textBlock(r.output()));
        blocks.addAll(encodeParts(texts, false));
        blocks.addAll(encodeParts(nonText, false));
        return blocks;
    }

    /** §8A: append one tool result's non-text parts to the turn's relocation buffer, labelled. */
    private void collectRelocated(List<Object> sink, String name, Object callId, ToolResult r) {
        List<ContentPart> nonText = partsOfKind(r, false);
        if (nonText.isEmpty()) return;
        sink.add(ContentParts.textBlock("Output of tool " + name + " (" + callId + "):"));
        sink.addAll(encodeParts(nonText, false));
    }

    /**
     * §8A: the wire message list — the canonical transcript with each turn's synthetic user
     * message spliced in immediately after its last tool message. The synthetic message is an
     * ADAPTER ARTIFACT ONLY: it is never written to {@code messages}, so it reaches neither
     * {@code RunResult.messages}, the {@link ConversationStore}, nor {@code translate} output, and
     * switching provider mid-conversation leaves no OpenAI-shaped residue.
     */
    private static List<Object> wireMessages(List<Object> messages,
                                             java.util.IdentityHashMap<Object, Object> relocated) {
        if (relocated.isEmpty()) return messages;
        List<Object> out = new ArrayList<>(messages.size() + relocated.size());
        for (Object m : messages) {
            out.add(m);
            Object synthetic = relocated.get(m);
            if (synthetic != null) out.add(synthetic);
        }
        return out;
    }

    /** Wrap the turn's relocated blocks into the single synthetic user message. */
    private static Map<String, Object> syntheticUserMessage(List<Object> blocks) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "user");
        m.put("content", blocks);
        return m;
    }

    public RunResult run(String prompt, Toolkit toolkit) {
        return run(prompt, toolkit, (List<Object>) null);
    }

    // ---- toolkit-less shapes (ADR 0023) -----------------------------------
    // EXACTLY three, and no more. Java has no default arguments and no nullable types, and
    // LlmClient already carries ~15 run/ask/stream signatures, so every extra overload is
    // permanent surface. These three cover the shapes a toolkit-less caller actually asks for:
    // one-shot, remembered, and streamed-as-text. Anything else passes `null` explicitly.

    /** A completion with NO tools and NO skills — {@code run(prompt, (Toolkit) null)}. */
    public RunResult run(String prompt) {
        return run(prompt, (Toolkit) null, (List<Object>) null);
    }

    /** {@link #run(String)} with conversation memory under {@code id}. */
    public RunResult ask(String prompt, String id) {
        return ask(prompt, (Toolkit) null, id, (Consumer<String>) null);
    }

    /** {@link #run(String)} streamed: each assistant text delta is handed to {@code onText}. */
    public RunResult ask(String prompt, Consumer<String> onText) {
        return ask(prompt, (Toolkit) null, null, onText);
    }

    /**
     * §1B multimodal entry: the prompt as a list of {@link ContentPart}, in the SAME first
     * position, so the caller's text/image ordering is preserved (ordering is semantic to a
     * model). The {@code String} overload is untouched and byte-identical.
     *
     * <p>Note: {@code run(null, toolkit)} is now an ambiguous overload and will not compile —
     * cast the null ({@code run((String) null, toolkit)}) or, better, pass a real prompt.
     */
    public RunResult run(List<ContentPart> prompt, Toolkit toolkit) {
        return run(prompt, toolkit, null, null);
    }

    /** {@link #run(List, Toolkit)} continuing a prior {@code history} transcript. */
    public RunResult run(List<ContentPart> prompt, Toolkit toolkit, List<Object> history) {
        return run(prompt, toolkit, history, null);
    }

    /** {@link #run(List, Toolkit, List)} with an external {@link CancelToken}. */
    public RunResult run(List<ContentPart> prompt, Toolkit toolkit, List<Object> history,
                         CancelToken cancel) {
        return runAny(prompt, toolkit, history, cancel);
    }

    /** §1B multimodal {@link #stream(String, Toolkit, Consumer)}. */
    public RunResult stream(List<ContentPart> prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent) {
        return streamAny(prompt, toolkit, onEvent, null);
    }

    /** §1B multimodal {@link #stream(String, Toolkit, Consumer, String)}. */
    public RunResult stream(List<ContentPart> prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent,
                            String id) {
        return streamAny(prompt, toolkit, onEvent, id);
    }

    /** §1B multimodal {@link #ask(String, Toolkit, String)}. */
    public RunResult ask(List<ContentPart> prompt, Toolkit toolkit, String id) {
        if (id == null || id.isEmpty()) return run(prompt, toolkit);
        return statefulRun(prompt, toolkit, id, null);
    }

    /**
     * Single-turn translation (§11): exactly ONE provider call, returned in OpenAI shape.
     * No agent loop, no tool execution, no conversation state — every call is self-contained,
     * so this may be run statelessly and concurrently.
     *
     * <p>The inbound half of the adapters: {@code toAnthropic}/{@code toGemini} send
     * declarations out, this reads the provider's tool calls back in. A {@code toolkit} on the
     * request is DECLARED and never executed.
     *
     * <p>Retries/backoff, request-param merging and the {@code llm} metric are shared with the
     * loop. {@code beforeLLM}/{@code afterLLM} fire once; tool hooks never fire, as no tool runs.
     */
    public Translate.Result translate(Translate.Request req) {
        return "anthropic".equals(opts.style)
                ? translateAnthropic(req)
                : translateOpenAI(req);
    }

    /** OpenAI-style upstream: near-passthrough. */
    @SuppressWarnings("unchecked")
    private Translate.Result translateOpenAI(Translate.Request req) {
        String key = resolveKey();
        String base = stripTrailingSlash(opts.baseUrl);
        String url = base.endsWith("/v1") || base.contains("/chat/")
                ? base + "/chat/completions"
                : base + "/v1/chat/completions";

        List<Object> messages = new ArrayList<>(req.messages == null ? List.of() : req.messages);
        String sys = req.system != null ? req.system : (opts.systemPrompt == null ? "" : opts.systemPrompt);
        if (!sys.isEmpty() && !Translate.hasSystemMessage(messages)) {
            messages.add(0, msg("system", sys));
        }
        List<Map<String, Object>> declared = new ArrayList<>();
        if (req.toolkit != null) declared.addAll(req.toolkit.toOpenAI());
        for (Object t : req.tools == null ? List.of() : req.tools) {
            if (t instanceof Map<?, ?> tm) declared.add((Map<String, Object>) tm);
        }

        Object[] hooked = translateBeforeLLM(messages, declared);
        messages = (List<Object>) hooked[0];
        declared = (List<Map<String, Object>>) hooked[1];
        String turnModel = (String) hooked[2];

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", turnModel);
        body.put("messages", messages);
        if (!declared.isEmpty()) body.put("tools", declared);
        if (req.toolChoice != null) body.put("tool_choice", req.toolChoice);
        if (req.maxTokens > 0) body.put("max_tokens", req.maxTokens);
        body = finalizeBody(body);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + key);
        headers.put("Content-Type", "application/json");
        if (opts.headers != null) headers.putAll(opts.headers);

        String[] served = {turnModel};
        Map<String, Object> data = llmCallJson(url, headers, body, newDeadline(), "openai", served);
        turnModel = served[0];
        translateAfterLLM(data, turnModel);

        Translate.Result out = new Translate.Result();
        out.model = turnModel;
        out.raw = data;
        addUsage(out.usage, (Map<String, Object>) data.get("usage"), "openai");

        List<Object> choices = (List<Object>) data.get("choices");
        if (choices == null || choices.isEmpty()) {
            out.finishReason = "stop";
            return out;
        }
        Map<String, Object> choice = (Map<String, Object>) choices.get(0);
        Map<String, Object> message = (Map<String, Object>) choice.get("message");
        if (message != null) {
            if (message.get("content") instanceof String c) out.text = c;
            Object tcs = message.get("tool_calls");
            if (tcs instanceof List<?> list) {
                for (Object e : list) {
                    if (!(e instanceof Map<?, ?> tc)) continue;
                    Object fnObj = tc.get("function");
                    if (!(fnObj instanceof Map<?, ?> fn)) continue;
                    out.toolCalls.add(new Translate.ToolCall(
                            tc.get("id") instanceof String id ? id : "",
                            fn.get("name") instanceof String n ? n : "",
                            Translate.argsString(fn.get("arguments"))));
                }
            }
        }
        out.finishReason = choice.get("finish_reason") instanceof String fr && !fr.isEmpty()
                ? fr
                : Translate.finishReasonFor(!out.toolCalls.isEmpty(), null);
        return out;
    }

    /** Anthropic-style upstream: the real translation. */
    @SuppressWarnings("unchecked")
    private Translate.Result translateAnthropic(Translate.Request req) {
        String key = resolveKey();
        String base = stripTrailingSlash(opts.baseUrl);
        String endpoint = base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages";

        Translate.Converted conv = Translate.openAIMessagesToAnthropic(req.messages);
        List<Object> messages = new ArrayList<>(conv.messages());
        String sys = req.system != null
                ? req.system
                : (opts.systemPrompt != null && !opts.systemPrompt.isEmpty() ? opts.systemPrompt : conv.system());

        List<Map<String, Object>> declared = new ArrayList<>();
        if (req.toolkit != null) declared.addAll(req.toolkit.toAnthropic());
        declared.addAll(Translate.openAIToolsToAnthropic(req.tools));

        Object[] hooked = translateBeforeLLM(messages, declared);
        messages = (List<Object>) hooked[0];
        declared = (List<Map<String, Object>>) hooked[1];
        String turnModel = (String) hooked[2];

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", turnModel);
        body.put("max_tokens", req.maxTokens > 0 ? req.maxTokens : 4096);
        if (sys != null && !sys.isEmpty()) body.put("system", sys);
        body.put("messages", messages);
        if (!declared.isEmpty()) body.put("tools", declared);
        Map<String, Object> nativeChoice = Translate.openAIToolChoiceToAnthropic(req.toolChoice);
        if (nativeChoice != null) body.put("tool_choice", nativeChoice);
        body = finalizeBody(body);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-api-key", key);
        headers.put("anthropic-version", "2023-06-01");
        headers.put("Content-Type", "application/json");
        if (opts.headers != null) headers.putAll(opts.headers);

        String[] served = {turnModel};
        Map<String, Object> data = llmCallJson(endpoint, headers, body, newDeadline(), "anthropic", served);
        turnModel = served[0];
        translateAfterLLM(data, turnModel);

        Translate.Result out = new Translate.Result();
        out.model = turnModel;
        out.raw = data;
        addUsage(out.usage, (Map<String, Object>) data.get("usage"), "anthropic");

        StringBuilder text = new StringBuilder();
        Object content = data.get("content");
        if (content instanceof List<?> blocks) {
            for (Object b : blocks) {
                if (!(b instanceof Map<?, ?> bm)) continue;
                Object type = bm.get("type");
                if ("text".equals(type)) {
                    if (bm.get("text") instanceof String t) text.append(t);
                } else if ("tool_use".equals(type)) {
                    Object input = bm.get("input");
                    out.toolCalls.add(new Translate.ToolCall(
                            bm.get("id") instanceof String id ? id : "",
                            bm.get("name") instanceof String n ? n : "",
                            input instanceof Map<?, ?> im ? Json.stringify(im) : "{}"));
                }
            }
        }
        out.text = text.toString();
        out.finishReason = Translate.finishReasonFor(!out.toolCalls.isEmpty(),
                data.get("stop_reason") instanceof String sr ? sr : null);
        return out;
    }

    /** Runs {@code beforeLLM} for the single translate call, honoring overrides. */
    private Object[] translateBeforeLLM(List<Object> messages, List<Map<String, Object>> tools) {
        if (opts.hooks == null || opts.hooks.beforeLLM == null) return new Object[]{messages, tools, opts.model};
        LLMOverride ov = opts.hooks.beforeLLM.apply(new BeforeLLMEvent(messages, tools, opts.model, 0));
        String model = opts.model;
        if (ov != null) {
            if (ov.messages() != null) messages = ov.messages();
            if (ov.tools() != null) tools = new ArrayList<>(ov.tools());
            if (ov.model() != null && !ov.model().isEmpty()) model = ov.model();
        }
        return new Object[]{messages, tools, model};
    }

    /** Runs {@code afterLLM} for the single translate call. */
    private void translateAfterLLM(Map<String, Object> data, String model) {
        if (opts.hooks != null && opts.hooks.afterLLM != null) {
            opts.hooks.afterLLM.accept(new AfterLLMEvent(data, model, 0));
        }
    }

    /**
     * Stateful ask. With an {@code id}, the client's {@link ConversationStore} remembers the
     * conversation: it loads that id's transcript, runs, saves the updated transcript, and
     * returns the answer — so the next {@code ask} with the same {@code id} continues it.
     * Without an {@code id} (null/empty) it is a stateless one-shot (identical to {@link #run}).
     * Mirrors the JS {@code ask(prompt, { toolkit, id })}.
     */
    public RunResult ask(String prompt, Toolkit toolkit, String id) {
        return ask(prompt, toolkit, id, (Consumer<String>) null);
    }

    /**
     * {@code ask} with a block-style streaming callback. When {@code onText} is non-null, the
     * streaming loop runs, each assistant text delta is forwarded to {@code onText}, and the final
     * {@link RunResult} is STILL returned (the return type never changes). Memory (id load/save) is
     * handled by {@link #stream} itself, so there's no duplication. Omit {@code onText} (null) ⇒ the
     * non-streaming path. Mirrors the JS {@code ask(prompt, { id, on_text })}.
     */
    public RunResult ask(String prompt, Toolkit toolkit, String id, Consumer<String> onText) {
        if (onText != null) {
            return stream(prompt, toolkit, ev -> {
                if (ev.type() == StreamEvent.Kind.TEXT) onText.accept(ev.delta());
            }, id);
        }
        if (id == null || id.isEmpty()) return run(prompt, toolkit);
        return statefulRun(prompt, toolkit, id, null);
    }

    /**
     * Conversation-memory overload: continue a prior {@code history} transcript. When
     * {@code history} is non-empty it is NOT re-seeded with the system prompt (it already
     * carries it); the new user turn is appended and the run continues. {@code RunResult.messages}
     * is the full updated transcript. Mirrors JS {@code run(prompt, { history })}.
     */
    public RunResult run(String prompt, Toolkit toolkit, List<Object> history) {
        return runAny(prompt, toolkit, history, null);
    }

    /** The one run seam both prompt shapes go through ({@code prompt} = String | List&lt;ContentPart&gt;). */
    /** The ask id handed from {@link #statefulRun} to the run it starts, for {@link RunInfo#conversationId()}. */
    private static final ThreadLocal<String> PENDING_CONVERSATION = new ThreadLocal<>();

    private RunResult runAny(Object prompt, Toolkit toolkit, List<Object> history, CancelToken cancel) {
        return runAny(prompt, toolkit, history, cancel, null);
    }

    private RunResult runAny(Object prompt, Toolkit toolkit, List<Object> history, CancelToken cancel,
                             Consumer<List<Object>> onAbort) {
        // §8C: an in-process model's own media (an ACP agent's) reaches RunResult.files.
        List<RunFile> prevFiles = InProcess.AGENT_FILES.get();
        InProcess.AGENT_FILES.set(new ArrayList<>());
        RunInfo[] run = startRun(PENDING_CONVERSATION.get(), prompt);
        PENDING_CONVERSATION.remove();
        try {
            return runAnyInner(prompt, withHarnessTools(run[0], toolkit), history, cancel, onAbort);
        } finally {
            endRun(run);
            InProcess.AGENT_FILES.set(prevFiles);
        }
    }

    private RunResult runAnyInner(Object prompt, Toolkit toolkit, List<Object> history, CancelToken cancel,
                                  Consumer<List<Object>> onAbort) {
        if (cancel == null) {
            Deadline deadline = newDeadline();
            return "anthropic".equals(opts.style)
                    ? runAnthropic(prompt, toolkit, history, deadline, onAbort)
                    : runOpenAI(prompt, toolkit, history, deadline, onAbort);
        }
        cancel.register(Thread.currentThread());
        try {
            Deadline deadline = newDeadline(cancel);
            return "anthropic".equals(opts.style)
                    ? runAnthropic(prompt, toolkit, history, deadline, onAbort)
                    : runOpenAI(prompt, toolkit, history, deadline, onAbort);
        } finally {
            cancel.unregister();
            // A cancel that landed after the run finished must not leak the interrupt flag.
            if (cancel.isCancelled()) Thread.interrupted();
        }
    }

    /**
     * Stateful run: load {@code id}'s transcript, run, save. A run that ends in an error or a
     * cancellation STILL saves (SPEC §8 "Interrupted turns are saved"): the prior transcript, the
     * user prompt and every complete message, each unanswered tool call closed with a synthetic
     * {@code interrupted} error result. The original exception is rethrown unchanged.
     */
    private RunResult statefulRun(Object prompt, Toolkit toolkit, String id, CancelToken cancel) {
        List<Object> history = store.get(id);
        if (history == null) history = new ArrayList<>();
        List<Object>[] partial = new List[1];
        RunResult result;
        try {
            PENDING_CONVERSATION.set(id);
            result = runAny(prompt, toolkit, history, cancel, m -> partial[0] = m);
        } catch (RuntimeException e) {
            saveInterrupted(id, prompt, toolkit, history, partial[0]);
            throw e;
        }
        store.save(id, result.messages);
        result.conversationId = id;
        return result;
    }

    /** Persist an interrupted turn; a failure to save never masks the run's own error. */
    private void saveInterrupted(String id, Object prompt, Toolkit toolkit, List<Object> history,
                                 List<Object> partial) {
        try {
            List<Object> transcript = partial;
            if (transcript == null) {
                // Failed before the loop built its transcript: prior + (system) + user prompt.
                transcript = new ArrayList<>();
                if (history != null && !history.isEmpty()) {
                    transcript.addAll(history);
                } else if (!"anthropic".equals(opts.style)) {
                    String system = system(toolkit);
                    if (!system.isEmpty()) transcript.add(msg("system", system));
                }
                transcript.add(msg("user", seed(prompt)));
            }
            store.save(id, transcript);
        } catch (RuntimeException ignored) {
            // the original error is what the caller must see
        }
    }

    /** Hand the loop's transcript, repaired for interruption, to a stateful caller. */
    private void reportAbort(Consumer<List<Object>> onAbort, List<Object> messages,
                             Map<String, ToolResult> inflight) {
        if (onAbort == null) return;
        try {
            onAbort.accept(interruptedTranscript(messages, inflight));
        } catch (RuntimeException ignored) {
            // never mask the run's own error
        }
    }

    /**
     * The transcript as it stood, with every tool call of the last assistant message that has no
     * result closed — by its finished result when it completed, else a synthetic
     * {@code {isError:true, output:"interrupted: the turn ended before this tool returned. ..."}} — in the active dialect's shape.
     */
    @SuppressWarnings("unchecked")
    private List<Object> interruptedTranscript(List<Object> messages, Map<String, ToolResult> inflight) {
        List<Object> out = new ArrayList<>(messages);
        if (out.isEmpty() || !(out.get(out.size() - 1) instanceof Map<?, ?> last)) return out;
        if (!"assistant".equals(last.get("role"))) {
            // openai: trailing tool messages may already answer part of the last assistant turn.
            if (!"anthropic".equals(opts.style) && "tool".equals(last.get("role"))) {
                return closeOpenAI(out, inflight);
            }
            return out;
        }
        if ("anthropic".equals(opts.style)) {
            if (!(last.get("content") instanceof List<?> blocks)) return out;
            List<Object> results = new ArrayList<>();
            for (Object b : blocks) {
                if (b instanceof Map<?, ?> blk && "tool_use".equals(blk.get("type"))) {
                    String useId = String.valueOf(blk.get("id"));
                    ToolResult r = finishedOrInterrupted(inflight, useId);
                    Map<String, Object> tr = new LinkedHashMap<>();
                    tr.put("type", "tool_result");
                    tr.put("tool_use_id", useId);
                    Object content;
                    try { content = anthropicToolContent(r); } catch (RuntimeException e) { content = r.output(); }
                    tr.put("content", content);
                    tr.put("is_error", r.isError());
                    results.add(tr);
                }
            }
            if (!results.isEmpty()) {
                Map<String, Object> userMsg = new LinkedHashMap<>();
                userMsg.put("role", "user");
                userMsg.put("content", results);
                out.add(userMsg);
            }
            return out;
        }
        return closeOpenAI(out, inflight);
    }

    @SuppressWarnings("unchecked")
    private List<Object> closeOpenAI(List<Object> out, Map<String, ToolResult> inflight) {
        Set<String> answered = new java.util.HashSet<>();
        Map<?, ?> assistant = null;
        for (int i = out.size() - 1; i >= 0; i--) {
            if (!(out.get(i) instanceof Map<?, ?> m)) break;
            if ("tool".equals(m.get("role"))) { answered.add(String.valueOf(m.get("tool_call_id"))); continue; }
            if ("assistant".equals(m.get("role"))) assistant = m;
            break;
        }
        if (assistant == null || !(assistant.get("tool_calls") instanceof List<?> calls)) return out;
        for (Object c : calls) {
            if (!(c instanceof Map<?, ?> call)) continue;
            String callId = String.valueOf(call.get("id"));
            if (answered.contains(callId)) continue;
            ToolResult r = finishedOrInterrupted(inflight, callId);
            Map<String, Object> toolMsg = new LinkedHashMap<>();
            toolMsg.put("role", "tool");
            toolMsg.put("tool_call_id", call.get("id"));
            toolMsg.put("content", openAIToolContent(r));
            out.add(toolMsg);
        }
        return out;
    }

    private static ToolResult finishedOrInterrupted(Map<String, ToolResult> inflight, String id) {
        ToolResult r = inflight.get(id);
        if (r == null || ToolResult.pendingOf(r) != null) return ToolResult.error("interrupted: the turn ended before this tool returned. Whether its side effects happened is unknown. Do not re-run it automatically; check first.");
        return r;
    }

    /**
     * Wait for a turn's tool futures. Interruptible by the run's {@link CancelToken}: a cancel
     * while tools run surfaces as {@link CancelledException} at once (in-flight tool threads are
     * interrupted). Otherwise identical to {@code allOf(...).join()}.
     */
    private static void awaitTools(CompletableFuture<?>[] futures, Deadline deadline, ExecutorService executor) {
        CompletableFuture<Void> all = CompletableFuture.allOf(futures);
        while (true) {
            try {
                all.get();
                return;
            } catch (InterruptedException ie) {
                if (deadline.cancelled()) {
                    executor.shutdownNow();
                    throw new CancelledException("run cancelled");
                }
                all.join();
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException ee) {
                throw new java.util.concurrent.CompletionException(ee.getCause());
            }
        }
    }

    /** The one stream seam both prompt shapes go through. */
    private RunResult streamAny(Object prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent, String id) {
        List<RunFile> prevFiles = InProcess.AGENT_FILES.get();
        InProcess.AGENT_FILES.set(new ArrayList<>());
        RunInfo[] run = startRun(id, prompt);
        try {
            return streamAnyInner(prompt, withHarnessTools(run[0], toolkit), onEvent, id);
        } finally {
            endRun(run);
            InProcess.AGENT_FILES.set(prevFiles);
        }
    }

    private RunResult streamAnyInner(Object prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent, String id) {
        Deadline deadline = newDeadline();
        boolean stateful = id != null && !id.isEmpty();
        List<Object> history = null;
        if (stateful) {
            history = store.get(id);
            if (history == null) history = new ArrayList<>();
        }
        if (!stateful) {
            return "anthropic".equals(opts.style)
                    ? streamAnthropic(prompt, toolkit, onEvent, deadline, history, null)
                    : streamOpenAI(prompt, toolkit, onEvent, deadline, history, null);
        }
        List<Object>[] partial = new List[1];
        Consumer<List<Object>> abort = m -> partial[0] = m;
        RunResult result;
        try {
            result = "anthropic".equals(opts.style)
                ? streamAnthropic(prompt, toolkit, onEvent, deadline, history, abort)
                : streamOpenAI(prompt, toolkit, onEvent, deadline, history, abort);
        } catch (RuntimeException e) {
            saveInterrupted(id, prompt, toolkit, history, partial[0]);
            throw e;
        }
        store.save(id, result.messages);
        result.conversationId = id;
        return result;
    }

    /**
     * §7D cancellation seam: {@link #run(String, Toolkit, List)} with an external
     * {@link CancelToken}. {@code cancel.cancel()} aborts the run — between attempts at minimum,
     * mid-request typically (interruptible send) — and the run throws {@link CancelledException}.
     * See {@link CancelToken} for the full documented contract. A {@code null} token is identical
     * to the plain overload.
     */
    public RunResult run(String prompt, Toolkit toolkit, List<Object> history, CancelToken cancel) {
        return runAny(prompt, toolkit, history, cancel);
    }

    /**
     * §7D cancellation seam: {@link #ask(String, Toolkit, String)} with an external
     * {@link CancelToken}. On cancellation the run throws {@link CancelledException} and the
     * interrupted turn IS persisted (SPEC §8 "Interrupted turns are saved"): the prompt and every
     * complete message, each unanswered tool call closed with an {@code interrupted} error result.
     */
    public RunResult ask(String prompt, Toolkit toolkit, String id, CancelToken cancel) {
        if (cancel == null) return ask(prompt, toolkit, id);
        if (id == null || id.isEmpty()) return run(prompt, toolkit, null, cancel);
        return statefulRun(prompt, toolkit, id, cancel);
    }

    /** A stateful multi-turn conversation that retains history across {@link Conversation#send} calls. */
    public Conversation conversation(Toolkit toolkit) {
        return new Conversation(this, toolkit);
    }

    /**
     * Streaming variant: drive the same agent loop (hooks, tools, telemetry as {@link #run})
     * but deliver incremental events to {@code onEvent} as they happen — text deltas, tool
     * calls/results, usage, and a terminal {@code done} carrying the {@link RunResult}.
     * Returns the same {@link RunResult} for convenience. This is the required Java stream API.
     */
    public RunResult stream(String prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent) {
        return stream(prompt, toolkit, onEvent, null);
    }

    /**
     * Streaming with conversation memory. Like {@link #ask}, a non-null/non-empty {@code id} makes
     * the stream stateful: the thread's transcript is loaded from the {@link ConversationStore} as
     * history before streaming, and the updated transcript is saved back under {@code id} once the
     * terminal {@code done} event has fired. A null/empty {@code id} ⇒ stateless. Mirrors the JS
     * {@code stream(prompt, { id })}.
     */
    public RunResult stream(String prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent, String id) {
        return streamAny(prompt, toolkit, onEvent, id);
    }

    /**
     * Blocking {@link Stream} variant of {@link #stream(String, Toolkit, Consumer)}: collects
     * every event then returns them as a stream. Offered for convenience; the {@link Consumer}
     * form above is the primary (truly incremental) API.
     */
    public Stream<StreamEvent> stream(String prompt, Toolkit toolkit) {
        List<StreamEvent> events = new ArrayList<>();
        stream(prompt, toolkit, events::add);
        return events.stream();
    }

    /**
     * Pick the API key (SPEC §4C, security). An explicit {@code apiKey} is used as-is. Otherwise
     * the key comes from {@code apiKeyEnv}, else ONLY from the env var that belongs to the
     * {@code baseUrl}'s host, so a key is never sent to another provider's host. Any other host
     * needs {@code apiKey} or {@code apiKeyEnv}. The value is never logged.
     */
    String resolveKey() {
        return resolveKey(opts, System::getenv);
    }

    static String resolveKey(Options opts, Function<String, String> env) {
        if (opts.apiKey != null && !opts.apiKey.isEmpty()) return opts.apiKey;
        String envName = opts.apiKeyEnv != null && !opts.apiKeyEnv.isEmpty()
                ? opts.apiKeyEnv : keyEnvForBaseUrl(opts.baseUrl);
        if (envName == null) {
            throw new RuntimeException("No API key: set apiKey or apiKeyEnv (provider env vars are only used for "
                    + "https://api.openai.com, https://api.anthropic.com and https://openrouter.ai, never for \""
                    + opts.baseUrl + "\")");
        }
        String k = env.apply(envName);
        if (k != null && !k.isEmpty()) return k;
        throw new RuntimeException("No API key: set apiKey or " + envName);
    }

    /**
     * One model a provider lists. {@code name} is the provider's display name ({@code ""} when it
     * gives none); {@code contextLength} is the window in tokens when reported (OpenRouter does;
     * OpenAI and Anthropic do not) — 0 = unknown.
     */
    public record ModelInfo(String id, String name, int contextLength) {}

    /**
     * The models a provider offers, for model switching (SPEC §4C). One GET per page, no retries,
     * the same key rules as the client ({@code apiKey}, {@code apiKeyEnv}, or the host's own env
     * var) and {@code opts.httpClient}. openai style: {@code GET {base}/models}; anthropic style:
     * {@code GET {base}/v1/models}, following {@code has_more}/{@code last_id}. Sorted by id.
     */
    @SuppressWarnings("unchecked")
    public static List<ModelInfo> listModels(Options opts) {
        String key = resolveKey(opts, System::getenv);
        HttpClient http = opts.httpClient != null ? opts.httpClient : DefaultHttp.CLIENT;
        String base = opts.baseUrl == null ? "" : opts.baseUrl.replaceAll("/+$", "");
        List<ModelInfo> out = new ArrayList<>();
        if ("anthropic".equals(opts.style)) {
            String endpoint = base.endsWith("/v1") ? base + "/models" : base + "/v1/models";
            String after = "";
            for (int page = 0; page < 100; page++) {
                String u = endpoint + "?limit=1000";
                if (!after.isEmpty()) u += "&after_id=" + java.net.URLEncoder.encode(after, StandardCharsets.UTF_8);
                Map<String, Object> body = getJson(http, u, Map.of("x-api-key", key, "anthropic-version", "2023-06-01"));
                if (body.get("data") instanceof List<?> data) {
                    for (Object o : data) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        out.add(new ModelInfo(String.valueOf(m.get("id")),
                                m.get("display_name") instanceof String s ? s : "", 0));
                    }
                }
                String last = body.get("last_id") instanceof String s ? s : "";
                if (!Boolean.TRUE.equals(body.get("has_more")) || last.isEmpty()) break;
                after = last;
            }
        } else {
            Map<String, Object> body = getJson(http, base + "/models", Map.of("Authorization", "Bearer " + key));
            if (body.get("data") instanceof List<?> data) {
                for (Object o : data) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    out.add(new ModelInfo(String.valueOf(m.get("id")),
                            m.get("name") instanceof String s ? s : "",
                            m.get("context_length") instanceof Number n ? n.intValue() : 0));
                }
            }
        }
        out.sort(java.util.Comparator.comparing(ModelInfo::id));
        return out;
    }

    private static Map<String, Object> getJson(HttpClient http, String url, Map<String, String> headers) {
        HttpRequest.Builder rb = HttpRequest.newBuilder().uri(URI.create(url)).GET();
        for (Map.Entry<String, String> e : headers.entrySet()) rb.header(e.getKey(), e.getValue());
        HttpResponse<String> res;
        try {
            res = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RuntimeException("list models: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancelledException("list models interrupted");
        }
        if (res.statusCode() / 100 != 2) {
            String msg = res.body() == null ? "" : res.body();
            if (msg.length() > 300) msg = msg.substring(0, 300);
            throw new RuntimeException("list models: HTTP " + res.statusCode() + ": " + msg);
        }
        return Json.toMap(res.body());
    }

    /** The env var whose key may be sent to {@code baseUrl}'s host, or {@code null} when none may. */
    static String keyEnvForBaseUrl(String baseUrl) {
        String h = hostOf(baseUrl);
        if (h == null) return null;
        if (h.equals("api.openai.com")) return "OPENAI_API_KEY";
        if (h.equals("api.anthropic.com")) return "ANTHROPIC_API_KEY";
        if (h.equals("openrouter.ai") || h.endsWith(".openrouter.ai")) return "OPENROUTER_API_KEY";
        return null;
    }

    /** The lower-cased host of an https URL; {@code null} for anything else (a provider key is
     * never sent over plain http). */
    static String hostOf(String baseUrl) {
        if (baseUrl == null) return null;
        try {
            URI u = URI.create(baseUrl.trim());
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null) return null;
            return u.getHost().toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * §0.10 system message. ADR 0023: this is the ONE site that made a toolkit-less completion
     * impossible — the skills prompt was dereferenced before anything touched tools, so
     * {@code run(prompt, null)} compiled and then threw NPE. A null toolkit contributes no skills
     * section and no tools; it is NOT an empty toolkit (there is deliberately no
     * {@code Toolkit.empty()} — {@code builtins(false)} already spells "no tools").
     */
    private String system(Toolkit toolkit) {
        if (toolkit != null && toolkit.systemPromptFn() != null) {
            return toolkit.systemPromptFn().apply(opts.systemPrompt == null ? "" : opts.systemPrompt);
        }
        List<String> parts = new ArrayList<>();
        if (opts.systemPrompt != null && !opts.systemPrompt.isEmpty()) parts.add(opts.systemPrompt);
        String sp = toolkit == null ? null : toolkit.skillsPrompt();
        if (sp != null && !sp.isEmpty()) parts.add(sp);
        return String.join("\n\n", parts);
    }

    /** The declared tool list for a run; a null toolkit declares none (ADR 0023). */
    private List<Map<String, Object>> declaredOpenAI(Toolkit toolkit) {
        if (toolkit == null) return new ArrayList<>();
        return opts.toolTiers != null ? Adapters.toOpenAI(requestTools(toolkit)) : toolkit.toOpenAI();
    }

    /** The declared tool list for a run; a null toolkit declares none (ADR 0023). */
    private List<Map<String, Object>> declaredAnthropic(Toolkit toolkit) {
        if (toolkit == null) return new ArrayList<>();
        return opts.toolTiers != null ? Adapters.toAnthropic(requestTools(toolkit)) : toolkit.toAnthropic();
    }

    // ------------------------------------------------------------------
    // Tool tiers (SPEC "Tool tiers") — the plan is built on a toolkit's first
    // request and then frozen, so the tools array never changes mid-session.
    // ------------------------------------------------------------------

    private final Map<Toolkit, ToolTiers.Plan> tierPlans =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private ToolTiers.Plan plan(Toolkit tk) {
        if (opts.toolTiers == null || tk == null) return null;
        synchronized (tierPlans) {
            return tierPlans.computeIfAbsent(tk, k -> ToolTiers.buildPlan(opts.toolTiers, k.tools()));
        }
    }

    /** The frozen tier plan for {@code tk} (built on first use), for a host UI or log: tool name →
     * tier. {@code null} when {@link Options#toolTiers} is not set. */
    public Map<String, ToolTiers.Tier> toolTierPlan(Toolkit tk) {
        ToolTiers.Plan p = plan(tk);
        return p == null ? null : new LinkedHashMap<>(p.tier);
    }

    /** Forget {@code tk}'s plan so the next request rebuilds it — call it at a new session start
     * (e.g. after updating usage stats). Mid-session it breaks the cached prefix. */
    public void resetToolTiers(Toolkit tk) {
        tierPlans.remove(tk);
    }

    /** The tools array for a request: core tools (sorted) then {@code tool_search} and
     * {@code call_tool}. Without tiers it is every tool, as before. */
    List<Tool> requestTools(Toolkit tk) {
        ToolTiers.Plan p = plan(tk);
        if (p == null) return tk.tools();
        List<Tool> out = new ArrayList<>();
        for (String n : p.core) {
            Tool t = tk.get(n);
            if (t != null) out.add(t);
        }
        out.add(p.search);
        out.add(p.call);
        return out;
    }

    /** Stream {@code tool_call} event naming the real tool for a {@code call_tool} call. */
    private StreamEvent callEvent(String id, String name, Map<String, Object> args) {
        StreamEvent ev = StreamEvent.toolCall(id, name, args);
        Unwrapped u = unwrapCall(name, args);
        return u.wrapped() ? ev.viaCallTool(u.name(), u.args()) : ev;
    }

    /** Stream {@code tool_result} event naming the real tool for a {@code call_tool} call. */
    private StreamEvent resultEvent(String id, String name, Map<String, Object> args, ToolResult r) {
        StreamEvent ev = StreamEvent.toolResult(id, name, r.output(), r.isError(), r.parts(), r.metadata());
        Unwrapped u = unwrapCall(name, args);
        return u.wrapped() ? ev.viaCallTool(u.name(), null) : ev;
    }

    /** §8 afterRound: fire the hook, append injections as user messages; true when any appended.
     *  A final round fires only when a turn remains. */
    private boolean roundEnd(List<Object> messages, int turn, boolean fin, String text) {
        if (opts.hooks == null || opts.hooks.afterRound == null) return false;
        if (fin && turn + 1 >= maxTurns()) return false;
        RoundInjection out = opts.hooks.afterRound.apply(new AfterRoundEvent(turn, fin, text, messages));
        boolean added = false;
        if (out != null && out.inject() != null) {
            for (String m : out.inject()) {
                if (m != null && !m.isEmpty()) { messages.add(msg("user", m)); added = true; }
            }
        }
        return added;
    }

    private int maxTurns() {
        return opts.maxTurns != null ? opts.maxTurns : 10;
    }

    private String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** Emit the terminal {@code run} metric event and build the {@link RunResult}. */
    private RunResult endRun(VerifyState vs, String model, long runStart, String text, List<Object> messages,
                             List<ToolCall> toolCalls, int turns, Usage usage) {
        emit(new MetricEvent.Run(model, turns, toolCalls.size(), usage.totalTokens,
                System.currentTimeMillis() - runStart, null));
        return attach(new RunResult(text, messages, toolCalls, turns, usage, model), vs);
    }

    /** §7D/§8 addendum: the run hit its turn cap while the model was still emitting tool calls —
     * a loud limit stop ({@code status="incomplete"}), never a silent {@code "done"}. The partial
     * transcript and tool calls are preserved. */
    private RunResult incompleteRun(VerifyState vs, String model, long runStart, String text, List<Object> messages,
                                    List<ToolCall> toolCalls, int turns, Usage usage) {
        return incompleteRun(vs, "maxTurns", model, runStart, text, messages, toolCalls, turns, usage);
    }

    private RunResult incompleteRun(VerifyState vs, String limit, String model, long runStart, String text,
                                    List<Object> messages, List<ToolCall> toolCalls, int turns, Usage usage) {
        emit(new MetricEvent.Run(model, turns, toolCalls.size(), usage.totalTokens,
                System.currentTimeMillis() - runStart, null));
        return attach(new RunResult(text, messages, toolCalls, turns, usage, model, "incomplete", null,
                limit), vs);
    }

    /** §10: a run halted because a tool suspended and no {@code waitFor} was configured. Returns a
     * {@link RunResult} with {@code status="pending"} and the {@code request} to resume later. */
    private RunResult pendingRun(VerifyState vs, String model, long runStart, Request request, List<Object> messages,
                                 List<ToolCall> toolCalls, int turns, Usage usage) {
        emit(new MetricEvent.Run(model, turns, toolCalls.size(), usage.totalTokens,
                System.currentTimeMillis() - runStart, null));
        return attach(new RunResult(request.prompt(), messages, toolCalls, turns, usage, model,
                "pending", request), vs);
    }

    /** SPEC 8E per-run verify bookkeeping; null when {@link Options#verify} is not set. */
    private static final class VerifyState {
        int retries;
        boolean passed;
        String output = "";
    }

    private VerifyState newVerify() {
        return opts.verify != null ? new VerifyState() : null;
    }

    private static RunResult attach(RunResult r, VerifyState vs) {
        if (vs != null) r.verify = new VerifyReport(vs.passed, vs.retries, vs.output);
        return r;
    }

    private static final int VERIFY_NONE = 0, VERIFY_RETRY = 1, VERIFY_EXHAUSTED = 2;

    /** SPEC 8E: judge a final (no-tool-call) answer. NONE => proceed to done; RETRY => the feedback
     * was appended as a user message, run another turn; EXHAUSTED => stop incomplete/"verify". */
    private int verifyGate(VerifyState vs, List<Object> messages, String text, int turn) {
        if (vs == null) return VERIFY_NONE;
        VerifyResult res;
        try {
            res = opts.verify.apply(new VerifyInput(text, List.copyOf(messages), turn));
            if (res == null) res = new VerifyResult(false, "verify returned no result");
        } catch (CancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            res = new VerifyResult(false, e.getMessage() != null ? e.getMessage() : e.toString());
        }
        vs.output = res.output() == null ? "" : res.output();
        if (res.ok()) { vs.passed = true; return VERIFY_NONE; }
        vs.passed = false;
        int max = opts.maxVerifyRetries != null ? opts.maxVerifyRetries : 3;
        if (vs.retries >= max || turn + 1 >= maxTurns()) return VERIFY_EXHAUSTED;
        vs.retries++;
        messages.add(msg("user", vs.output));
        return VERIFY_RETRY;
    }

    /** Emit a {@code run} error metric event (once, on a thrown run). */
    private void emitRunError(String model, long runStart, List<ToolCall> toolCalls, int turns, Usage usage, RuntimeException e) {
        emit(new MetricEvent.Run(model, turns, toolCalls.size(), usage.totalTokens,
                System.currentTimeMillis() - runStart, e.getMessage() != null ? e.getMessage() : e.toString()));
    }

    // ---- OpenAI-style: POST {baseUrl}/chat/completions ----
    @SuppressWarnings("unchecked")
    private RunResult runOpenAI(Object prompt, Toolkit toolkit, List<Object> history, Deadline deadline,
                                Consumer<List<Object>> onAbort) {
        String key = resolveKey();
        List<Object> messages = new ArrayList<>();
        if (history != null && !history.isEmpty()) {
            // Continuing a conversation: history already carries the system prompt — don't re-add.
            messages.addAll(history);
        } else {
            String system = system(toolkit);
            if (!system.isEmpty()) messages.add(msg("system", system));
        }
        messages.add(msg("user", seed(prompt)));
        List<Map<String, Object>> tools = declaredOpenAI(toolkit);
        List<ToolCall> toolCalls = new ArrayList<>();
        // Finished tool results by call id, so an interrupted turn keeps them (SPEC §8).
        Map<String, ToolResult> inflight = new ConcurrentHashMap<>();
        Usage usage = new Usage();
        int turns = 0;
        long runStart = System.currentTimeMillis();
        VerifyState vs = newVerify();
        String[] lastModel = {opts.model}; // §8: the model of the last model call (reported)
        StopRecovery rec = new StopRecovery(opts.stopRecovery);
        // §8A: tool message -> the synthetic user message spliced in after it on the wire only.
        java.util.IdentityHashMap<Object, Object> relocated = new java.util.IdentityHashMap<>();

        // One virtual-thread executor for the whole run; tool calls in a turn run on it.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Overflow overflow = new Overflow();
            List<Object> send = null;            // LLMOverride.send: this call's messages, never kept
            boolean[] rejectAsked = {false};     // ClientOverrides.onRejected: once per turn
            for (int turn = 0; turn < maxTurns(); turn++) {
                turns++;
                String turnModel = opts.model;
                if (overflow.retrying) {
                    overflow.retrying = false;
                    turnModel = overflow.model;
                } else {
                    send = null;
                    rejectAsked[0] = false;
                    if (opts.hooks != null && opts.hooks.beforeLLM != null) {
                    LLMOverride ov = opts.hooks.beforeLLM.apply(
                            new BeforeLLMEvent(messages, tools, opts.model, turn));
                    if (ov != null && ov.messages() != null) messages = ov.messages();
                    if (ov != null && ov.tools() != null) tools = ov.tools();
                    if (ov != null && ov.model() != null && !ov.model().isEmpty()) turnModel = ov.model();
                    if (ov != null && ov.send() != null) send = ov.send();
                }
                }
                lastModel[0] = turnModel;
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", turnModel);
                body.put("messages", send != null ? emitSend(send) : wireMessages(messages, relocated));
                // §8 Gap 5: omit tools/tool_choice when the effective tool list is empty.
                if (tools != null && !tools.isEmpty()) {
                    body.put("tools", tools);
                    body.put("tool_choice", "auto");
                }
                body = finalizeBody(body);

                String url = stripTrailingSlash(opts.baseUrl) + "/chat/completions";
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Authorization", "Bearer " + key);
                headers.put("Content-Type", "application/json");
                if (opts.headers != null) headers.putAll(opts.headers);

                String[] served = {turnModel};
                Map<String, Object> data;
                try {
                    data = llmCallJson(url, headers, body, deadline, "openai", served);
                } catch (RuntimeException e) {
                    turnModel = served[0];
                    lastModel[0] = turnModel;
                    LLMOverride rej = harnessRejected(e, rejectAsked, send != null ? send : messages, turn);
                    if (rej != null) {
                        if (rej.messages() != null) messages = rej.messages();
                        if (rej.send() != null) send = rej.send();
                        overflow.retrying = true;
                        overflow.model = turnModel;
                        turn--;
                        turns--;
                        continue;
                    }
                    messages = overflow.react(e, messages, tools, turnModel, turn);
                    send = null;
                    turn--;
                    turns--;
                    continue;
                }
                turnModel = served[0];
                lastModel[0] = turnModel;
                overflow.okSince++;
                addUsage(usage, (Map<String, Object>) data.get("usage"), "openai");
                if (opts.hooks != null && opts.hooks.afterLLM != null) {
                    opts.hooks.afterLLM.accept(new AfterLLMEvent(data, turnModel, turn, callUsage(data, "openai")));
                }
                List<Object> choices = (List<Object>) data.get("choices");
                Map<String, Object> message =
                        (Map<String, Object>) ((Map<String, Object>) choices.get(0)).get("message");
                messages.add(message);
                List<Object> calls = (List<Object>) message.get("tool_calls");
                boolean malformed = false;
                if (calls != null) for (Object c : calls) {
                    Map<String, Object> fn = (Map<String, Object>) ((Map<String, Object>) c).get("function");
                    if (fn != null && fn.get("arguments") != null) malformed |= StopRecovery.malformedArgs(String.valueOf(fn.get("arguments")));
                }
                Object msgContent = message.get("content");
                String msgText = msgContent == null ? "" : String.valueOf(msgContent);
                String nudge = rec.decide(turn == maxTurns() - 1, calls != null && !calls.isEmpty(), malformed,
                        "length".equals(((Map<String, Object>) choices.get(0)).get("finish_reason")), msgText);
                if (nudge != null) {
                    if (rec.dropped) messages.remove(messages.size() - 1);
                    messages.add(msg("user", nudge));
                    continue;
                }
                if (calls == null || calls.isEmpty()) {
                    if (roundEnd(messages, turn, true, rec.carry + msgText)) { rec.carry = ""; continue; }
                    int vr = verifyGate(vs, messages, rec.carry + msgText, turn);
                    if (vr == VERIFY_RETRY) { rec.carry = ""; continue; }
                    if (vr == VERIFY_EXHAUSTED) return incompleteRun(vs, "verify", lastModel[0], runStart, rec.carry + msgText,
                            messages, toolCalls, turns, usage);
                    return endRun(vs, lastModel[0], runStart, rec.carry + msgText,
                            messages, toolCalls, turns, usage);
                }
                rec.carry = "";

                // Execute all tool calls in this turn concurrently (true parallel tool calling).
                int n = calls.size();
                Map<String, Object>[] toolMsgs = new Map[n];
                ToolCall[] recorded = new ToolCall[n];
                ToolResult[] results = new ToolResult[n];
                String[] callNames = new String[n];
                Object[] callIds = new Object[n];
                Request[] haltedAt = new Request[n];
                CompletableFuture<Void>[] futures = new CompletableFuture[n];
                ToolScheduler sched = newToolScheduler(deadline, executor);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    Map<String, Object> call = (Map<String, Object>) calls.get(i);
                    Map<String, Object> fn = (Map<String, Object>) call.get("function");
                    String fnName = String.valueOf(fn.get("name"));
                    Map<String, Object> args = Json.parseObjectLoose(
                            fn.get("arguments") == null ? "{}" : String.valueOf(fn.get("arguments")));
                    Object callId = call.get("id");
                    callNames[idx] = fnName;
                    callIds[idx] = callId;
                    final int t = turn;
                    futures[idx] = sched.supplyAsync(callSafe(toolkit, fnName, args),
                            () -> runToolResolved(toolkit, fnName,
                                    args, callId == null ? null : String.valueOf(callId), t, deadline),
                            executor).thenAccept(outcome -> {
                        ToolRun run = outcome.run();
                        haltedAt[idx] = outcome.halted();
                        recorded[idx] = toolCallRecord(fnName, run, callId == null ? null : String.valueOf(callId));
                        results[idx] = run.result();
                        if (!deadline.cancelled()) inflight.put(String.valueOf(callId), run.result());
                        Map<String, Object> toolMsg = new LinkedHashMap<>();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", callId);
                        // §8A: the openai tool message carries `output` plus TEXT parts only.
                        toolMsg.put("content", openAIToolContent(run.result()));
                        toolMsgs[idx] = toolMsg;
                    });
                }
                awaitTools(futures, deadline, executor);

                // Record in tool-call order; on the FIRST durable halt, surface it and stop —
                // deterministic, and the later suspensions' placeholder results never enter the
                // transcript (they re-suspend on resume). Mirrors the streaming path.
                List<Object> relocatedBlocks = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    toolCalls.add(recorded[i]);
                    messages.add(toolMsgs[i]);
                    collectRelocated(relocatedBlocks, callNames[i], callIds[i], results[i]);
                    if (haltedAt[i] != null) {
                        return pendingRun(vs, lastModel[0], runStart, haltedAt[i], messages, toolCalls, turns, usage);
                    }
                }
                // §8A: ONE synthetic user message per assistant turn, in tool-call order, spliced
                // in after the last tool message — on the wire only, never in the transcript.
                if (!relocatedBlocks.isEmpty()) {
                    relocated.put(toolMsgs[n - 1], syntheticUserMessage(relocatedBlocks));
                }
                roundEnd(messages, turn, false, "");
            }
            return incompleteRun(vs, lastModel[0], runStart, lastAssistantText(messages), messages, toolCalls, turns, usage);
        } catch (RuntimeException e) {
            emitRunError(lastModel[0], runStart, toolCalls, turns, usage, e);
            reportAbort(onAbort, messages, inflight);
            throw e;
        } finally {
            executor.shutdown();
        }
    }

    // ---- Anthropic-style: POST {baseUrl}/messages ----
    @SuppressWarnings("unchecked")
    private RunResult runAnthropic(Object prompt, Toolkit toolkit, List<Object> history, Deadline deadline,
                                   Consumer<List<Object>> onAbort) {
        String key = resolveKey();
        String base = stripTrailingSlash(opts.baseUrl);
        String endpoint = base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages";
        String system = system(toolkit);
        List<Object> messages = new ArrayList<>();
        // Anthropic carries the system prompt out-of-band (the `system` field), not in messages,
        // so continuing history just means appending to the prior transcript.
        if (history != null && !history.isEmpty()) messages.addAll(history);
        messages.add(msg("user", seed(prompt)));
        List<Map<String, Object>> tools = declaredAnthropic(toolkit);
        List<ToolCall> toolCalls = new ArrayList<>();
        // Finished tool results by call id, so an interrupted turn keeps them (SPEC §8).
        Map<String, ToolResult> inflight = new ConcurrentHashMap<>();
        Usage usage = new Usage();
        int turns = 0;
        long runStart = System.currentTimeMillis();
        VerifyState vs = newVerify();
        String[] lastModel = {opts.model}; // §8: the model of the last model call (reported)
        StopRecovery rec = new StopRecovery(opts.stopRecovery);

        // One virtual-thread executor for the whole run; tool calls in a turn run on it.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Overflow overflow = new Overflow();
            List<Object> send = null;            // LLMOverride.send: this call's messages, never kept
            boolean[] rejectAsked = {false};     // ClientOverrides.onRejected: once per turn
            for (int turn = 0; turn < maxTurns(); turn++) {
                turns++;
                String turnModel = opts.model;
                if (overflow.retrying) {
                    overflow.retrying = false;
                    turnModel = overflow.model;
                } else {
                    send = null;
                    rejectAsked[0] = false;
                    if (opts.hooks != null && opts.hooks.beforeLLM != null) {
                    LLMOverride ov = opts.hooks.beforeLLM.apply(
                            new BeforeLLMEvent(messages, tools, opts.model, turn));
                    if (ov != null && ov.messages() != null) messages = ov.messages();
                    if (ov != null && ov.tools() != null) tools = ov.tools();
                    if (ov != null && ov.model() != null && !ov.model().isEmpty()) turnModel = ov.model();
                    if (ov != null && ov.send() != null) send = ov.send();
                }
                }
                lastModel[0] = turnModel;
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", turnModel);
                body.put("max_tokens", 4096);
                if (!system.isEmpty()) body.put("system", system);
                body.put("messages", send != null ? emitSend(send) : messages);
                // §8 Gap 5: omit tools when the effective tool list is empty.
                if (tools != null && !tools.isEmpty()) body.put("tools", tools);
                body = finalizeBody(body);

                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("x-api-key", key);
                headers.put("anthropic-version", "2023-06-01");
                headers.put("Content-Type", "application/json");
                if (opts.headers != null) headers.putAll(opts.headers);

                String[] served = {turnModel};
                Map<String, Object> data;
                try {
                    data = llmCallJson(endpoint, headers, body, deadline, "anthropic", served);
                } catch (RuntimeException e) {
                    turnModel = served[0];
                    lastModel[0] = turnModel;
                    LLMOverride rej = harnessRejected(e, rejectAsked, send != null ? send : messages, turn);
                    if (rej != null) {
                        if (rej.messages() != null) messages = rej.messages();
                        if (rej.send() != null) send = rej.send();
                        overflow.retrying = true;
                        overflow.model = turnModel;
                        turn--;
                        turns--;
                        continue;
                    }
                    messages = overflow.react(e, messages, tools, turnModel, turn);
                    send = null;
                    turn--;
                    turns--;
                    continue;
                }
                turnModel = served[0];
                lastModel[0] = turnModel;
                overflow.okSince++;
                addUsage(usage, (Map<String, Object>) data.get("usage"), "anthropic");
                if (opts.hooks != null && opts.hooks.afterLLM != null) {
                    opts.hooks.afterLLM.accept(new AfterLLMEvent(data, turnModel, turn, callUsage(data, "anthropic")));
                }
                List<Object> content = (List<Object>) data.get("content");
                if (content == null) content = new ArrayList<>();
                // §8.x: Anthropic rejects empty text blocks in history; an all-empty reply is not stored
                List<Object> kept = new ArrayList<>();
                for (Object b : content) {
                    Map<String, Object> block = (Map<String, Object>) b;
                    if ("text".equals(block.get("type")) && "".equals(block.get("text"))) continue;
                    kept.add(b);
                }
                boolean appended = !kept.isEmpty();
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", kept);
                if (appended) messages.add(assistant);

                List<Map<String, Object>> uses = new ArrayList<>();
                boolean malformed = false;
                StringBuilder text = new StringBuilder();
                for (Object b : content) {
                    Map<String, Object> block = (Map<String, Object>) b;
                    if ("tool_use".equals(block.get("type"))) {
                        Object in = block.get("input");
                        if (in != null && !(in instanceof Map)) {
                            // §8: input that is not an object is malformed; if it runs, it runs as {}.
                            malformed = true;
                            block.put("input", new LinkedHashMap<String, Object>());
                        }
                        uses.add(block);
                    }
                    if ("text".equals(block.get("type"))) text.append(String.valueOf(block.get("text")));
                }
                String nudge = rec.decide(turn == maxTurns() - 1, !uses.isEmpty(), malformed,
                        "max_tokens".equals(data.get("stop_reason")), text.toString());
                if (nudge != null) {
                    if (rec.dropped && appended) messages.remove(messages.size() - 1);
                    messages.add(msg("user", nudge));
                    continue;
                }
                if (uses.isEmpty()) {
                    if (roundEnd(messages, turn, true, rec.carry + text)) { rec.carry = ""; continue; }
                    int vr = verifyGate(vs, messages, rec.carry + text, turn);
                    if (vr == VERIFY_RETRY) { rec.carry = ""; continue; }
                    if (vr == VERIFY_EXHAUSTED) return incompleteRun(vs, "verify", lastModel[0], runStart, rec.carry + text,
                            messages, toolCalls, turns, usage);
                    return endRun(vs, lastModel[0], runStart, rec.carry + text, messages, toolCalls, turns, usage);
                }
                rec.carry = "";

                // Execute all tool_use blocks in this turn concurrently (true parallel tool calling).
                int n = uses.size();
                Map<String, Object>[] resultBlocks = new Map[n];
                ToolResult[] results = new ToolResult[n];
                ToolCall[] recorded = new ToolCall[n];
                Request[] haltedAt = new Request[n];
                CompletableFuture<Void>[] futures = new CompletableFuture[n];
                ToolScheduler sched = newToolScheduler(deadline, executor);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    Map<String, Object> use = uses.get(i);
                    Map<String, Object> input = (Map<String, Object>) use.get("input");
                    if (input == null) input = new LinkedHashMap<>();
                    final Map<String, Object> useInput = input;
                    String useName = String.valueOf(use.get("name"));
                    Object useId = use.get("id");
                    final int t = turn;
                    futures[idx] = sched.supplyAsync(callSafe(toolkit, useName, useInput),
                            () -> runToolResolved(toolkit, useName, useInput,
                                    useId == null ? null : String.valueOf(useId), t, deadline),
                            executor).thenAccept(outcome -> {
                        ToolRun run = outcome.run();
                        haltedAt[idx] = outcome.halted();
                        recorded[idx] = toolCallRecord(useName, run, useId == null ? null : String.valueOf(useId));
                        results[idx] = run.result();
                        if (!deadline.cancelled()) inflight.put(String.valueOf(useId), run.result());
                        Map<String, Object> tr = new LinkedHashMap<>();
                        tr.put("type", "tool_result");
                        tr.put("tool_use_id", useId);
                        tr.put("is_error", run.result().isError());
                        resultBlocks[idx] = tr;
                    });
                }
                awaitTools(futures, deadline, executor);

                // Record in tool-call order; on the FIRST durable halt, surface it and stop — the
                // later suspensions' placeholder results never enter the transcript (they re-suspend
                // on resume). Mirrors the streaming path.
                List<Object> resultTurn = new ArrayList<>();
                Request halted = null;
                for (int i = 0; i < n; i++) {
                    toolCalls.add(recorded[i]);
                    // §8A: anthropic has a shape for parts INSIDE tool_result — emit natively.
                    // Encoded HERE, on the calling thread, so an unrepresentable part surfaces as
                    // the typed error rather than a CompletionException from the tool stage.
                    resultBlocks[i].put("content", anthropicToolContent(results[i]));
                    resultTurn.add(resultBlocks[i]);
                    if (haltedAt[i] != null) { halted = haltedAt[i]; break; }
                }

                Map<String, Object> userMsg = new LinkedHashMap<>();
                userMsg.put("role", "user");
                userMsg.put("content", resultTurn);
                messages.add(userMsg);
                if (halted != null) {
                    return pendingRun(vs, lastModel[0], runStart, halted, messages, toolCalls, turns, usage);
                }
                roundEnd(messages, turn, false, "");
            }
            return incompleteRun(vs, lastModel[0], runStart, "", messages, toolCalls, turns, usage);
        } catch (RuntimeException e) {
            emitRunError(lastModel[0], runStart, toolCalls, turns, usage, e);
            reportAbort(onAbort, messages, inflight);
            throw e;
        } finally {
            executor.shutdown();
        }
    }

    // ---- Streaming: OpenAI-style (SSE, line-by-line) ----
    @SuppressWarnings("unchecked")
    private RunResult streamOpenAI(Object prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent,
                                   Deadline deadline, List<Object> history,
                                   Consumer<List<Object>> onAbort) {
        String key = resolveKey();
        List<Object> messages = new ArrayList<>();
        if (history != null && !history.isEmpty()) {
            messages.addAll(history);
        } else {
            String system = system(toolkit);
            if (!system.isEmpty()) messages.add(msg("system", system));
        }
        messages.add(msg("user", seed(prompt)));
        List<Map<String, Object>> tools = declaredOpenAI(toolkit);
        List<ToolCall> toolCalls = new ArrayList<>();
        // Finished tool results by call id, so an interrupted turn keeps them (SPEC §8).
        Map<String, ToolResult> inflight = new ConcurrentHashMap<>();
        Usage usage = new Usage();
        int turns = 0;
        long runStart = System.currentTimeMillis();
        VerifyState vs = newVerify();
        String[] lastModel = {opts.model}; // §8: the model of the last model call (reported)
        StopRecovery rec = new StopRecovery(opts.stopRecovery);
        // §8A: tool message -> the synthetic user message spliced in after it on the wire only.
        java.util.IdentityHashMap<Object, Object> relocated = new java.util.IdentityHashMap<>();

        // An in-process streaming model's non-text events (thought, ACP tool narration) reach the
        // consumer through this side channel — never the wire, so the loop never executes them.
        // The shim reads it on this thread, inside http.send.
        InProcess.STREAM_SIDE.set(onEvent);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Overflow overflow = new Overflow();
            List<Object> send = null;            // LLMOverride.send: this call's messages, never kept
            boolean[] rejectAsked = {false};     // ClientOverrides.onRejected: once per turn
            for (int turn = 0; turn < maxTurns(); turn++) {
                turns++;
                String turnModel = opts.model;
                if (overflow.retrying) {
                    overflow.retrying = false;
                    turnModel = overflow.model;
                } else {
                    send = null;
                    rejectAsked[0] = false;
                    if (opts.hooks != null && opts.hooks.beforeLLM != null) {
                    LLMOverride ov = opts.hooks.beforeLLM.apply(new BeforeLLMEvent(messages, tools, opts.model, turn));
                    if (ov != null && ov.messages() != null) messages = ov.messages();
                    if (ov != null && ov.tools() != null) tools = ov.tools();
                    if (ov != null && ov.model() != null && !ov.model().isEmpty()) turnModel = ov.model();
                    if (ov != null && ov.send() != null) send = ov.send();
                }
                }
                lastModel[0] = turnModel;
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", turnModel);
                body.put("messages", send != null ? emitSend(send) : wireMessages(messages, relocated));
                // §8 Gap 5: omit tools/tool_choice when the effective tool list is empty.
                if (tools != null && !tools.isEmpty()) {
                    body.put("tools", tools);
                    body.put("tool_choice", "auto");
                }
                body.put("stream", true);
                Map<String, Object> streamOpts = new LinkedHashMap<>();
                streamOpts.put("include_usage", true);
                body.put("stream_options", streamOpts);
                body = finalizeBody(body);

                String url = stripTrailingSlash(opts.baseUrl) + "/chat/completions";
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Authorization", "Bearer " + key);
                headers.put("Content-Type", "application/json");
                if (opts.headers != null) headers.putAll(opts.headers);

                long t0 = System.currentTimeMillis();
                long beforeP = usage.promptTokens, beforeC = usage.completionTokens;
                long beforeCR = usage.cacheReadTokens, beforeCW = usage.cacheWriteTokens;
                StringBuilder content = new StringBuilder();
                // index -> accumulated tool call (id/name/args assembled across deltas).
                Map<Integer, String[]> acc = new LinkedHashMap<>(); // [id, name, args]
                String[] finish = {""};
                List<Integer> order = new ArrayList<>();
                try {
                    // The JDK HttpClient streams the SSE response as lines — ideal for SSE.
                    String[] served = {turnModel};
                    HttpResponse<Stream<String>> res;
                    try {
                        res = llmSend(url, headers, body, deadline, HttpResponse.BodyHandlers.ofLines(),
                                onEvent, served, (from, to) -> onEvent.accept(StreamEvent.fallback(from, to)));
                    } finally {
                        turnModel = served[0];
                        lastModel[0] = turnModel;
                    }
                    if (res.statusCode() < 200 || res.statusCode() >= 300) {
                        String b = res.body() == null ? "" : res.body().collect(Collectors.joining("\n"));
                        throw providerError(res.statusCode(), b,
                                res.headers().firstValue("retry-after").orElse(null));
                    }
                    try (Stream<String> lines = res.body()) {
                        for (String line : (Iterable<String>) lines::iterator) {
                            if (!line.startsWith("data:")) continue;
                            String payload = line.substring(5).trim();
                            if ("[DONE]".equals(payload)) break;
                            Map<String, Object> j = parseObjOrNull(payload);
                            if (j == null) continue;
                            addUsage(usage, (Map<String, Object>) j.get("usage"), "openai");
                            List<Object> choices = (List<Object>) j.get("choices");
                            if (choices == null || choices.isEmpty()) continue;
                            if (((Map<String, Object>) choices.get(0)).get("finish_reason") instanceof String fr && !fr.isEmpty()) finish[0] = fr;
                            Map<String, Object> delta = (Map<String, Object>) ((Map<String, Object>) choices.get(0)).get("delta");
                            if (delta == null) continue;
                            Object dc = delta.get("content");
                            if (dc instanceof String s && !s.isEmpty()) {
                                content.append(s);
                                onEvent.accept(StreamEvent.text(s));
                            }
                            List<Object> tcs = (List<Object>) delta.get("tool_calls");
                            if (tcs != null) {
                                for (Object o : tcs) {
                                    Map<String, Object> tc = (Map<String, Object>) o;
                                    int index = tc.get("index") instanceof Number n ? n.intValue() : 0;
                                    String[] slot = acc.get(index);
                                    if (slot == null) { slot = new String[]{"", "", ""}; acc.put(index, slot); order.add(index); }
                                    if (tc.get("id") != null) slot[0] = String.valueOf(tc.get("id"));
                                    Map<String, Object> fn = (Map<String, Object>) tc.get("function");
                                    if (fn != null) {
                                        if (fn.get("name") != null) slot[1] += String.valueOf(fn.get("name"));
                                        if (fn.get("arguments") != null) slot[2] += String.valueOf(fn.get("arguments"));
                                    }
                                }
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    emit(new MetricEvent.Llm(turnModel, "error", System.currentTimeMillis() - t0, 0, 0));
                    LLMOverride rej = harnessRejected(e, rejectAsked, send != null ? send : messages, turn);
                    if (rej != null) {
                        if (rej.messages() != null) messages = rej.messages();
                        if (rej.send() != null) send = rej.send();
                        overflow.retrying = true;
                        overflow.model = turnModel;
                        turn--;
                        turns--;
                        continue;
                    }
                    messages = overflow.react(e, messages, tools, turnModel, turn);
                    send = null;
                    turn--;
                    turns--;
                    continue;
                }
                overflow.okSince++;
                emit(new MetricEvent.Llm(turnModel, "ok", System.currentTimeMillis() - t0,
                        usage.promptTokens - beforeP, usage.completionTokens - beforeC,
                        usage.cacheReadTokens - beforeCR, usage.cacheWriteTokens - beforeCW,
                        MetricEvent.cacheShare("openai", usage.promptTokens - beforeP,
                                usage.cacheReadTokens - beforeCR, usage.cacheWriteTokens - beforeCW)));
                if (opts.hooks != null && opts.hooks.afterLLM != null) {
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("streamed", true);
                    resp.put("usage", null);
                    opts.hooks.afterLLM.accept(new AfterLLMEvent(resp, turnModel, turn, streamUsage(usage, beforeP, beforeC, beforeCR, beforeCW)));
                }

                boolean malformed = false;
                for (int index : order) malformed |= StopRecovery.malformedArgs(acc.get(index)[2]);
                String nudge = rec.decide(turn == maxTurns() - 1, !order.isEmpty(), malformed,
                        "length".equals(finish[0]), content.toString());
                if (nudge != null) {
                    if (!rec.dropped) messages.add(msg("assistant", content.toString())); // only a truncated text reply is kept
                    messages.add(msg("user", nudge));
                    continue;
                }
                if (order.isEmpty()) {
                    messages.add(msg("assistant", content.toString()));
                    if (roundEnd(messages, turn, true, rec.carry + content)) { rec.carry = ""; continue; }
                    int vr = verifyGate(vs, messages, rec.carry + content, turn);
                    if (vr == VERIFY_RETRY) { rec.carry = ""; continue; }
                    onEvent.accept(StreamEvent.usage(copyUsage(usage)));
                    if (vr == VERIFY_EXHAUSTED) {
                        RunResult stopped = incompleteRun(vs, "verify", lastModel[0], runStart, rec.carry + content,
                                messages, toolCalls, turns, usage);
                        onEvent.accept(StreamEvent.done(stopped));
                        return stopped;
                    }
                    RunResult done = endRun(vs, lastModel[0], runStart, rec.carry + content, messages, toolCalls, turns, usage);
                    onEvent.accept(StreamEvent.done(done));
                    return done;
                }

                rec.carry = "";
                // Append the assistant message carrying the assembled tool_calls.
                List<Object> assembledCalls = new ArrayList<>();
                for (int index : order) {
                    String[] slot = acc.get(index);
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", slot[1]);
                    fn.put("arguments", slot[2]);
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put("id", slot[0]);
                    call.put("type", "function");
                    call.put("function", fn);
                    assembledCalls.add(call);
                }
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", content.length() == 0 ? null : content.toString());
                assistant.put("tool_calls", assembledCalls);
                messages.add(assistant);

                int n = order.size();
                for (int index : order) {
                    String[] slot = acc.get(index);
                    onEvent.accept(callEvent(slot[0], slot[1], Json.parseObjectLoose(slot[2])));
                }
                ToolRun[] runs = new ToolRun[n];
                CompletableFuture<Void>[] futures = new CompletableFuture[n];
                ToolScheduler sched = newToolScheduler(deadline, executor);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    String[] slot = acc.get(order.get(i));
                    Map<String, Object> args = Json.parseObjectLoose(slot[2]);
                    final int t = turn;
                    futures[idx] = sched.supplyAsync(callSafe(toolkit, slot[1], args),
                            () -> runTool(toolkit, slot[1], args, slot[0], t), executor)
                            .thenAccept(r -> { runs[idx] = r; if (!deadline.cancelled()) inflight.put(slot[0], r.result()); });
                }
                awaitTools(futures, deadline, executor);
                Request halted = null;
                List<Object> relocatedBlocks = new ArrayList<>();
                Map<String, Object> lastToolMsg = null;
                for (int i = 0; i < n; i++) {
                    String[] slot = acc.get(order.get(i));
                    ToolRun r = runs[i];
                    // §10: resolve suspensions sequentially so the pending event ordering is stable.
                    Request req = ToolResult.pendingOf(r.result());
                    if (req != null) {
                        onEvent.accept(StreamEvent.pending(req)); // surface BEFORE waitFor so a channel can push the link
                        Resolved res = resolvePending(toolkit, slot[1], r.args(), req, slot[0], turn, deadline);
                        if (res.halted() != null) halted = res.halted();
                        r = new ToolRun(r.args(), res.result());
                    }
                    toolCalls.add(toolCallRecord(slot[1], r, slot[0]));
                    Map<String, Object> toolMsg = new LinkedHashMap<>();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", slot[0]);
                    // §8A: the openai tool message carries `output` plus TEXT parts only.
                    toolMsg.put("content", openAIToolContent(r.result()));
                    messages.add(toolMsg);
                    lastToolMsg = toolMsg;
                    collectRelocated(relocatedBlocks, slot[1], slot[0], r.result());
                    onEvent.accept(resultEvent(slot[0], slot[1], r.args(), r.result()));
                }
                // §8A: ONE synthetic user message per assistant turn — wire only, never persisted.
                if (!relocatedBlocks.isEmpty() && lastToolMsg != null) {
                    relocated.put(lastToolMsg, syntheticUserMessage(relocatedBlocks));
                }
                if (halted != null) {
                    RunResult done = pendingRun(vs, lastModel[0], runStart, halted, messages, toolCalls, turns, usage);
                    onEvent.accept(StreamEvent.done(done));
                    return done;
                }
                roundEnd(messages, turn, false, "");
            }
            RunResult done = incompleteRun(vs, lastModel[0], runStart, lastAssistantText(messages), messages, toolCalls, turns, usage);
            onEvent.accept(StreamEvent.done(done));
            return done;
        } catch (RuntimeException e) {
            emitRunError(lastModel[0], runStart, toolCalls, turns, usage, e);
            reportAbort(onAbort, messages, inflight);
            throw e;
        } finally {
            executor.shutdown();
            InProcess.STREAM_SIDE.remove();
        }
    }

    // ---- Streaming: Anthropic-style (SSE content_block_* / message_delta) ----
    @SuppressWarnings("unchecked")
    private RunResult streamAnthropic(Object prompt, Toolkit toolkit, Consumer<StreamEvent> onEvent,
                                      Deadline deadline, List<Object> history,
                                   Consumer<List<Object>> onAbort) {
        String key = resolveKey();
        String base = stripTrailingSlash(opts.baseUrl);
        String endpoint = base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages";
        String system = system(toolkit);
        List<Object> messages = new ArrayList<>();
        if (history != null && !history.isEmpty()) messages.addAll(history);
        messages.add(msg("user", seed(prompt)));
        List<Map<String, Object>> tools = declaredAnthropic(toolkit);
        List<ToolCall> toolCalls = new ArrayList<>();
        // Finished tool results by call id, so an interrupted turn keeps them (SPEC §8).
        Map<String, ToolResult> inflight = new ConcurrentHashMap<>();
        Usage usage = new Usage();
        int turns = 0;
        long runStart = System.currentTimeMillis();
        VerifyState vs = newVerify();
        String[] lastModel = {opts.model}; // §8: the model of the last model call (reported)
        StopRecovery rec = new StopRecovery(opts.stopRecovery);

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Overflow overflow = new Overflow();
            List<Object> send = null;            // LLMOverride.send: this call's messages, never kept
            boolean[] rejectAsked = {false};     // ClientOverrides.onRejected: once per turn
            for (int turn = 0; turn < maxTurns(); turn++) {
                turns++;
                String turnModel = opts.model;
                if (overflow.retrying) {
                    overflow.retrying = false;
                    turnModel = overflow.model;
                } else {
                    send = null;
                    rejectAsked[0] = false;
                    if (opts.hooks != null && opts.hooks.beforeLLM != null) {
                    LLMOverride ov = opts.hooks.beforeLLM.apply(new BeforeLLMEvent(messages, tools, opts.model, turn));
                    if (ov != null && ov.messages() != null) messages = ov.messages();
                    if (ov != null && ov.tools() != null) tools = ov.tools();
                    if (ov != null && ov.model() != null && !ov.model().isEmpty()) turnModel = ov.model();
                    if (ov != null && ov.send() != null) send = ov.send();
                }
                }
                lastModel[0] = turnModel;
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", turnModel);
                body.put("max_tokens", 4096);
                if (!system.isEmpty()) body.put("system", system);
                body.put("messages", send != null ? emitSend(send) : messages);
                // §8 Gap 5: omit tools when the effective tool list is empty.
                if (tools != null && !tools.isEmpty()) body.put("tools", tools);
                body.put("stream", true);
                body = finalizeBody(body);

                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("x-api-key", key);
                headers.put("anthropic-version", "2023-06-01");
                headers.put("Content-Type", "application/json");
                if (opts.headers != null) headers.putAll(opts.headers);

                long t0 = System.currentTimeMillis();
                long beforeP = usage.promptTokens, beforeC = usage.completionTokens;
                long beforeCR = usage.cacheReadTokens, beforeCW = usage.cacheWriteTokens;
                // index -> block being assembled: {type, text, id, name, json}
                Map<Integer, Map<String, Object>> blocks = new LinkedHashMap<>();
                List<Integer> order = new ArrayList<>();
                String[] stopReason = {""};
                try {
                    String[] served = {turnModel};
                    HttpResponse<Stream<String>> res;
                    try {
                        res = llmSend(endpoint, headers, body, deadline, HttpResponse.BodyHandlers.ofLines(),
                                onEvent, served, (from, to) -> onEvent.accept(StreamEvent.fallback(from, to)));
                    } finally {
                        turnModel = served[0];
                        lastModel[0] = turnModel;
                    }
                    if (res.statusCode() < 200 || res.statusCode() >= 300) {
                        String b = res.body() == null ? "" : res.body().collect(Collectors.joining("\n"));
                        throw providerError(res.statusCode(), b,
                                res.headers().firstValue("retry-after").orElse(null));
                    }
                    try (Stream<String> lines = res.body()) {
                        for (String line : (Iterable<String>) lines::iterator) {
                            if (!line.startsWith("data:")) continue;
                            Map<String, Object> j = parseObjOrNull(line.substring(5).trim());
                            if (j == null) continue;
                            String type = String.valueOf(j.get("type"));
                            if ("message_start".equals(type)) {
                                Map<String, Object> m = (Map<String, Object>) j.get("message");
                                if (m != null) addUsage(usage, (Map<String, Object>) m.get("usage"), "anthropic");
                            } else if ("content_block_start".equals(type)) {
                                int index = j.get("index") instanceof Number n ? n.intValue() : 0;
                                Map<String, Object> cb = (Map<String, Object>) j.get("content_block");
                                Map<String, Object> b = new LinkedHashMap<>();
                                b.put("type", cb.get("type"));
                                b.put("id", cb.get("id"));
                                b.put("name", cb.get("name"));
                                b.put("text", new StringBuilder());
                                b.put("json", new StringBuilder());
                                blocks.put(index, b);
                                order.add(index);
                            } else if ("content_block_delta".equals(type)) {
                                int index = j.get("index") instanceof Number n ? n.intValue() : 0;
                                Map<String, Object> b = blocks.get(index);
                                if (b == null) continue;
                                Map<String, Object> delta = (Map<String, Object>) j.get("delta");
                                String dtype = String.valueOf(delta.get("type"));
                                if ("text_delta".equals(dtype)) {
                                    String t = String.valueOf(delta.get("text"));
                                    ((StringBuilder) b.get("text")).append(t);
                                    onEvent.accept(StreamEvent.text(t));
                                } else if ("input_json_delta".equals(dtype)) {
                                    ((StringBuilder) b.get("json")).append(String.valueOf(delta.get("partial_json")));
                                }
                            } else if ("message_delta".equals(type)) {
                                Map<String, Object> delta = (Map<String, Object>) j.get("delta");
                                if (delta != null && delta.get("stop_reason") != null) {
                                    stopReason[0] = String.valueOf(delta.get("stop_reason"));
                                }
                                addUsage(usage, (Map<String, Object>) j.get("usage"), "anthropic");
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    emit(new MetricEvent.Llm(turnModel, "error", System.currentTimeMillis() - t0, 0, 0));
                    LLMOverride rej = harnessRejected(e, rejectAsked, send != null ? send : messages, turn);
                    if (rej != null) {
                        if (rej.messages() != null) messages = rej.messages();
                        if (rej.send() != null) send = rej.send();
                        overflow.retrying = true;
                        overflow.model = turnModel;
                        turn--;
                        turns--;
                        continue;
                    }
                    messages = overflow.react(e, messages, tools, turnModel, turn);
                    send = null;
                    turn--;
                    turns--;
                    continue;
                }
                overflow.okSince++;
                emit(new MetricEvent.Llm(turnModel, "ok", System.currentTimeMillis() - t0,
                        usage.promptTokens - beforeP, usage.completionTokens - beforeC,
                        usage.cacheReadTokens - beforeCR, usage.cacheWriteTokens - beforeCW,
                        MetricEvent.cacheShare("anthropic", usage.promptTokens - beforeP,
                                usage.cacheReadTokens - beforeCR, usage.cacheWriteTokens - beforeCW)));
                if (opts.hooks != null && opts.hooks.afterLLM != null) {
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("streamed", true);
                    opts.hooks.afterLLM.accept(new AfterLLMEvent(resp, turnModel, turn, streamUsage(usage, beforeP, beforeC, beforeCR, beforeCW)));
                }

                // Build the assistant content blocks from what we assembled.
                List<Object> content = new ArrayList<>();
                List<Map<String, Object>> uses = new ArrayList<>();
                boolean malformed = false;
                for (int index : order) {
                    Map<String, Object> b = blocks.get(index);
                    if ("tool_use".equals(b.get("type"))) {
                        malformed |= StopRecovery.malformedArgs(b.get("json").toString());
                        Map<String, Object> tu = new LinkedHashMap<>();
                        tu.put("type", "tool_use");
                        tu.put("id", b.get("id"));
                        tu.put("name", b.get("name"));
                        String json = b.get("json").toString();
                        tu.put("input", Json.parseObjectLoose(json.isEmpty() ? "{}" : json));
                        content.add(tu);
                        uses.add(tu);
                    } else if (!b.get("text").toString().isEmpty()) { // §8.x: no empty text blocks in history
                        Map<String, Object> tx = new LinkedHashMap<>();
                        tx.put("type", "text");
                        tx.put("text", b.get("text").toString());
                        content.add(tx);
                    }
                }
                boolean appended = !content.isEmpty(); // §8.x: an all-empty reply is not stored
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", content);
                if (appended) messages.add(assistant);

                StringBuilder text = new StringBuilder();
                for (Object b : content) {
                    Map<String, Object> blk = (Map<String, Object>) b;
                    if ("text".equals(blk.get("type"))) text.append(String.valueOf(blk.get("text")));
                }
                String nudge = rec.decide(turn == maxTurns() - 1, !uses.isEmpty(), malformed,
                        "max_tokens".equals(stopReason[0]), text.toString());
                if (nudge != null) {
                    if (rec.dropped && appended) messages.remove(messages.size() - 1);
                    messages.add(msg("user", nudge));
                    continue;
                }
                if (!"tool_use".equals(stopReason[0]) || uses.isEmpty()) {
                    if (roundEnd(messages, turn, true, rec.carry + text)) { rec.carry = ""; continue; }
                    int vr = verifyGate(vs, messages, rec.carry + text, turn);
                    if (vr == VERIFY_RETRY) { rec.carry = ""; continue; }
                    onEvent.accept(StreamEvent.usage(copyUsage(usage)));
                    if (vr == VERIFY_EXHAUSTED) {
                        RunResult stopped = incompleteRun(vs, "verify", lastModel[0], runStart, rec.carry + text,
                                messages, toolCalls, turns, usage);
                        onEvent.accept(StreamEvent.done(stopped));
                        return stopped;
                    }
                    RunResult done = endRun(vs, lastModel[0], runStart, rec.carry + text, messages, toolCalls, turns, usage);
                    onEvent.accept(StreamEvent.done(done));
                    return done;
                }

                rec.carry = "";
                int n = uses.size();
                for (Map<String, Object> u : uses) {
                    onEvent.accept(callEvent(String.valueOf(u.get("id")), String.valueOf(u.get("name")),
                            (Map<String, Object>) u.get("input")));
                }
                ToolRun[] runs = new ToolRun[n];
                CompletableFuture<Void>[] futures = new CompletableFuture[n];
                ToolScheduler sched = newToolScheduler(deadline, executor);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    Map<String, Object> u = uses.get(i);
                    Map<String, Object> input = (Map<String, Object>) u.get("input");
                    if (input == null) input = new LinkedHashMap<>();
                    final Map<String, Object> in = input;
                    String name = String.valueOf(u.get("name"));
                    String id = String.valueOf(u.get("id"));
                    final int t = turn;
                    futures[idx] = sched.supplyAsync(callSafe(toolkit, name, in),
                            () -> runTool(toolkit, name, in, id, t), executor)
                            .thenAccept(r -> { runs[idx] = r; if (!deadline.cancelled()) inflight.put(id, r.result()); });
                }
                awaitTools(futures, deadline, executor);
                List<Object> results = new ArrayList<>(n);
                Request halted = null;
                for (int i = 0; i < n; i++) {
                    Map<String, Object> u = uses.get(i);
                    ToolRun r = runs[i];
                    String name = String.valueOf(u.get("name"));
                    String id = String.valueOf(u.get("id"));
                    // §10: resolve suspensions sequentially so the pending event ordering is stable.
                    Request req = ToolResult.pendingOf(r.result());
                    if (req != null) {
                        onEvent.accept(StreamEvent.pending(req)); // surface BEFORE waitFor so a channel can push the link
                        Resolved res = resolvePending(toolkit, name, r.args(), req, id, turn, deadline);
                        if (res.halted() != null) halted = res.halted();
                        r = new ToolRun(r.args(), res.result());
                    }
                    toolCalls.add(toolCallRecord(name, r, id));
                    Map<String, Object> tr = new LinkedHashMap<>();
                    tr.put("type", "tool_result");
                    tr.put("tool_use_id", id);
                    // §8A: anthropic has a shape for parts INSIDE tool_result — emit natively.
                    tr.put("content", anthropicToolContent(r.result()));
                    tr.put("is_error", r.result().isError());
                    results.add(tr);
                    onEvent.accept(resultEvent(id, name, r.args(), r.result()));
                }
                Map<String, Object> userMsg = new LinkedHashMap<>();
                userMsg.put("role", "user");
                userMsg.put("content", results);
                messages.add(userMsg);
                if (halted != null) {
                    RunResult done = pendingRun(vs, lastModel[0], runStart, halted, messages, toolCalls, turns, usage);
                    onEvent.accept(StreamEvent.done(done));
                    return done;
                }
                roundEnd(messages, turn, false, "");
            }
            RunResult done = incompleteRun(vs, lastModel[0], runStart, "", messages, toolCalls, turns, usage);
            onEvent.accept(StreamEvent.done(done));
            return done;
        } catch (RuntimeException e) {
            emitRunError(lastModel[0], runStart, toolCalls, turns, usage, e);
            reportAbort(onAbort, messages, inflight);
            throw e;
        } finally {
            executor.shutdown();
        }
    }

    // ------------------------------------------------------------------
    // Prometheus registry (zero-dependency; §8 Observability). In-memory,
    // cumulative, thread-safe. Turns the same MetricEvents `onMetric` sees into
    // counters/histograms and renders the text exposition format by hand. The
    // rendered text is BYTE-IDENTICAL across all ports — see js/src/client.ts.
    // ------------------------------------------------------------------

    /** FIXED across all ports for byte-parity of {@code ..._duration_seconds} histograms. Seconds. */
    private static final double[] DURATION_BUCKETS = {0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60};
    /** {@code le} label strings, pinned to JS {@code String(bucket)} formatting (no trailing {@code .0}). */
    private static final String[] BUCKET_LE = {"0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10", "30", "60"};

    private static final class Hist {
        final long[] counts = new long[DURATION_BUCKETS.length];
        double sum;
        long count;
    }

    private static final class MetricsRegistry {
        private final Map<String, Long> llmRequests = new LinkedHashMap<>();   // labels: model,status
        private final Map<String, Long> llmTokens = new LinkedHashMap<>();     // labels: type
        private final Map<String, Hist> llmDuration = new LinkedHashMap<>();   // labels: model
        private final Map<String, Long> toolCalls = new LinkedHashMap<>();     // labels: tool,source,is_error,pending
        private final Map<String, Hist> toolDuration = new LinkedHashMap<>();  // labels: tool
        private final Map<String, Long> runErrors = new LinkedHashMap<>();     // labels: model

        synchronized void record(MetricEvent ev) {
            if (ev instanceof MetricEvent.Llm e) {
                inc(llmRequests, labelStr(pair("model", e.model()), pair("status", e.status())), 1);
                if ("ok".equals(e.status())) {
                    inc(llmTokens, labelStr(pair("type", "prompt")), e.promptTokens());
                    inc(llmTokens, labelStr(pair("type", "completion")), e.completionTokens());
                    if (e.cacheReadTokens() > 0) inc(llmTokens, labelStr(pair("type", "cache_read")), e.cacheReadTokens());
                    if (e.cacheWriteTokens() > 0) inc(llmTokens, labelStr(pair("type", "cache_write")), e.cacheWriteTokens());
                }
                observe(llmDuration, labelStr(pair("model", e.model())), e.ms() / 1000.0);
            } else if (ev instanceof MetricEvent.Tool e) {
                inc(toolCalls, labelStr(pair("tool", e.tool()), pair("source", e.source()),
                        pair("is_error", String.valueOf(e.isError())), pair("pending", String.valueOf(e.pending()))), 1);
                observe(toolDuration, labelStr(pair("tool", e.tool())), e.ms() / 1000.0);
            } else if (ev instanceof MetricEvent.Run e) {
                if (e.error() != null) inc(runErrors, labelStr(pair("model", e.model())), 1);
            }
        }

        synchronized String render() {
            List<String> out = new ArrayList<>();
            renderCounter(out, "toolnexus_llm_requests_total", "Total LLM requests.", llmRequests);
            renderCounter(out, "toolnexus_llm_tokens_total", "Total tokens, by type.", llmTokens);
            renderHistogram(out, "toolnexus_llm_request_duration_seconds", "LLM request duration in seconds.", llmDuration);
            renderCounter(out, "toolnexus_tool_calls_total", "Total tool calls.", toolCalls);
            renderHistogram(out, "toolnexus_tool_duration_seconds", "Tool execution duration in seconds.", toolDuration);
            renderCounter(out, "toolnexus_run_errors_total", "Total run errors.", runErrors);
            return String.join("\n", out) + "\n";
        }

        private static void renderCounter(List<String> out, String name, String help, Map<String, Long> m) {
            out.add("# HELP " + name + " " + help);
            out.add("# TYPE " + name + " counter");
            List<String> keys = new ArrayList<>(m.keySet());
            keys.sort(null);
            for (String key : keys) {
                out.add(key.isEmpty() ? name + " " + m.get(key) : name + "{" + key + "} " + m.get(key));
            }
        }

        private static void renderHistogram(List<String> out, String name, String help, Map<String, Hist> m) {
            out.add("# HELP " + name + " " + help);
            out.add("# TYPE " + name + " histogram");
            List<String> keys = new ArrayList<>(m.keySet());
            keys.sort(null);
            for (String key : keys) {
                Hist h = m.get(key);
                for (int i = 0; i < DURATION_BUCKETS.length; i++) {
                    out.add(name + "_bucket{" + withLe(key, BUCKET_LE[i]) + "} " + h.counts[i]);
                }
                out.add(name + "_bucket{" + withLe(key, "+Inf") + "} " + h.count);
                out.add(key.isEmpty() ? name + "_sum " + num(h.sum) : name + "_sum{" + key + "} " + num(h.sum));
                out.add(key.isEmpty() ? name + "_count " + h.count : name + "_count{" + key + "} " + h.count);
            }
        }
    }

    private static void inc(Map<String, Long> m, String key, long by) {
        m.merge(key, by, Long::sum);
    }

    private static void observe(Map<String, Hist> m, String key, double seconds) {
        Hist h = m.computeIfAbsent(key, k -> new Hist());
        h.sum += seconds;
        h.count++;
        for (int i = 0; i < DURATION_BUCKETS.length; i++) if (seconds <= DURATION_BUCKETS[i]) h.counts[i]++;
    }

    private record LabelPair(String key, String value) {}

    private static LabelPair pair(String k, String v) { return new LabelPair(k, v); }

    /** Render an ordered list of label pairs to {@code k="v",k="v"} (order is load-bearing for parity). */
    private static String labelStr(LabelPair... pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(pairs[i].key()).append("=\"").append(escapeLabel(pairs[i].value())).append("\"");
        }
        return sb.toString();
    }

    /** Escape a Prometheus label value: backslash, double-quote, newline. */
    private static String escapeLabel(String v) {
        return v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String withLe(String base, String le) {
        return base.isEmpty() ? "le=\"" + le + "\"" : base + ",le=\"" + le + "\"";
    }

    /** Render a metric value: whole numbers as integers (matches JS {@code String(n)}; no {@code .0}). */
    private static String num(double v) {
        if (v == Math.rint(v) && !Double.isInfinite(v)) return Long.toString((long) v);
        return Double.toString(v);
    }

    private static Usage copyUsage(Usage u) {
        Usage c = new Usage();
        c.promptTokens = u.promptTokens;
        c.completionTokens = u.completionTokens;
        c.totalTokens = u.totalTokens;
        c.cacheReadTokens = u.cacheReadTokens;
        c.cacheWriteTokens = u.cacheWriteTokens;
        return c;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseObjOrNull(String s) {
        try {
            Object o = Json.parseLoose(s);
            return o instanceof Map ? (Map<String, Object>) o : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> msg(String role, Object content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    // ------------------------------------------------------------------
    // Resilience: a whole-run monotonic deadline (from timeoutMs) + retry on
    // 429/500/502/503/504/529/IOException with exponential backoff + jitter, honoring Retry-After.
    // Mirrors the JS makeSignal / llmFetch. Timeouts/aborts are never retried.
    // ------------------------------------------------------------------

    private int retries() { return opts.retries != null ? opts.retries : 2; }
    private long retryBaseMs() { return opts.retryBaseMs != null ? opts.retryBaseMs : 500L; }

    /** §8 Resilience: the host's {@code onError}, or the default classifier
     * ({@code retryable ? RETRY : FAIL}) when unset — byte-identical to the pre-change behavior. */
    private Tier classify(ErrorInfo info) {
        return opts.onError != null ? opts.onError.apply(info) : (info.retryable() ? Tier.RETRY : Tier.FAIL);
    }

    /** A run-scoped monotonic deadline (+ optional cancel token). {@code null} timeoutMs => no
     * deadline (deadlineNanos absent); {@code null} cancel => not externally cancellable. */
    private static final class Deadline {
        final Long endNanos; // null = unbounded
        final long timeoutMs;
        final CancelToken cancel; // null = no external cancel
        Deadline(Long endNanos, long timeoutMs, CancelToken cancel) {
            this.endNanos = endNanos;
            this.timeoutMs = timeoutMs;
            this.cancel = cancel;
        }
        boolean bounded() { return endNanos != null; }
        boolean cancelled() { return cancel != null && cancel.isCancelled(); }
        long remainingMs() {
            if (endNanos == null) return Long.MAX_VALUE;
            return (endNanos - System.nanoTime()) / 1_000_000L;
        }
        void check() {
            if (cancelled()) throw new CancelledException("run cancelled");
            if (endNanos != null && System.nanoTime() >= endNanos) {
                throw new TimeoutException(timeoutMessage(timeoutMs));
            }
        }
    }

    /**
     * The one timeout wording. It NAMES THE BUDGET that expired: a caller reading
     * {@code "run timeout after 1ms"} could not tell a run deadline from a cancellation or a
     * socket timeout, which is the half of #92 that is a message defect rather than a shape one.
     */
    static String timeoutMessage(long timeoutMs) {
        return "run timeout after " + timeoutMs + "ms (budget: Options.timeoutMs=" + timeoutMs + ")";
    }

    private Deadline newDeadline() { return newDeadline(null); }

    private Deadline newDeadline(CancelToken cancel) {
        if (opts.timeoutMs == null) return new Deadline(null, 0, cancel);
        return new Deadline(System.nanoTime() + opts.timeoutMs * 1_000_000L, opts.timeoutMs, cancel);
    }

    private HttpRequest buildRequest(String url, Map<String, String> headers,
                                     Map<String, Object> body, Deadline deadline) {
        HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body), StandardCharsets.UTF_8));
        for (Map.Entry<String, String> e : headers.entrySet()) rb.header(e.getKey(), e.getValue());
        // Per-request timeout = remaining run budget (capped > 0); JS sets request timeout from the signal.
        if (deadline.bounded()) {
            long remain = deadline.remainingMs();
            if (remain <= 0) throw new TimeoutException(timeoutMessage(deadline.timeoutMs));
            rb.timeout(Duration.ofMillis(remain));
        }
        return rb.build();
    }

    /**
     * Send with retry on the default retryable statuses + IOException, exponential backoff + jitter, honoring Retry-After.
     * The whole-run {@code deadline} is enforced before/after each attempt; timeouts are not retried.
     */
    private <T> HttpResponse<T> llmSend(String url, Map<String, String> headers,
                                        Map<String, Object> body, Deadline deadline,
                                        HttpResponse.BodyHandler<T> handler) {
        return llmSend(url, headers, body, deadline, handler, (Consumer<StreamEvent>) null);
    }

    /** As above; {@code onRetry} (streaming only, nullable) receives a {@link StreamEvent.Kind#RETRY}
     * event immediately before each retry wait. */
    private <T> HttpResponse<T> llmSend(String url, Map<String, String> headers,
                                        Map<String, Object> body, Deadline deadline,
                                        HttpResponse.BodyHandler<T> handler, Consumer<StreamEvent> onRetry) {
        return llmSend(url, headers, body, deadline, handler, onRetry, null, null);
    }

    private <T> HttpResponse<T> llmSend(String url, Map<String, String> headers,
                                        Map<String, Object> body, Deadline deadline,
                                        HttpResponse.BodyHandler<T> handler, String[] served,
                                        java.util.function.BiConsumer<String, String> onFallback) {
        return llmSend(url, headers, body, deadline, handler, null, served, onFallback);
    }

    /** Environment reader; package-private so tests can simulate the kill switch. */
    static Function<String, String> envLookup = System::getenv;

    /** §8 Resilience: TOOLNEXUS_DISABLE_MODEL_FALLBACK = 1/true (case-insensitive) kills the chain. */
    private static boolean fallbackDisabled() {
        String v = envLookup.apply("TOOLNEXUS_DISABLE_MODEL_FALLBACK");
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
    }

    /** {@code [turnModel, ...fallbackModels]}, skipping empty entries and duplicates. */
    private List<String> modelChain(String turnModel) {
        List<String> chain = new ArrayList<>();
        chain.add(turnModel);
        if (opts.fallbackModels == null || opts.fallbackModels.isEmpty() || fallbackDisabled()) return chain;
        for (String m : opts.fallbackModels) {
            if (m == null || m.isEmpty() || chain.contains(m)) continue;
            chain.add(m);
        }
        return chain;
    }

    /**
     * §8 Resilience fallback chain around the retry helper. {@code served[0]} receives the model
     * that produced the returned response (or the last one tried). {@code onFallback} (stream only)
     * is told {@code (from, to)} before each switch. A switch happens only when the budget was
     * exhausted (no {@code onError} FAIL) and the final status is 503 or 529.
     */
    private <T> HttpResponse<T> llmSend(String url, Map<String, String> headers,
                                        Map<String, Object> body, Deadline deadline,
                                        HttpResponse.BodyHandler<T> handler, Consumer<StreamEvent> onRetry,
                                        String[] served,
                                        java.util.function.BiConsumer<String, String> onFallback) {
        String turnModel = body.get("model") == null ? null : String.valueOf(body.get("model"));
        List<String> chain = turnModel == null ? List.of() : modelChain(turnModel);
        if (served != null) served[0] = turnModel;
        if (chain.size() <= 1) return llmSendOnce(url, headers, body, deadline, handler, null, onRetry);
        Map<String, Object> b = body;
        for (int i = 0; ; i++) {
            if (i > 0) {
                b = new LinkedHashMap<>(body);
                b.put("model", chain.get(i));
            }
            if (served != null) served[0] = chain.get(i);
            boolean[] failed = {false};
            HttpResponse<T> res = llmSendOnce(url, headers, b, deadline, handler, failed, onRetry);
            int st = res.statusCode();
            if (i == chain.size() - 1 || failed[0] || (st != 503 && st != 529)) return res;
            if (res.body() instanceof AutoCloseable c) {
                try { c.close(); } catch (Exception ignored) { /* best effort */ }
            }
            if (onFallback != null) onFallback.accept(chain.get(i), chain.get(i + 1));
        }
    }

    private <T> HttpResponse<T> llmSendOnce(String url, Map<String, String> headers,
                                            Map<String, Object> body, Deadline deadline,
                                            HttpResponse.BodyHandler<T> handler, boolean[] failed,
                                            Consumer<StreamEvent> onRetry) {
        int retries = retries();
        long base = retryBaseMs();
        RuntimeException lastErr = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            deadline.check();
            HttpRequest req = buildRequest(url, headers, body, deadline);
            try {
                HttpResponse<T> res = (http != null ? http : DefaultHttp.CLIENT).send(req, handler);
                int status = res.statusCode();
                if (status >= 200 && status < 300) return res;
                // §8 Resilience: classify EVERY non-2xx (the host may retry a normally-terminal
                // status, or fail a retryable one). A RETRY is still bounded by the budget below.
                boolean retryable = isRetryableStatus(status, opts.retryableStatuses);
                // x-should-retry: a server-sent true/false overrides the default classification.
                String xsr = res.headers().firstValue("x-should-retry").map(String::trim).orElse("");
                if (xsr.equalsIgnoreCase("true")) retryable = true;
                else if (xsr.equalsIgnoreCase("false")) retryable = false;
                Tier tier = classify(new ErrorInfo(null, status, attempt, retryable));
                if (tier == Tier.FAIL && failed != null) failed[0] = true;
                if (tier == Tier.FAIL || attempt == retries) return res; // caller handles non-2xx
                long wait = retryAfterMs(res).orElse((long) (base * Math.pow(2, attempt) + Math.random() * 100));
                if (onRetry != null) onRetry.accept(StreamEvent.retry(attempt + 1, retries, wait, status));
                sleep(wait, deadline);
            } catch (HttpTimeoutException e) {
                throw new TimeoutException(timeoutMessage(deadline.timeoutMs)); // not retried
            } catch (IOException e) {
                lastErr = new RuntimeException("LLM request failed: " + e.getMessage(), e);
                // §8 Resilience: a network throw is retryable=true by default; the host may FAIL it.
                Tier tier = classify(new ErrorInfo(e, 0, attempt, true));
                if (tier == Tier.FAIL || attempt == retries) throw lastErr;
                long wait = (long) (base * Math.pow(2, attempt) + Math.random() * 100);
                if (onRetry != null) onRetry.accept(StreamEvent.retry(attempt + 1, retries, wait, null));
                sleep(wait, deadline);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // §7D: classify by TOKEN STATE, not by the interrupt itself — an external cancel is
                // a CancelledException (never retried, bypasses onError); a stray interrupt stays an error.
                if (deadline.cancelled()) throw new CancelledException("run cancelled");
                throw new RuntimeException("LLM request interrupted", e);
            }
        }
        throw lastErr != null ? lastErr : new RuntimeException("LLM request failed");
    }

    /** ~68 years; the widest whole-second count all seven ports represent exactly. */
    private static final long RETRY_AFTER_MAX_SECONDS = 2147483647L;

    /**
     * Honors {@code Retry-After} only in its delay-seconds form: a run of ASCII digits
     * (RFC 9110 §10.2.3) in 0…2147483647. The {@code \d+} filter was already right about
     * shape but not about range — {@code Long.parseLong} throws {@code NumberFormatException}
     * on a digit string wider than a long, and it threw from inside the retry path, so a
     * server sending an absurd value killed the run instead of being ignored. Fractional,
     * signed, HTTP-date and out-of-range values are not delays we can honor, so the caller
     * falls back to backoff. Zero is a real answer — "retry now" — and is returned as 0.
     *
     * <p>Note {@code \d} is Unicode-aware in Java only under UNICODE_CHARACTER_CLASS, which
     * is off here, so it matches ASCII digits exactly as the other six ports do.
     */
    private static java.util.OptionalLong retryAfterMs(HttpResponse<?> res) {
        return retryAfterDelayMs(res.headers().firstValue("retry-after").orElse(null));
    }

    /** The same rule, applied to a raw header value — so §8B's classifier path reuses this
     * verbatim rather than growing a second retry policy. */
    static java.util.OptionalLong retryAfterDelayMs(String header) {
        return java.util.Optional.ofNullable(header)
                .map(String::trim)
                .filter(s -> s.matches("\\d+"))
                .map(java.math.BigInteger::new) // never throws once the shape is digits-only
                .filter(n -> n.compareTo(java.math.BigInteger.valueOf(RETRY_AFTER_MAX_SECONDS)) <= 0)
                .map(n -> java.util.OptionalLong.of(n.longValueExact() * 1000L))
                .orElse(java.util.OptionalLong.empty());
    }

    /** Sleep {@code ms}, but never past the run deadline (and throw if the deadline is hit). */
    private void sleep(long ms, Deadline deadline) {
        if (ms <= 0) { deadline.check(); return; }
        long capped = deadline.bounded() ? Math.min(ms, Math.max(0, deadline.remainingMs())) : ms;
        try {
            Thread.sleep(Math.max(0, capped));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (deadline.cancelled()) throw new CancelledException("run cancelled");
            throw new RuntimeException("interrupted during backoff", e);
        }
        deadline.check();
    }

    /**
     * One non-streaming LLM call with an {@code llm} metric event (ok/error + per-call tokens + ms).
     * Mirrors JS {@code llmCallJson}: emits an error event and rethrows on failure.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> llmCallJson(String url, Map<String, String> headers,
                                            Map<String, Object> body, Deadline deadline, String style,
                                            String[] served) {
        String[] model = {String.valueOf(body.get("model"))};
        long t0 = System.currentTimeMillis();
        try {
            HttpResponse<String> res = llmSend(url, headers, body, deadline,
                    HttpResponse.BodyHandlers.ofString(), model, null);
            if (served != null) served[0] = model[0];
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw providerError(res.statusCode(), res.body(),
                        res.headers().firstValue("retry-after").orElse(null));
            }
            Map<String, Object> data = Json.toMap(res.body());
            long[] tok = perCall((Map<String, Object>) data.get("usage"), style);
            Usage cu = new Usage();
            addUsage(cu, (Map<String, Object>) data.get("usage"), style);
            emit(new MetricEvent.Llm(model[0], "ok", System.currentTimeMillis() - t0, tok[0], tok[1],
                    cu.cacheReadTokens, cu.cacheWriteTokens,
                    MetricEvent.cacheShare(style, tok[0], cu.cacheReadTokens, cu.cacheWriteTokens)));
            return data;
        } catch (RuntimeException e) {
            if (served != null && model[0] != null) served[0] = model[0];
            emit(new MetricEvent.Llm(model[0], "error", System.currentTimeMillis() - t0, 0, 0));
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private static String lastAssistantText(List<Object> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Object o = messages.get(i);
            if (o instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) o;
                if ("assistant".equals(m.get("role")) && m.get("content") instanceof String) {
                    return (String) m.get("content");
                }
            }
        }
        return "";
    }

    /**
     * Stateful multi-turn conversation (memory). Each {@link #send} continues the same
     * transcript: the system prompt is added once (on the first turn, inside {@link #run}),
     * and prior history is carried forward automatically. Mirrors the JS {@code Conversation}.
     */
    public static final class Conversation {
        private final LlmClient client;
        private final Toolkit toolkit;
        /** Full running transcript (system + user + assistant + tool messages). */
        private List<Object> messages = new ArrayList<>();

        Conversation(LlmClient client, Toolkit toolkit) {
            this.client = client;
            this.toolkit = toolkit;
        }

        /** Send the next user turn; prior history is retained automatically. */
        public RunResult send(String prompt) {
            RunResult result = client.run(prompt, toolkit, messages);
            this.messages = result.messages;
            return result;
        }

        /** §1B multimodal turn: the prompt as content parts, in the caller's order. */
        public RunResult send(List<ContentPart> prompt) {
            RunResult result = client.run(prompt, toolkit, messages);
            this.messages = result.messages;
            return result;
        }

        /** The full running transcript. */
        public List<Object> messages() {
            return messages;
        }

        /** Reset the conversation memory. */
        public void reset() {
            this.messages = new ArrayList<>();
        }
    }
}

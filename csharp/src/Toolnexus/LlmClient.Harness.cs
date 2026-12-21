namespace Toolnexus;

public sealed partial class LlmClient
{
    /// <summary>Private constructor of a harness-layered client (SPEC §8D.1): <paramref name="parent"/>, when set,
    /// lends its transport, store and metrics registry, so layering shares them.</summary>
    private LlmClient(Options opts, IReadOnlyList<IHarness> harnesses, LlmClient? parent, Hooks? hostHooks)
    {
        _opts = opts;
        _harnesses = harnesses;
        _hostHooks = hostHooks;
        _store = parent?._store ?? opts.Store ?? new InMemoryConversationStore();
        _http = parent?._http
            ?? opts.HttpClient
            ?? (opts.HttpHandler != null
                ? new HttpClient(opts.HttpHandler, disposeHandler: false) { Timeout = Timeout.InfiniteTimeSpan }
                : DefaultHttp);
        if (parent != null) _registry = parent._registry;
    }

    /// <summary>The harnesses layered on this client, in application order (empty ⇒ the default loop).</summary>
    public IReadOnlyList<IHarness> Harnesses => _harnesses;

    /// <summary>
    /// Returns a client that runs <paramref name="harness"/> over this one: same transport, store and metrics,
    /// host options intact, the harness's hooks chained after the host's, its prompt applied and its tools added.
    /// The receiver is not modified. Layering several harnesses applies them in call order.
    /// </summary>
    public LlmClient WithHarness(IHarness? harness)
    {
        if (harness == null) return this;
        var hs = _harnesses.Append(harness).ToArray();
        // the host's own hooks: those the client had before any harness chained its own on
        return new LlmClient(ApplyHarness(_opts, harness), hs, this, _harnesses.Count == 0 ? _opts.Hooks : _hostHooks);
    }

    /// <summary>Closes every harness layered on this client (idempotent harnesses make this idempotent). It does
    /// not close toolkits. The first failure is rethrown after all have been closed.</summary>
    public void Close()
    {
        Exception? first = null;
        foreach (var h in _harnesses)
        {
            try { h.Close(); }
            catch (Exception e) { first ??= e; }
        }
        if (first != null) global::System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(first).Throw();
    }

    private Toolkit? WithHarnessTools(Toolkit? tk)
    {
        foreach (var h in _harnesses)
        {
            var o = h is IRunTools rt ? rt.ToolsForRun(tk) : h.Tools(tk);
            if (o != null) tk = o;
        }
        return tk;
    }

    private static int _runSeq;

    /// <summary>
    /// Runs one run / ask / stream: sets the ambient <see cref="RunInfo"/> (hooks and tools of the run reach it through
    /// <see cref="RunInfo.Current"/>) and, with a harness layered on, hands the body a token that is cancelled when the
    /// run returns (after every <see cref="IRunEnder"/> was called, synchronously), even if the caller's never ends.
    /// </summary>
    private async Task<T> InRunAsync<T>(string? conversationId, CancellationToken external, Func<CancellationToken, Task<T>> body)
    {
        var info = new RunInfo(
            $"run-{DateTime.UtcNow.Ticks}-{Interlocked.Increment(ref _runSeq)}",
            conversationId ?? "",
            _opts.Style == "anthropic" ? "anthropic" : "openai",
            _hostHooks);
        RunInfo.Set(info);
        if (_harnesses.Count == 0)
        {
            try { return await body(external).ConfigureAwait(false); }
            finally { RunInfo.Set(null); }
        }
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(external);
        try { return await body(cts.Token).ConfigureAwait(false); }
        finally
        {
            foreach (var h in _harnesses)
                if (h is IRunEnder re)
                {
                    try { re.EndRun(info); }
                    catch { /* a failing harness must not mask the run's own outcome */ }
                }
            try { cts.Cancel(); } catch { /* callbacks that throw */ }
            RunInfo.Set(null);
        }
    }

    /// <summary>Whether a §1B part has a wire form in <paramref name="style"/> ("openai" | "anthropic"), so a harness can
    /// replace an unsupported kind with text instead of failing the call (SPEC §8D.1).</summary>
    public static bool PartSupported(string? style, ContentPart part)
    {
        var s = ContentEmit.StyleOf(style);
        try
        {
            var block = ContentEmit.Encode(part, s); // not validated: the transcript may hold a remote part with no mimeType (as Go does)
            return block != null && block["type"] is string t && ContentEmit.IsAllowedBlock(s, t);
        }
        catch (ContentPart.InvalidPartException) { return false; }
    }

    /// <summary>Merges <paramref name="h"/> into a COPY of <paramref name="opts"/> without overwriting anything the host set.</summary>
    internal static Options ApplyHarness(Options opts, IHarness h)
    {
        var o = opts.CloneOptions();
        o.Hooks = ChainHooks(o.Hooks, h.Hooks());
        o.SystemPrompt = h.Prompt(o.SystemPrompt ?? "");
        var ov = h.ClientOverrides();
        if (ov != null)
        {
            if (ov.DisableCompaction) o.CompactOnOverflow = null;
            if (ov.DisableStopRecovery) o.StopRecovery = false;
            if ((o.MaxTurns ?? 0) == 0 && ov.MaxTurns > 0) o.MaxTurns = ov.MaxTurns;
            if (ov.OnRejected != null)
            {
                var prev = o.HarnessOnRejected;
                var mine = ov.OnRejected;
                o.HarnessOnRejected = prev == null ? mine : ev => prev(ev) ?? mine(ev);
            }
            if (ov.OnMetric != null)
            {
                var host = o.OnMetric;
                var mine = ov.OnMetric;
                o.OnMetric = ev => { host?.Invoke(ev); mine(ev); };
            }
        }
        o.Harness = null;
        o.HarnessName = null;
        o.HarnessConfig = null;
        return o;
    }

    /// <summary>
    /// Composes hook sets in argument order (put the host first): BeforeLLM, BeforeTool and AfterTool run in
    /// sequence, each seeing the previous one's rewrite (a BeforeTool Result short-circuits the rest); AfterLLM
    /// all run; AfterRound injections are concatenated. An exception aborts, as for a single hook. Null sets and
    /// null fields are skipped; the result is null when nothing is set, and a single set passes through unchanged.
    /// </summary>
    public static Hooks? ChainHooks(params Hooks?[] hooks)
    {
        var live = hooks.Where(h => h != null).Select(h => h!).ToList();
        if (live.Count == 0) return null;
        if (live.Count == 1) return live[0];
        var out_ = new Hooks();
        var bl = live.Where(h => h.BeforeLLM != null).Select(h => h.BeforeLLM!).ToList();
        var al = live.Where(h => h.AfterLLM != null).Select(h => h.AfterLLM!).ToList();
        var bt = live.Where(h => h.BeforeTool != null).Select(h => h.BeforeTool!).ToList();
        var at = live.Where(h => h.AfterTool != null).Select(h => h.AfterTool!).ToList();
        var ar = live.Where(h => h.AfterRound != null).Select(h => h.AfterRound!).ToList();
        if (bl.Count > 0)
            out_.BeforeLLM = ev =>
            {
                LLMOverride? merged = null;
                foreach (var f in bl)
                {
                    var ov = f(ev);
                    if (ov == null) continue;
                    merged ??= new LLMOverride();
                    if (ov.Messages != null) { merged = merged with { Messages = ov.Messages }; ev = ev with { Messages = ov.Messages }; }
                    if (ov.Tools != null) { merged = merged with { Tools = ov.Tools }; ev = ev with { Tools = ov.Tools }; }
                    if (!string.IsNullOrEmpty(ov.Model)) { merged = merged with { Model = ov.Model }; ev = ev with { Model = ov.Model! }; }
                    if (ov.Send != null) merged = merged with { Send = ov.Send };
                }
                return merged;
            };
        if (al.Count > 0)
            out_.AfterLLM = ev => { foreach (var f in al) f(ev); };
        if (bt.Count > 0)
            out_.BeforeTool = ev =>
            {
                ToolOverride? merged = null;
                foreach (var f in bt)
                {
                    var ov = f(ev);
                    if (ov == null) continue;
                    merged ??= new ToolOverride();
                    if (ov.Result != null) return merged with { Result = ov.Result };
                    if (ov.Args != null) { merged = merged with { Args = ov.Args }; ev = ev with { Args = ov.Args }; }
                }
                return merged;
            };
        if (at.Count > 0)
            out_.AfterTool = ev =>
            {
                ToolOverride? merged = null;
                foreach (var f in at)
                {
                    var ov = f(ev);
                    if (ov == null) continue;
                    merged ??= new ToolOverride();
                    if (ov.Result != null) { merged = merged with { Result = ov.Result }; ev = ev with { Result = ov.Result }; }
                    if (ov.Args != null) { merged = merged with { Args = ov.Args }; ev = ev with { Args = ov.Args }; }
                }
                return merged;
            };
        if (ar.Count > 0)
            out_.AfterRound = ev =>
            {
                List<string>? inject = null;
                foreach (var f in ar)
                {
                    var inj = f(ev);
                    if (inj == null) continue;
                    inject ??= new List<string>();
                    if (inj.Inject != null) inject.AddRange(inj.Inject);
                }
                return inject == null ? null : new RoundInjection(inject);
            };
        return out_;
    }
}

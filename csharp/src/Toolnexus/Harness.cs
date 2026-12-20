namespace Toolnexus;

/// <summary>
/// The seam between the tool-calling loop and a "harness style" (a small prompt plus a particular tool
/// surface, such as freehand's bash). A style composes with the host: it adds to the host's toolkit,
/// appends to the host's system prompt and chains after the host's hooks; it never replaces any of them.
/// A client with no harness is byte-identical to one built before this seam existed (SPEC §8D.1).
/// </summary>
public interface IHarness
{
    /// <summary>The toolkit the loop runs for this turn: <paramref name="baseToolkit"/> (may be null) plus the
    /// harness's tools, and any replaced or hidden ones. Called once per run: keep it cheap and never mutate
    /// the base.</summary>
    Toolkit? Tools(Toolkit? baseToolkit);

    /// <summary>Receives the host's system prompt ("" when none) and returns the one to use.</summary>
    string Prompt(string basePrompt);

    /// <summary>Hooks chained AFTER the host's (see <see cref="LlmClient.ChainHooks"/>). May be null.</summary>
    LlmClient.Hooks? Hooks();

    /// <summary>Options the harness wants on the client; may be null. A host's explicit budgets always win.</summary>
    ClientOverrides? ClientOverrides();

    /// <summary>Releases what the harness holds. MUST be idempotent.</summary>
    void Close();
}

/// <summary>What a harness may ask of the client. It never overwrites a host budget (MaxTurns, timeouts,
/// retries) and never replaces a host callback.</summary>
public sealed class ClientOverrides
{
    /// <summary>Clears <c>CompactOnOverflow</c> (the style manages its own context).</summary>
    public bool DisableCompaction { get; set; }

    /// <summary>Turns <c>StopRecovery</c> off.</summary>
    public bool DisableStopRecovery { get; set; }

    /// <summary>A suggested turn cap, used ONLY when the host left MaxTurns unset (null or 0).</summary>
    public int MaxTurns { get; set; }

    /// <summary>Chained after the host's <c>OnMetric</c> (host first).</summary>
    public Action<MetricEvent>? OnMetric { get; set; }

    /// <summary>
    /// Offered a provider error (never a context overflow, which stays with <c>CompactOnOverflow</c>) at most
    /// once per turn, before reactive compaction, in every loop (openai/anthropic, streaming or not). A non-null
    /// <see cref="LlmClient.LLMOverride"/> (<c>Messages</c> and/or <c>Send</c>) retries the call with it; null lets
    /// the error take its usual path. Several harnesses chain: the first non-null answer wins (SPEC §8D.1).
    /// </summary>
    public Func<RejectedEvent, LlmClient.LLMOverride?>? OnRejected { get; set; }
}

/// <summary>What <see cref="ClientOverrides.OnRejected"/> receives: the turn, the provider's HTTP status and body, and
/// the messages that were sent (SPEC §8D.1).</summary>
public sealed record RejectedEvent(int Turn, int Status, string Body, List<object?> Messages);

/// <summary>
/// The run a hook or tool is executing in (SPEC §8D.1): set by every run / ask / stream entry point and reachable
/// through <see cref="Current"/> from the hooks and tools of that run (it flows with the async context, not with
/// other threads: capture it where a thread hop begins).
/// </summary>
public sealed class RunInfo
{
    /// <summary>Unique per run.</summary>
    public string Id { get; }

    /// <summary>The ask / stream conversation id, "" when the run has none.</summary>
    public string ConversationId { get; }

    /// <summary>"openai" or "anthropic".</summary>
    public string Style { get; }

    /// <summary>The host's own hooks on the client running this run, before any harness's were chained on; null when none.</summary>
    public LlmClient.Hooks? HostHooks { get; }

    public RunInfo(string id, string conversationId, string style, LlmClient.Hooks? hostHooks)
    {
        Id = id;
        ConversationId = conversationId;
        Style = style;
        HostHooks = hostHooks;
    }

    private static readonly AsyncLocal<RunInfo?> Ambient = new();

    /// <summary>The run the calling code is part of, or null outside a run.</summary>
    public static RunInfo? Current => Ambient.Value;

    public static RunInfo? Set(RunInfo? info)
    {
        var old = Ambient.Value;
        Ambient.Value = info;
        return old;
    }
}

/// <summary>Optional harness interface: when implemented, the client calls this, in the run's async context (see
/// <see cref="RunInfo.Current"/>), instead of <see cref="IHarness.Tools"/> (SPEC §8D.1).</summary>
public interface IRunTools
{
    Toolkit? ToolsForRun(Toolkit? baseToolkit);
}

/// <summary>Optional harness interface: called synchronously when a run (or stream) returns, before control goes back
/// to the caller; the run's cancellation token is cancelled right after (SPEC §8D.1).</summary>
public interface IRunEnder
{
    void EndRun(RunInfo run);
}

/// <summary>One registered harness, for doctor-style listings.</summary>
public sealed record HarnessInfo(string Name, int Api);

/// <summary>Thrown when a harness name is not registered.</summary>
public sealed class UnknownHarnessException : Exception
{
    public string Name { get; }
    public IReadOnlyList<string> Registered { get; }

    public UnknownHarnessException(string name, IReadOnlyList<string> registered)
        : base($"toolnexus: unknown harness \"{name}\" (registered: [{string.Join(" ", registered)}])")
    {
        Name = name;
        Registered = registered;
    }
}

/// <summary>Thrown when a harness is built for another <see cref="HarnessRegistry.Api"/>.</summary>
public sealed class HarnessApiException : Exception
{
    public string Name { get; }
    public int Got { get; }
    public int Want { get; }

    public HarnessApiException(string name, int got, int want)
        : base($"toolnexus: harness \"{name}\" targets harnessApi {got}, this build is {want}")
    {
        Name = name;
        Got = got;
        Want = want;
    }
}

/// <summary>
/// The harness registry (SPEC §8D.1). Adapters register by name with the harnessApi they were built for
/// (there is no import-time init in C#, so each adapter has an explicit idempotent <c>Register()</c>).
/// </summary>
public static class HarnessRegistry
{
    /// <summary>The version of the <see cref="IHarness"/> interface. A harness built for another value is refused.</summary>
    public const int Api = 1;

    /// <summary>Alias of <see cref="Api"/> (the spec calls it harnessApi).</summary>
    public const int HarnessApi = Api;

    private static readonly object Gate = new();
    private static readonly Dictionary<string, (int Api, Func<object?, IHarness> Factory)> Reg = new();

    /// <summary>Registers a harness style under <paramref name="name"/>. <paramref name="api"/> is the
    /// <see cref="Api"/> the adapter was built for; any other value throws <see cref="HarnessApiException"/>.
    /// Registering a name twice replaces the earlier factory.</summary>
    public static void Register(string name, int api, Func<object?, IHarness> factory)
    {
        if (string.IsNullOrEmpty(name) || factory == null)
            throw new ArgumentException("toolnexus: Register needs a name and a factory");
        if (api != Api) throw new HarnessApiException(name, api, Api);
        lock (Gate) Reg[name] = (api, factory);
    }

    /// <summary>Builds the harness registered under <paramref name="name"/> with <paramref name="config"/>.</summary>
    public static IHarness Lookup(string name, object? config = null)
    {
        Func<object?, IHarness>? f;
        lock (Gate) f = Reg.TryGetValue(name, out var e) ? e.Factory : null;
        if (f == null) throw new UnknownHarnessException(name, Names());
        return f(config);
    }

    /// <summary>Lists the registered harnesses (name + harnessApi), sorted by name. Empty ⇒ only the default loop exists.</summary>
    public static IReadOnlyList<HarnessInfo> List()
    {
        lock (Gate)
            return Reg.OrderBy(kv => kv.Key, StringComparer.Ordinal).Select(kv => new HarnessInfo(kv.Key, kv.Value.Api)).ToList();
    }

    /// <summary>Removes a registration (tests).</summary>
    public static bool Unregister(string name)
    {
        lock (Gate) return Reg.Remove(name);
    }

    private static List<string> Names()
    {
        lock (Gate) return Reg.Keys.OrderBy(k => k, StringComparer.Ordinal).ToList();
    }
}

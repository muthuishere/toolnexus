using System.Diagnostics;
using System.Globalization;
using System.Text;

namespace Toolnexus.Harness;

/// <summary>How the freehand prompt joins the host's system prompt.</summary>
public enum PromptMode
{
    /// <summary>Puts the freehand prompt after the host's (default).</summary>
    Append,
    /// <summary>Puts it before the host's.</summary>
    Prepend,
    /// <summary>Discards the host's prompt. Only on explicit opt-in.</summary>
    Replace,
}

/// <summary>One model call's usage as the meter sees it.</summary>
public sealed record MeterUsage(string Model, long ContextTokens, long PromptTokens, long CompletionTokens, long CacheReadTokens, long CacheWriteTokens, double CacheHitShare);

/// <summary>Turns on the per-turn meter line.</summary>
public sealed class MeterOptions
{
    /// <summary>Prices one call in USD; return null when the price is unknown, and the line then says "cost n/a" (never 0).</summary>
    public Func<MeterUsage, double?>? Cost { get; set; }
}

/// <summary>Thrown at creation when the configured shell is not installed.</summary>
public sealed class ShellMissingException : Exception
{
    public string Shell { get; }
    public ShellMissingException(string shell) : base($"toolnexus/freehand: shell \"{shell}\" not found on PATH") { Shell = shell; }
}

/// <summary>
/// The OPT-IN freehand harness style, modelled on Microsoft's FreeHand: a short prompt, a shell tool, and a tool that
/// lets the model prune its own history. It is an <see cref="IHarness"/> adapter: it runs over the HOST's client and the
/// HOST's toolkit, appends to the host's system prompt, chains after the host's hooks, and registers <c>bash</c> as a
/// normal toolkit tool so permission rules, BeforeTool/AfterTool and turn cancellation apply to it.
/// <code>
/// var client = hostClient.WithHarness(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
/// </code>
/// </summary>
public sealed class FreehandHarness : IHarness
{
    /// <summary>The prompt used when <see cref="Options.HideOtherBuiltins"/> makes bash the model's only built-in tool (true FreeHand).</summary>
    public const string OnlyBashPrompt = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

    /// <summary>The default text: it adds bash and history to whatever else the host provides, so it does not claim bash is the only tool.</summary>
    public const string AdapterPrompt = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

    public sealed class Options
    {
        /// <summary>The working directory of bash (null = the process's).</summary>
        public string? Dir { get; set; }

        /// <summary>The command prefix the bash tool runs ("-c"-style); default <c>bash -lc</c>. Windows is unverified: set e.g. <c>cmd /C</c> yourself.</summary>
        public IReadOnlyList<string>? Shell { get; set; }

        /// <summary>Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a normal tool and every host rule still applies.</summary>
        public bool AcknowledgeTrusted { get; set; }

        /// <summary>Overrides the freehand prompt text; <see cref="PromptMode"/> places it (default append).</summary>
        public string? Prompt { get; set; }
        public PromptMode PromptMode { get; set; } = PromptMode.Append;

        /// <summary>Drops the toolkit's other built-in tools (true FreeHand: one tool). MCP tools, skills and custom tools are kept.</summary>
        public bool HideOtherBuiltins { get; set; }

        /// <summary>Batches history drops: they are applied at most once per this many model calls (0 = 4; 1 = next call).</summary>
        public int PruneEveryTurns { get; set; }

        /// <summary>Told which ids were actually stubbed when a batch applies.</summary>
        public Action<PruneEvent>? OnPrune { get; set; }

        /// <summary>When set, adds one line per turn (context used, cache-hit share, cost) built from the previous call's llm metric event.</summary>
        public MeterOptions? Meter { get; set; }

        /// <summary>Leaves the host's CompactOnOverflow and StopRecovery on (by default freehand turns them off: the model manages its own context).</summary>
        public bool KeepHostCompaction { get; set; }

        /// <summary>Suggested when the host set none; a host MaxTurns always wins.</summary>
        public int MaxTurns { get; set; }
    }

    private static int _warned;
    private static readonly string[] DefaultShell = { "bash", "-lc" };

    private readonly Options _o;
    private readonly string[] _shell;
    private readonly History _history;
    private readonly LlmClient.Hooks? _hooks;
    private readonly Meter? _meter;

    /// <summary>Builds the adapter. Throws <see cref="ShellMissingException"/> when the shell is absent.</summary>
    public FreehandHarness(Options? o = null)
    {
        o ??= new Options();
        _o = o;
        _shell = o.Shell is { Count: > 0 } ? o.Shell.ToArray() : DefaultShell;
        if (CodeRuntime.RuntimeConfig.DefaultLookPath(_shell[0]) == null) throw new ShellMissingException(_shell[0]);
        if (!o.AcknowledgeTrusted && Interlocked.Exchange(ref _warned, 1) == 0)
            Console.Error.WriteLine("toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set AcknowledgeTrusted to silence.");
        _history = new History(o.PruneEveryTurns == 0 ? 4 : o.PruneEveryTurns, o.OnPrune);
        var hooks = new List<LlmClient.Hooks?> { _history.Hook() };
        if (o.Meter != null)
        {
            _meter = new Meter(o.Meter.Cost);
            hooks.Add(_meter.Hook());
        }
        _hooks = LlmClient.ChainHooks(hooks.ToArray());
    }

    internal static void ResetWarningForTests() => Interlocked.Exchange(ref _warned, 0);

    /// <summary>Registers this adapter as "freehand" in <see cref="HarnessRegistry"/> (idempotent). The config is a
    /// <see cref="Options"/> or null.</summary>
    public static void Register()
        => HarnessRegistry.Register("freehand", HarnessRegistry.Api, cfg => cfg switch
        {
            null => new FreehandHarness(new Options()),
            Options o => new FreehandHarness(o),
            _ => throw new ArgumentException("toolnexus/freehand: config must be FreehandHarness.Options, got " + cfg.GetType().Name),
        });

    /// <summary>Builds the adapter and layers it on <paramref name="c"/>: the host's client, hooks and prompt intact.</summary>
    public static LlmClient Attach(LlmClient c, Options? o = null) => c.WithHarness(new FreehandHarness(o));

    /// <summary>The building blocks without an adapter: the bash tool for <paramref name="o"/> and the history tool of <paramref name="h"/> (which may be shared with <c>h.Hook()</c>).</summary>
    public static IReadOnlyList<ITool> Tools(Options o, History h)
        => new[] { BashTool(o.Dir, o.Shell is { Count: > 0 } ? o.Shell.ToArray() : DefaultShell, null), h.Tool() };

    /// <summary>The base toolkit (may be null) with bash replacing the builtin bash in place (keeping its hints, so
    /// rules keyed on the name still apply) or added when absent, plus history. The base is not modified.</summary>
    public Toolkit? Tools(Toolkit? baseToolkit)
    {
        var replaced = false;
        var outTk = Toolkit.Map(baseToolkit, t =>
        {
            if (t.Name == "bash")
            {
                replaced = true;
                return BashTool(_o.Dir, _shell, t.Hints);
            }
            if (_o.HideOtherBuiltins && t.Source == "builtin") return null;
            return t;
        });
        if (!replaced) outTk.Register(BashTool(_o.Dir, _shell, null));
        outTk.Register(_history.Tool());
        return outTk;
    }

    public string Prompt(string basePrompt)
    {
        var p = _o.Prompt;
        if (string.IsNullOrEmpty(p)) p = _o.HideOtherBuiltins ? OnlyBashPrompt : AdapterPrompt;
        if (_o.PromptMode == PromptMode.Replace || string.IsNullOrEmpty(basePrompt)) return p;
        if (_o.PromptMode == PromptMode.Prepend) return p + "\n\n" + basePrompt;
        return basePrompt + "\n\n" + p;
    }

    /// <summary>The prune hook, then the meter.</summary>
    public LlmClient.Hooks? Hooks() => _hooks;

    public Toolnexus.ClientOverrides? ClientOverrides() => new Toolnexus.ClientOverrides
    {
        DisableCompaction = !_o.KeepHostCompaction,
        DisableStopRecovery = !_o.KeepHostCompaction,
        MaxTurns = _o.MaxTurns,
        OnMetric = _meter != null ? _meter.Observe : null,
    };

    /// <summary>Idempotent; holds nothing to release.</summary>
    public void Close() { }

    // ---- bash ----

    private static ITool BashTool(string? dir, string[] shell, ToolHints? hints)
        => new CustomTool("bash", "Run a shell command; returns combined stdout/stderr.",
            Shared.Schema(new() { ["command"] = Shared.Typ("string"), ["timeout_seconds"] = Shared.Typ("number") }, "command"), hints,
            async (a, tc) =>
            {
                var secs = 120.0;
                if (a.TryGetValue("timeout_seconds", out var t) && Shared.Number(t) is { } v && v > 0) secs = v;
                var parent = tc?.CancellationToken ?? default;
                return await RunShell(shell, dir, a.TryGetValue("command", out var c) ? Shared.Str(c) : "<nil>", secs, parent).ConfigureAwait(false);
            });

    private static async Task<ToolResult> RunShell(string[] shell, string? dir, string command, double secs, CancellationToken parent)
    {
        var psi = new ProcessStartInfo(shell[0])
        {
            RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = true, UseShellExecute = false,
        };
        foreach (var s in shell.Skip(1)) psi.ArgumentList.Add(s);
        psi.ArgumentList.Add(command);
        if (!string.IsNullOrEmpty(dir)) psi.WorkingDirectory = dir;
        Process p;
        try { p = Process.Start(psi)!; }
        catch (Exception e) { return ToolResult.Ok("\n[exit: " + e.Message + "]"); }
        using (p)
        {
            try { p.StandardInput.Close(); } catch { /* closed */ }
            var sb = new StringBuilder();
            async Task Pump(StreamReader r)
            {
                var buf = new char[4096];
                int n;
                while ((n = await r.ReadAsync(buf, 0, buf.Length).ConfigureAwait(false)) > 0) lock (sb) sb.Append(buf, 0, n);
            }
            var pumps = Task.WhenAll(Pump(p.StandardOutput), Pump(p.StandardError));
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(parent);
            cts.CancelAfter(TimeSpan.FromSeconds(secs));
            var stopped = false;
            try { await p.WaitForExitAsync(cts.Token).ConfigureAwait(false); }
            catch (OperationCanceledException)
            {
                stopped = true;
                // the whole tree: a plain kill of the shell would leave `sleep` holding the pipes
                try { p.Kill(entireProcessTree: true); } catch { /* gone */ }
                await p.WaitForExitAsync().ConfigureAwait(false);
            }
            await Task.WhenAny(pumps, Task.Delay(2000)).ConfigureAwait(false);
            string text; lock (sb) text = sb.ToString();
            if (stopped) return parent.IsCancellationRequested ? ToolResult.Error(text + "\n[cancelled]") : ToolResult.Ok(text + "\n[exit: signal: killed]");
            if (p.ExitCode != 0) return ToolResult.Ok(text + "\n[exit: exit status " + p.ExitCode + "]");
            return ToolResult.Ok(text);
        }
    }

    // ---- meter ----

    /// <summary>Keeps the previous llm call's usage and renders the one-line meter.</summary>
    private sealed class Meter
    {
        private readonly Func<MeterUsage, double?>? _cost;
        private readonly object _mu = new();
        private MeterUsage? _last;

        public Meter(Func<MeterUsage, double?>? cost) { _cost = cost; }

        public void Observe(MetricEvent ev)
        {
            if (ev.Event != "llm" || ev.Status == "error") return;
            long ctx = ev.CacheHitShare > 0 && ev.CacheReadTokens > 0
                ? (long)Math.Round(ev.CacheReadTokens / ev.CacheHitShare, MidpointRounding.AwayFromZero)
                : ev.PromptTokens + ev.CacheWriteTokens;
            var u = new MeterUsage(ev.Model ?? "", ctx, ev.PromptTokens, ev.CompletionTokens, ev.CacheReadTokens, ev.CacheWriteTokens, ev.CacheHitShare);
            lock (_mu) _last = u;
        }

        private string Line()
        {
            MeterUsage? u;
            lock (_mu) u = _last;
            if (u == null) return "";
            var cache = u.CacheReadTokens + u.CacheWriteTokens > 0 ? (u.CacheHitShare * 100).ToString("F0", CultureInfo.InvariantCulture) + "%" : "n/a";
            var cost = "n/a";
            if (_cost?.Invoke(u) is { } usd) cost = "$" + usd.ToString("F4", CultureInfo.InvariantCulture);
            return $"[meter] context {HumanTokens(u.ContextTokens)} tokens | cache hit {cache} | cost {cost}";
        }

        private static string HumanTokens(long n)
        {
            if (n >= 1000)
            {
                var s = (n / 1000.0).ToString("F1", CultureInfo.InvariantCulture);
                if (s.EndsWith(".0", StringComparison.Ordinal)) s = s[..^2];
                return s + "k";
            }
            return n.ToString(CultureInfo.InvariantCulture);
        }

        /// <summary>Appends the meter line as a trailing user message of the outgoing request only (never stored), so the
        /// cached prefix is untouched. Nothing is added before the first call has reported usage.</summary>
        public LlmClient.Hooks Hook() => new()
        {
            BeforeLLM = ev =>
            {
                var line = Line();
                if (line.Length == 0) return null;
                var outp = new List<object?>(ev.Messages) { new Dictionary<string, object?> { ["role"] = "user", ["content"] = line } };
                return new LlmClient.LLMOverride(Messages: outp);
            },
        };
    }
}

using System.Diagnostics;
using System.Globalization;
using System.Text;

namespace Toolnexus.Harness;

/// <summary>How the freehand prompt joins the host's system prompt.</summary>
public enum PromptMode
{
    /// <summary>After the host's prompt (default).</summary>
    Append,
    /// <summary>Before the host's prompt.</summary>
    Prepend,
    /// <summary>Discard the host's prompt. Only on explicit opt-in.</summary>
    Replace,
}

/// <summary>One model call's usage as the meter sees it. <see cref="Turn"/> and <see cref="Line"/> are set on the value
/// <see cref="FreehandHarness.Options.OnMeter"/> receives.</summary>
public sealed record MeterUsage(string Model, long ContextTokens, long PromptTokens, long CompletionTokens, long CacheReadTokens, long CacheWriteTokens, double CacheHitShare, int Turn = 0, string Line = "");

/// <summary>Configures the KeepTools (0.32) meter line. Deprecated: the default surface always meters; use
/// <see cref="FreehandHarness.Options.Cost"/> for prices.</summary>
public sealed class MeterOptions
{
    /// <summary>Prices one call; null when the price is unknown.</summary>
    public Func<MeterUsage, double?>? Cost { get; set; }
}

/// <summary>What happened to a model edit of transcript.json (<see cref="FreehandHarness.Options.OnTranscriptEdit"/>).</summary>
/// <param name="Turn">The number of model calls made so far in the conversation.</param>
/// <param name="When">"before-call", "after-round" or "rejected".</param>
/// <param name="Result">"adopted", "refused" or "rolled back".</param>
/// <param name="Reason">Why a file was refused.</param>
public sealed record TranscriptEdit(int Turn, string When, int ItemsBefore, int ItemsAfter, int BytesBefore, int BytesAfter, string Result, string Reason = "");

/// <summary>Thrown at creation when the configured shell is not installed.</summary>
public sealed class ShellMissingException : Exception
{
    public string Shell { get; }
    public ShellMissingException(string shell) : base($"toolnexus/freehand: shell \"{shell}\" not found on PATH") { Shell = shell; }
}

/// <summary>
/// The OPT-IN freehand harness style, modelled on Microsoft's FreeHand (MIT, https://github.com/microsoft/FreeHand): the
/// model gets a shell, its own context and a meter, and decides everything else (SPEC §8D freehand).
///
/// <para>It is an <see cref="IHarness"/> adapter: it runs over the HOST's client and toolkit, appends to the host's
/// system prompt, chains after the host's hooks, and registers <c>bash</c> as a normal toolkit tool so permission rules,
/// BeforeTool/AfterTool and cancellation apply to it. By default the model sees exactly one tool, bash (plus relay
/// tools). Every other host tool stays callable from bash through <c>tn-tool list [PREFIX] | help NAME | call NAME
/// '&lt;json&gt;'</c>, gated by the host's hooks like a model call. The model's context is the file
/// <c>&lt;stateDir&gt;/transcript.json</c>: the harness writes it after every turn, and when the model edits it with bash
/// the edited version is what is sent next. The host's conversation store keeps the unedited messages.
/// <see cref="Options.KeepTools"/> restores the 0.32 surface.</para>
///
/// <code>
/// var client = hostClient.WithHarness(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
/// </code>
/// </summary>
public sealed partial class FreehandHarness : IHarness, IRunTools, IRunEnder, IDisposable
{
    /// <summary>The only placeholder of the system prompt.</summary>
    public const string TranscriptPlaceholder = "{transcript_path}";

    /// <summary>The pinned freehand system prompt (SPEC §8D, byte-pinned). It never varies with the toolkit; <see cref="TranscriptPlaceholder"/> is replaced per run.</summary>
    public const string SystemPrompt = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.";

    /// <summary>Added after the third paragraph with <see cref="Options.KeepHistoryTool"/>.</summary>
    public const string HistorySentence = "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.";

    /// <summary><see cref="SystemPrompt"/> with <see cref="HistorySentence"/> (KeepHistoryTool).</summary>
    public const string SystemPromptWithHistory = "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can.\n\nTool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later.\n\nYour context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn.\n\nYour context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results.\n\nAfter every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where.";

    /// <summary>The KeepTools prompt when HideOtherBuiltins makes bash the model's only built-in tool (the 0.32 text, unchanged).</summary>
    public const string OnlyBashPrompt = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

    /// <summary>The KeepTools prompt: it adds bash and history to whatever else the host provides (the 0.32 text, unchanged).</summary>
    public const string AdapterPrompt = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

    /// <summary>The description of the bash tool on the default surface.</summary>
    public const string BashDescription = "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later.";

    internal const string BashLegacyDescription = "Run a shell command; returns combined stdout/stderr.";

    /// <summary>First line of the skills section of the context block.</summary>
    public const string SkillsHeader = "Skills (read a skill's SKILL.md when a task matches):";

    /// <summary>First line of the attachments section of the context block.</summary>
    public const string AttachmentsHeader = "Attachments (files on disk, open them from bash):";

    /// <summary>The notice a bare <c>new FreehandHarness()</c> prints once when no <see cref="Options.Hooks"/> is set.</summary>
    public const string HooksNotice = "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated";

    /// <summary>Defaults (SPEC §8D).</summary>
    public const int DefaultTimeoutS = 120;
    public const int DefaultToolOutputMaxChars = 40000;
    public const long DefaultImageMaxBytes = 20L << 20;

    public sealed class Options
    {
        /// <summary>Working directory of bash ("" or null = the process's).</summary>
        public string? Dir { get; set; }

        /// <summary>The command prefix the bash tool runs ("-c"-style); default <c>bash -lc</c>. It may run commands elsewhere
        /// (<c>docker exec -i c bash -lc</c>); then set <see cref="TranscriptPathInShell"/>.</summary>
        public IReadOnlyList<string>? Shell { get; set; }

        /// <summary>Silences the one-time trusted-mode warning. It does NOT bypass any gate. It does not silence the separate
        /// <see cref="HooksNotice"/>.</summary>
        public bool AcknowledgeTrusted { get; set; }

        /// <summary>Replaces the pinned system prompt (it may use <see cref="TranscriptPlaceholder"/>); <see cref="PromptMode"/> places it.</summary>
        public string? Prompt { get; set; }

        public PromptMode PromptMode { get; set; } = PromptMode.Append;

        /// <summary>Restores the 0.32 surface: every host tool stays a model tool, bash replaces the builtin bash, history is
        /// added, no tn-tool bridge, no transcript file.</summary>
        public bool KeepTools { get; set; }

        /// <summary>Adds the history tool (<c>drop=[call ids]</c>) to the one-tool surface, and its sentence to the prompt.</summary>
        public bool KeepHistoryTool { get; set; }

        /// <summary>Names host tools (builtin or not) that stay model tools beside bash on the default surface: offered as
        /// they are, not bridged, not counted in the tools line. Unknown names, "bash" and "history" are ignored; KeepTools ignores it.</summary>
        public IReadOnlyList<string>? ModelTools { get; set; }

        /// <summary>Drops the toolkit's other built-in tools under KeepTools. Deprecated: the default surface already drops them.</summary>
        public bool HideOtherBuiltins { get; set; }

        /// <summary>Gate calls made through tn-tool (BeforeTool, then the tool, then AfterTool; ids "bashCallId.n", ParentId the
        /// bash call id). By default a run's tn-tool calls pass the host hooks of the client running it
        /// (<see cref="RunInfo.HostHooks"/>), however the adapter was layered; a non-null value overrides them. With neither,
        /// tn-tool calls run directly.</summary>
        public LlmClient.Hooks? Hooks { get; set; }

        public int PruneEveryTurns { get; set; }
        public Action<PruneEvent>? OnPrune { get; set; }

        /// <summary>The 0.32 meter (KeepTools only).</summary>
        public MeterOptions? Meter { get; set; }

        /// <summary>Keeps the host's stop recovery on (the C# client has no threshold compaction; its reactive overflow
        /// compaction stays on either way).</summary>
        public bool KeepHostCompaction { get; set; }

        /// <summary>A suggested turn cap, used only when the host left MaxTurns unset.</summary>
        public int MaxTurns { get; set; }

        /// <summary>Where transcript.json, blobs and outputs live. Default: a private per-run directory under the OS temp dir,
        /// removed on Close. A host-supplied one is used as given (a subdirectory per conversation id when known), kept on
        /// Close, and a resumed conversation continues from its files.</summary>
        public string? StateDir { get; set; }

        /// <summary>Seconds before a bash command is killed (default 120).</summary>
        public int DefaultTimeoutS { get; set; }

        /// <summary>Output longer than this many code points is cut in the middle (unset = 40000; negative = no cap).</summary>
        public int ToolOutputMaxChars { get; set; }

        /// <summary>Largest image the model may add by path (default 20 MiB).</summary>
        public long ImageMaxBytes { get; set; }

        /// <summary>Turns the per-turn meter note off.</summary>
        public bool NoMeter { get; set; }

        /// <summary>Prices one call for the meter; null when unknown (unknown is never shown as zero).</summary>
        public Func<MeterUsage, double?>? Cost { get; set; }

        /// <summary>The model's context window, shown as " / W" in the meter when &gt; 0.</summary>
        public int ContextWindow { get; set; }

        public Action<MeterUsage>? OnMeter { get; set; }
        public Action<TranscriptEdit>? OnTranscriptEdit { get; set; }

        /// <summary>Glob patterns of environment variables removed from bash's environment.</summary>
        public IReadOnlyList<string>? ExcludeEnv { get; set; }

        /// <summary>Overrides the transcript path shown in the prompt (for a Shell that runs elsewhere).</summary>
        public string? TranscriptPathInShell { get; set; }
    }

    private static int _warned;
    private static int _hooksWarned;
    private static readonly string[] DefaultShell = { "bash", "-lc" };

    /// <summary>Where one-time notices go (Console.Error when null); tests capture them.</summary>
    internal static TextWriter? WarnOutput;
    private static TextWriter Warn => WarnOutput ?? Console.Error;

    internal static void ResetWarningForTests()
    {
        Interlocked.Exchange(ref _warned, 0);
        Interlocked.Exchange(ref _hooksWarned, 0);
    }

    private readonly Options _o;
    private readonly string[] _shell;
    private readonly History _history;
    private readonly LlmClient.Hooks? _hooks;
    private readonly Meter? _meter; // KeepTools only
    private readonly object _mu = new();
    private Bridge? _bridge;
    private Exception? _bridgeErr; // set once the bridge failed to start
    private long _seq;             // numbers bridged calls (<parent>.<n>), per adapter
    private int _fallbackWarned;
    private int _stateWarned;
    private readonly Dictionary<string, RunState> _runs = new();
    private readonly Dictionary<string, int> _busy = new(); // state dirs in use by live runs
    private string _tempRoot = "";

    /// <summary>Builds the adapter. Throws <see cref="ShellMissingException"/> when the shell is absent. A bare construction
    /// without <see cref="Options.Hooks"/> prints <see cref="HooksNotice"/> once per process.</summary>
    public FreehandHarness(Options? o = null) : this(o, true) { }

    /// <summary>For tests: an adapter for <paramref name="shell"/> with no shell lookup and no notices.</summary>
    internal FreehandHarness(Options o, string[] shell)
    {
        _o = o;
        _shell = shell;
        _history = new History(o.PruneEveryTurns == 0 ? 4 : o.PruneEveryTurns, o.OnPrune);
        _hooks = o.KeepTools ? null : TranscriptHooks();
    }

    private FreehandHarness(Options? o, bool notice)
    {
        o ??= new Options();
        _o = o;
        _shell = o.Shell is { Count: > 0 } ? o.Shell.ToArray() : DefaultShell;
        if (CodeRuntime.RuntimeConfig.DefaultLookPath(_shell[0]) == null) throw new ShellMissingException(_shell[0]);
        _history = new History(o.PruneEveryTurns == 0 ? 4 : o.PruneEveryTurns, o.OnPrune);
        if (o.KeepTools)
        {
            var hooks = new List<LlmClient.Hooks?> { _history.Hook() };
            if (o.Meter != null)
            {
                _meter = new Meter(o.Meter.Cost);
                hooks.Add(_meter.Hook());
            }
            _hooks = LlmClient.ChainHooks(hooks.ToArray());
        }
        else _hooks = TranscriptHooks();
        if (!o.AcknowledgeTrusted && Interlocked.Exchange(ref _warned, 1) == 0)
            Warn.WriteLine("toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set AcknowledgeTrusted to silence.");
        if (notice && !o.KeepTools && o.Hooks == null && Interlocked.Exchange(ref _hooksWarned, 1) == 0)
            Warn.WriteLine(HooksNotice);
    }

    public static void Register()
        => HarnessRegistry.Register("freehand", HarnessRegistry.Api, cfg => cfg switch
        {
            null => new FreehandHarness(new Options()),
            Options o => new FreehandHarness(o),
            _ => throw new ArgumentException("toolnexus/freehand: config must be FreehandHarness.Options, got " + cfg.GetType().Name),
        });

    /// <summary>Builds the adapter and layers it on <paramref name="c"/>: the host's client, hooks and prompt intact. The
    /// run's tn-tool calls pass the hooks of <paramref name="c"/> unless <see cref="Options.Hooks"/> is set.</summary>
    public static LlmClient Attach(LlmClient c, Options? o = null) => c.WithHarness(new FreehandHarness(o, false));

    // ---------------------------------------------------------------- the surface

    /// <summary>The tools of the 0.32 surface (bash + history) for <paramref name="o"/>.</summary>
    public static IReadOnlyList<ITool> Tools(Options o, History h)
        => new[] { LegacyBashTool(o.Dir, o.Shell is { Count: > 0 } ? o.Shell.ToArray() : DefaultShell, null), h.Tool() };

    private LlmClient.Hooks? BridgeHooks(RunInfo? run) => _o.Hooks ?? run?.HostHooks;

    /// <summary>The path of the directory the bridge lives in ("" before the first bridged run). For tests and diagnostics.</summary>
    public string BridgeDir
    {
        get { lock (_mu) return _bridge?.Dir ?? ""; }
    }

    private static bool PosixShell(string prog) => Path.GetFileName(prog) is "bash" or "sh" or "dash" or "zsh" or "ksh" or "ash" or "busybox";

    public Toolkit? Tools(Toolkit? baseToolkit) => ToolsForRun(baseToolkit);

    public Toolkit? ToolsForRun(Toolkit? baseToolkit)
    {
        if (_o.KeepTools) return KeepToolsOf(baseToolkit);
        ToolHints? bashHints = null;
        var relays = new List<ITool>();
        var bridged = new List<ITool>();
        var kept = new List<ITool>();
        foreach (var t in baseToolkit?.Tools() ?? new List<ITool>())
        {
            if (KeepModelTool(t.Name)) kept.Add(t);
            else if (t.Name == "bash") bashHints = t.Hints; // replaced in place, keeping its hints (rules keyed on the name still apply)
            else if (t.Source == "relay") relays.Add(t);
            else if (t.Source == "builtin") { /* dropped: bash replaces them, the rest are reachable by name from the shell */ }
            else bridged.Add(t);
        }
        Bridge? br = null;
        ToolSet? set = null;
        var fellBack = false;
        if (bridged.Count > 0)
        {
            try
            {
                br = EnsureBridge();
                set = new ToolSet(baseToolkit, bridged);
            }
            catch (Exception e)
            {
                if (Interlocked.Exchange(ref _fallbackWarned, 1) == 0)
                    Warn.WriteLine($"toolnexus/freehand: {e.Message}; offering the host tools as model tools (KeepTools) instead");
                fellBack = true;
            }
        }
        var st = AttachRun(baseToolkit, set, fellBack);
        if (fellBack) return FallbackTools(baseToolkit);
        var outTk = Toolkit.Map(baseToolkit, _ => null);
        outTk.Register(BashTool(br, set, bashHints));
        if (_o.KeepHistoryTool) outTk.Register(_history.Tool());
        outTk.Register(kept.ToArray());
        outTk.Register(relays.ToArray());
        var path = _o.TranscriptPathInShell ?? "";
        if (path == "" && st != null) path = st.TranscriptPath;
        outTk.SetSystemPrompt(system => path == "" ? system : system.Replace(TranscriptPlaceholder, path, StringComparison.Ordinal));
        return outTk;
    }

    private bool KeepModelTool(string name)
        => name is not ("bash" or "history") && _o.ModelTools != null && _o.ModelTools.Contains(name);

    /// <summary>The bridge cannot start: offer the 0.32 surface and prompt instead (one warning).</summary>
    private Toolkit FallbackTools(Toolkit? baseToolkit)
    {
        var outTk = KeepToolsOf(baseToolkit);
        var core = CoreText();
        var keep = _o.Prompt;
        if (string.IsNullOrEmpty(keep)) keep = _o.HideOtherBuiltins ? OnlyBashPrompt : AdapterPrompt;
        var catalog = baseToolkit?.SkillsPrompt() ?? "";
        var mode = _o.PromptMode;
        return outTk.SetSystemPrompt(system =>
        {
            system = SwapCore(system, core, keep, mode);
            if (catalog == "") return system;
            return system == "" ? catalog : system + "\n\n" + catalog;
        });
    }

    /// <summary>Replaces the freehand core text the client's system prompt carries by <paramref name="repl"/>.</summary>
    internal static string SwapCore(string system, string core, string repl, PromptMode mode)
    {
        if (core == repl) return system;
        if (system == core) return repl;
        if (mode == PromptMode.Prepend && system.StartsWith(core + "\n\n", StringComparison.Ordinal)) return repl + system[core.Length..];
        if (mode != PromptMode.Prepend && system.EndsWith("\n\n" + core, StringComparison.Ordinal)) return system[..(system.Length - core.Length)] + repl;
        var i = system.LastIndexOf(core, StringComparison.Ordinal);
        return i >= 0 ? system[..i] + repl + system[(i + core.Length)..] : system;
    }

    private Bridge EnsureBridge()
    {
        lock (_mu)
        {
            if (_bridge != null) return _bridge;
            if (_bridgeErr != null) throw _bridgeErr;
            try
            {
                _bridge = Bridge.Start(() => Interlocked.Increment(ref _seq), BridgeHooks);
                return _bridge;
            }
            catch (Exception e)
            {
                _bridgeErr = e;
                throw;
            }
        }
    }

    /// <summary>The 0.32 surface: every host tool stays a model tool, bash replaces the builtin bash, history is added.</summary>
    private Toolkit KeepToolsOf(Toolkit? baseToolkit)
    {
        var replaced = false;
        var outTk = Toolkit.Map(baseToolkit, t =>
        {
            if (t.Name == "bash")
            {
                replaced = true;
                return LegacyBashTool(_o.Dir, _shell, t.Hints);
            }
            if (_o.HideOtherBuiltins && t.Source == "builtin") return null;
            return t;
        });
        if (!replaced) outTk.Register(LegacyBashTool(_o.Dir, _shell, null));
        outTk.Register(_history.Tool());
        return outTk;
    }

    /// <summary>The core prompt text: the host's <see cref="Options.Prompt"/>, else the pinned one for the surface.</summary>
    internal string CoreText()
    {
        if (!string.IsNullOrEmpty(_o.Prompt)) return _o.Prompt!;
        if (!_o.KeepTools) return _o.KeepHistoryTool ? SystemPromptWithHistory : SystemPrompt;
        return _o.HideOtherBuiltins ? OnlyBashPrompt : AdapterPrompt;
    }

    public string Prompt(string basePrompt)
    {
        var p = CoreText();
        if (_o.PromptMode == PromptMode.Replace || string.IsNullOrEmpty(basePrompt)) return p;
        if (_o.PromptMode == PromptMode.Prepend) return p + "\n\n" + basePrompt;
        return basePrompt + "\n\n" + p;
    }

    public LlmClient.Hooks? Hooks() => _hooks;

    public Toolnexus.ClientOverrides? ClientOverrides()
    {
        if (_o.KeepTools)
            return new Toolnexus.ClientOverrides
            {
                DisableCompaction = !_o.KeepHostCompaction,
                DisableStopRecovery = !_o.KeepHostCompaction,
                MaxTurns = _o.MaxTurns,
                OnMetric = _meter != null ? _meter.Observe : null,
            };
        return new Toolnexus.ClientOverrides { DisableStopRecovery = !_o.KeepHostCompaction, MaxTurns = _o.MaxTurns, OnRejected = OnRejected };
    }

    /// <summary>Same as <see cref="Close"/>.</summary>
    public void Dispose() => Close();

    /// <summary>Stops the bridge, cancels in-flight tn-tool calls, removes the bridge directory and the private state
    /// directory. Idempotent.</summary>
    public void Close()
    {
        Bridge? br;
        string root;
        lock (_mu)
        {
            br = _bridge;
            root = _tempRoot;
            _bridge = null;
            _tempRoot = "";
            _runs.Clear();
            _busy.Clear();
        }
        Exception? first = null;
        if (br != null)
        {
            try { br.Close(); }
            catch (Exception e) { first = e; }
        }
        if (root != "")
        {
            try { Directory.Delete(root, true); }
            catch (DirectoryNotFoundException) { }
            catch (Exception e) { first ??= e; }
        }
        if (first != null) System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(first).Throw();
    }

    // ---------------------------------------------------------------- the 0.32 meter (KeepTools)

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

        internal string Line()
        {
            MeterUsage? u;
            lock (_mu) u = _last;
            if (u == null) return "";
            var cache = u.CacheReadTokens + u.CacheWriteTokens > 0 ? FreehandUtil.Fixed(u.CacheHitShare * 100, 0) + "%" : "n/a";
            var cost = "n/a";
            if (_cost?.Invoke(u) is { } usd) cost = "$" + FreehandUtil.Fixed(usd, 4);
            return $"[meter] context {HumanTokens(u.ContextTokens)} tokens | cache hit {cache} | cost {cost}";
        }

        private static string HumanTokens(long n)
        {
            if (n >= 1000)
            {
                var s = FreehandUtil.Fixed(n / 1000.0, 1);
                if (s.EndsWith(".0", StringComparison.Ordinal)) s = s[..^2];
                return s + "k";
            }
            return n.ToString(CultureInfo.InvariantCulture);
        }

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

        internal static string KeepMeterLine(double? cost, bool costUnknown, MetricEvent? ev)
        {
            var m = new Meter(cost != null ? _ => cost : costUnknown ? _ => null : null);
            if (ev != null) m.Observe(ev);
            return m.Line();
        }
    }

    internal static string KeepMeterLine(double? cost, bool costUnknown, MetricEvent? ev) => Meter.KeepMeterLine(cost, costUnknown, ev);
}
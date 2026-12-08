using System.Globalization;
using System.Text.RegularExpressions;

namespace Toolnexus.CodeRuntime;

/// <summary>Attributes one operation call to the run and session that made it.</summary>
public sealed record CallInfo(long Id, string Run, string Session, string Name, string? ParentCallId = null);

/// <summary>
/// One host capability scripts can call as <c>ops.&lt;Name&gt;(args)</c>. A dotted name (a.b) is reachable as
/// <c>ops.a.b(args)</c>. <see cref="Waiting"/> marks an operation that blocks on a human or other slow external
/// party: while a call to it is outstanding the run's time limit is paused (host watchdog and engine alike).
/// </summary>
public sealed class Operation
{
    public string Name { get; set; } = "";
    public string Description { get; set; } = "";
    public IDictionary<string, object?>? Schema { get; set; }
    public bool Waiting { get; set; }

    /// <summary>Runs the operation. The token is cancelled when the run ends (completed, cancelled, timed out or closed).</summary>
    public Func<CallInfo, IDictionary<string, object?>, CancellationToken, Task<object?>>? Handler { get; set; }
}

/// <summary>One pre-flight finding (syntax error or unknown operation); line and column are 1-based.</summary>
public sealed record Diagnostic(int Line, int Col, string Message, string Hint = "")
{
    public override string ToString() => $"{Line}:{Col} {Message}" + (Hint.Length > 0 ? $" (did you mean {Hint}?)" : "");
}

/// <summary>Tunes one run.</summary>
public sealed class RunOptions
{
    /// <summary>Exposed to the script as the global <c>input</c>.</summary>
    public object? Input { get; set; }

    /// <summary>The run's time limit (zero = <see cref="RuntimeConfig.DefaultTimeout"/>). The clock pauses while a waiting operation call is outstanding.</summary>
    public TimeSpan Timeout { get; set; }

    /// <summary>Makes Run return a handle after <see cref="DetachAfter"/> when the run is still going; collect it
    /// with <see cref="ICodeSession.PollAsync"/>. A detached run is no longer bound to the token passed to Run.</summary>
    public bool Detach { get; set; }
    public TimeSpan DetachAfter { get; set; }

    /// <summary>Caps this run: max_calls, max_events (0 = unlimited).</summary>
    public IDictionary<string, int>? Limits { get; set; }

    /// <summary>The id of the tool call that started this run (the REPL call); every operation call of the run
    /// carries it as <see cref="CallInfo.ParentCallId"/>.</summary>
    public string? ParentCallId { get; set; }
}

/// <summary>The outcome of a run or a poll. Status is one of running, done, error, cancelled, timeout, limit or check
/// (pre-flight diagnostics, nothing ran).</summary>
public sealed class RunResult
{
    public string Status { get; set; } = "";
    public bool Done { get; set; }
    public bool Detached { get; set; }
    public string Handle { get; set; } = "";
    public object? Value { get; set; }
    public string Error { get; set; } = "";
    public List<string> Events { get; set; } = new();
    public List<Diagnostic> Diagnostics { get; set; } = new();
    public string Limit { get; set; } = "";
}

/// <summary>Describes one persisted top-level binding of a session.</summary>
public sealed record Var(string Name, IDictionary<string, object?> Info);

/// <summary>One persistent script scope backed by one engine child.</summary>
public interface ICodeSession
{
    string Id { get; }

    /// <summary>Executes <paramref name="src"/>. Cancelling the token cancels the run (not the session) and throws <see cref="OperationCanceledException"/>.</summary>
    Task<RunResult> RunAsync(string src, RunOptions? options = null, CancellationToken ct = default);

    /// <summary>Reports syntax errors and unknown operation names; runs nothing.</summary>
    Task<IReadOnlyList<Diagnostic>> CheckAsync(string src, CancellationToken ct = default);

    /// <summary>Returns the events since the last poll and, when done, the outcome of a detached run, waiting up to <paramref name="wait"/>.</summary>
    Task<RunResult> PollAsync(string handle, TimeSpan wait = default, CancellationToken ct = default);

    /// <summary>Stops a run by handle; the session keeps its scope.</summary>
    Task<bool> CancelAsync(string handle, CancellationToken ct = default);

    Task<IReadOnlyList<Var>> VarsAsync(CancellationToken ct = default);

    /// <summary>Clears the session scope (running runs are cancelled).</summary>
    Task ResetAsync(CancellationToken ct = default);

    /// <summary>Replaces the operation set; the scope is kept.</summary>
    Task SetOperationsAsync(IReadOnlyList<Operation> ops, CancellationToken ct = default);

    /// <summary>Ends the session and its child. Idempotent.</summary>
    void Close();
}

/// <summary>Tunes <see cref="SessionOptions"/> of one session.</summary>
public sealed class SessionOptions
{
    /// <summary>Names the session (default: generated). It is the ledger key.</summary>
    public string? Id { get; set; }

    /// <summary>Session-wide defaults (max_calls, max_events).</summary>
    public IDictionary<string, int>? Limits { get; set; }

    /// <summary>Receives each print() line as it happens: (run id, text).</summary>
    public Action<string, string>? OnLog { get; set; }
}

/// <summary>A code runtime: opens sessions over a set of operations (SPEC §8D runtime protocol v1).</summary>
public interface ICodeRuntime
{
    string Name { get; }
    string Version { get; }
    Task<ICodeSession> OpenAsync(IReadOnlyList<Operation>? ops = null, SessionOptions? options = null, CancellationToken ct = default);

    /// <summary>Ends every session this runtime opened. Idempotent.</summary>
    void Close();
}

/// <summary>Tunes runtime creation and sessions. Every field has a usable default.</summary>
public sealed class RuntimeConfig
{
    /// <summary>Holds the driver copy and the process ledger (null = <see cref="Ledger.StateDir"/>).</summary>
    public string? StateDir { get; set; }

    /// <summary>A run's limit when <see cref="RunOptions.Timeout"/> is zero (default 120s).</summary>
    public TimeSpan DefaultTimeout { get; set; }

    /// <summary>How long past a run's limit the host waits before probing the child and killing it if silent (default 3s).</summary>
    public TimeSpan WatchdogGrace { get; set; }

    /// <summary>Bounds control requests (check, cancel, vars, ...); no reply means the child is wedged and the session is lost (default 10s).</summary>
    public TimeSpan ReplyTimeout { get; set; }

    /// <summary>How often the ledger entry's lastSeenAt is refreshed (default 30s).</summary>
    public TimeSpan Heartbeat { get; set; }

    /// <summary>Overrides the engine binary (a name or path) for a "node" or "bun" runtime; version checks still apply.</summary>
    public string? Command { get; set; }

    /// <summary>Injectable for tests (default: search PATH).</summary>
    public Func<string, string?>? LookPath { get; set; }

    /// <summary>Injectable for tests: runs a binary with args and returns its combined output; throws when it fails.</summary>
    public Func<string, string[], string>? Exec { get; set; }

    /// <summary>Runs this driver file instead of the embedded one (tests).</summary>
    public string? DriverPath { get; set; }

    internal RuntimeConfig WithDefaults()
    {
        var c = (RuntimeConfig)MemberwiseClone();
        if (c.DefaultTimeout == TimeSpan.Zero) c.DefaultTimeout = TimeSpan.FromSeconds(120);
        if (c.WatchdogGrace == TimeSpan.Zero) c.WatchdogGrace = TimeSpan.FromSeconds(3);
        if (c.ReplyTimeout == TimeSpan.Zero) c.ReplyTimeout = TimeSpan.FromSeconds(10);
        if (c.Heartbeat == TimeSpan.Zero) c.Heartbeat = TimeSpan.FromSeconds(30);
        c.LookPath ??= DefaultLookPath;
        c.Exec ??= DefaultExec;
        return c;
    }

    internal static string? DefaultLookPath(string name)
    {
        if (name.Contains(Path.DirectorySeparatorChar) || name.Contains(Path.AltDirectorySeparatorChar))
            return File.Exists(name) ? name : null;
        var exts = OperatingSystem.IsWindows() ? new[] { ".exe", ".cmd", ".bat", "" } : new[] { "" };
        foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            foreach (var e in exts)
            {
                var f = Path.Combine(dir, name + e);
                if (File.Exists(f)) return f;
            }
        return null;
    }

    private static string DefaultExec(string path, string[] args)
    {
        var psi = new System.Diagnostics.ProcessStartInfo(path)
        {
            RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        using var p = System.Diagnostics.Process.Start(psi)!;
        var o = p.StandardOutput.ReadToEndAsync();
        var e = p.StandardError.ReadToEndAsync();
        if (!p.WaitForExit(10_000))
        {
            try { p.Kill(true); } catch { /* gone */ }
            throw new TimeoutException(path + " " + string.Join(" ", args) + " timed out");
        }
        var text = o.Result + e.Result;
        if (p.ExitCode != 0) throw new InvalidOperationException($"exit status {p.ExitCode}: {text.Trim()}");
        return text;
    }
}

/// <summary>Thrown at creation when an engine is not usable: missing, too old or broken.</summary>
public sealed class RuntimeUnavailableException : Exception
{
    public string Runtime { get; }

    /// <summary>"missing", "too-old" or "broken".</summary>
    public string Reason { get; }
    public string Version { get; }
    public string Min { get; }

    public RuntimeUnavailableException(string runtime, string reason, string version = "", string min = "", Exception? inner = null, string? detail = null)
        : base(Describe(runtime, reason, version, min, inner, detail), inner)
    {
        Runtime = runtime;
        Reason = reason;
        Version = version;
        Min = min;
    }

    private static string Describe(string runtime, string reason, string version, string min, Exception? inner, string? detail)
    {
        var d = detail ?? inner?.Message ?? "";
        return reason switch
        {
            "too-old" => $"coderuntime: runtime \"{runtime}\" version {version} is below the minimum {min}",
            "missing" => $"coderuntime: runtime \"{runtime}\" not found on PATH: {d}",
            _ => $"coderuntime: runtime \"{runtime}\" unusable: {d}",
        };
    }
}

/// <summary>Thrown when the engine child is gone or wedged (for example a synchronous infinite loop the host watchdog
/// had to kill). The session's state is lost; open a new one.</summary>
public sealed class SessionLostException : Exception
{
    public string Session { get; }
    public string Reason { get; }

    /// <summary>True when the loss was the host watchdog enforcing a run's time limit.</summary>
    public bool Timeout { get; }

    public SessionLostException(string session, string reason, bool timeout) : base($"coderuntime: session {session} lost: {reason}")
    {
        Session = session;
        Reason = reason;
        Timeout = timeout;
    }
}

/// <summary>Thrown by a run whose token was cancelled; carries what the engine reported for the stopped run.</summary>
public sealed class RunCancelledException : OperationCanceledException
{
    public RunResult Result { get; }
    public RunCancelledException(RunResult result, CancellationToken ct) : base("run cancelled", ct) { Result = result; }
}

/// <summary>Registry and factory of code runtimes (node, bun, auto).</summary>
public static class CodeRuntimes
{
    /// <summary>The runtime protocol version this port speaks.</summary>
    public const int ProtocolVersion = 1;

    /// <summary>The oldest engines the driver is supported on. node: the driver header requires &gt;= 18. bun: 1.3.14 and
    /// 1.4.3 pass the 42 conformance cases (1.3.14 is the oldest run), so that is the floor until a lower one is tested.</summary>
    public static IReadOnlyDictionary<string, string> MinVersions { get; } = new Dictionary<string, string> { ["node"] = "18.0.0", ["bun"] = "1.3.14" };

    private static readonly object Gate = new();
    private static readonly Dictionary<string, Func<RuntimeConfig, ICodeRuntime>> Reg = new()
    {
        ["node"] = cfg => EngineRuntime.Create("node", cfg),
        ["bun"] = cfg => EngineRuntime.Create("bun", cfg),
        ["auto"] = Auto,
    };

    /// <summary>Registers a runtime factory under <paramref name="name"/> (replacing an earlier one).</summary>
    public static void Register(string name, Func<RuntimeConfig, ICodeRuntime> factory)
    {
        lock (Gate) Reg[name] = factory;
    }

    public static IReadOnlyList<string> Names()
    {
        lock (Gate) return Reg.Keys.OrderBy(k => k, StringComparer.Ordinal).ToList();
    }

    /// <summary>Resolves the runtime registered under <paramref name="name"/> ("node", "bun", "auto"; empty is auto). It
    /// fails at once with <see cref="RuntimeUnavailableException"/> when the engine is missing or too old.</summary>
    public static ICodeRuntime New(string? name, RuntimeConfig? cfg = null)
    {
        if (string.IsNullOrEmpty(name)) name = "auto";
        Func<RuntimeConfig, ICodeRuntime>? f;
        lock (Gate) f = Reg.GetValueOrDefault(name);
        if (f == null) throw new ArgumentException($"coderuntime: unknown runtime \"{name}\" (registered: {string.Join(", ", Names())})");
        return f(cfg ?? new RuntimeConfig());
    }

    private static ICodeRuntime Auto(RuntimeConfig cfg)
    {
        var errs = new List<string>();
        foreach (var n in new[] { "node", "bun" })
        {
            try { return EngineRuntime.Create(n, cfg); }
            catch (RuntimeUnavailableException e) { errs.Add(e.Message); }
        }
        throw new RuntimeUnavailableException("auto", "missing", detail: "no usable engine: " + string.Join("; ", errs));
    }

    private static readonly Regex SemVer = new(@"(\d+)\.(\d+)(?:\.(\d+))?");

    /// <summary>Extracts major.minor.patch from "v26.7.0", "1.4.3" or "bun 1.4.3 (x)".</summary>
    internal static bool ParseVersion(string s, out int[] v)
    {
        v = new int[3];
        var m = SemVer.Match(s);
        if (!m.Success) return false;
        for (var i = 0; i < 3; i++)
            if (m.Groups[i + 1].Success) v[i] = int.Parse(m.Groups[i + 1].Value, CultureInfo.InvariantCulture);
        return true;
    }

    internal static bool VersionLess(int[] a, int[] b)
    {
        for (var i = 0; i < 3; i++)
            if (a[i] != b[i]) return a[i] < b[i];
        return false;
    }

    internal sealed record Engine(string Name, string Path, string Version);

    /// <summary>Finds <paramref name="name"/> on PATH (or cfg.Command) and checks its version.</summary>
    internal static Engine ResolveEngine(string name, RuntimeConfig cfg0)
    {
        var cfg = cfg0.WithDefaults();
        var bin = string.IsNullOrEmpty(cfg.Command) ? name : cfg.Command!;
        var path = cfg.LookPath!(bin);
        if (path == null) throw new RuntimeUnavailableException(name, "missing", detail: "not on PATH");
        string text;
        try { text = cfg.Exec!(path, new[] { "--version" }).Trim(); }
        catch (Exception e) { throw new RuntimeUnavailableException(name, "broken", inner: e, detail: bin + " --version: " + e.Message); }
        if (!ParseVersion(text, out var v)) throw new RuntimeUnavailableException(name, "broken", detail: $"{bin} --version printed \"{text}\"");
        var min = MinVersions[name];
        if (ParseVersion(min, out var mv) && VersionLess(v, mv))
            throw new RuntimeUnavailableException(name, "too-old", string.Join(".", v), min);
        return new Engine(name, path, string.Join(".", v));
    }
}

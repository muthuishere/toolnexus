using System.Collections;
using System.Text;
using Toolnexus.CodeRuntime;

namespace Toolnexus.Harness;

/// <summary>
/// The OPT-IN codemode harness style: the model sees only <c>REPL</c> and <c>Poll</c>. Inside REPL every tool of the host's
/// toolkit is an async function <c>ops.&lt;name&gt;(args)</c>; scripts keep their top-level declarations between calls, can
/// fan out with <c>Promise.all</c> and can be detached and collected with <c>Poll</c>.
/// <para>It is an <see cref="IHarness"/> over a <see cref="ICodeRuntime"/> (node or bun, one shared protocol-v1 driver),
/// registered as "codemode". It never replaces the host's hooks or system prompt. Scripts run with the engine's full
/// authority (node and bun are not sandboxes).</para>
/// </summary>
public sealed class CodemodeHarness : IHarness
{
    public sealed class Options
    {
        /// <summary>Selects the engine: "node", "bun" or "auto" (node, then bun; default).</summary>
        public string? Runtime { get; set; }

        /// <summary>Caps one script (default 120s). The clock pauses while a waiting operation is outstanding; a host
        /// watchdog enforces it even on a synchronous infinite loop by killing the engine child.</summary>
        public TimeSpan ScriptTimeout { get; set; }

        /// <summary>Silences the one-time trusted-mode warning.</summary>
        public bool AcknowledgeTrusted { get; set; }

        /// <summary>Routes every inner ops call through <see cref="Hooks"/> BeforeTool/AfterTool (and so the host's
        /// permission gate), with the REPL call as ParentId. Off by default: inner calls then run the toolkit directly
        /// with no hook overhead.</summary>
        public bool InnerHooks { get; set; }

        /// <summary>The host's hooks, used for inner calls when <see cref="InnerHooks"/> is on. (A harness is not handed
        /// the host's hooks, so pass the same set you gave the client.)</summary>
        public LlmClient.Hooks? Hooks { get; set; }

        /// <summary>When set, lets the system prompt list the available operations; without it the list is carried by the
        /// REPL tool description, built per run from the toolkit the loop hands over.</summary>
        public Toolkit? Tools { get; set; }

        /// <summary>A suggested turn cap, used only when the host left MaxTurns unset.</summary>
        public int MaxTurns { get; set; }

        /// <summary>Overrides the toolnexus state directory (driver copy, process ledger).</summary>
        public string? StateDir { get; set; }

        /// <summary>Injects a ready runtime (tests, custom engines); <see cref="Runtime"/> is ignored.</summary>
        public ICodeRuntime? CodeRuntime { get; set; }

        /// <summary>The engine binary (a name or path) for the selected engine.</summary>
        public string? Node { get; set; }
    }

    private const string PromptText = "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns \"error: <message>\".";

    private static int _warned;

    private readonly Options _o;
    private readonly ICodeRuntime _rt;
    private readonly bool _ownRt;
    private readonly object _mu = new();
    private readonly SemaphoreSlim _sessGate = new(1, 1);
    private Toolkit? _base;
    private Dictionary<string, ITool> _tools = new();
    private string _opKey = "";
    private ICodeSession? _sess;
    private readonly List<string> _pending = new();
    private readonly Dictionary<string, string> _finished = new();
    private long _inner;
    private bool _closed;

    /// <summary>Builds the adapter. The engine is resolved and version-checked here, so a missing or too-old node/bun
    /// fails now with <see cref="RuntimeUnavailableException"/>, not on the model's first call. The child itself is
    /// spawned on the first REPL call. A quiet sweep kills children left by dead hosts.</summary>
    public CodemodeHarness(Options? o = null)
    {
        o ??= new Options();
        _o = o;
        if (!o.AcknowledgeTrusted && Interlocked.Exchange(ref _warned, 1) == 0)
        {
            var msg = "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority";
            msg += o.InnerHooks
                ? "; inner ops calls pass BeforeTool/AfterTool (InnerHooks)"
                : "; calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating, only the outer REPL call does (set InnerHooks to route them)";
            Console.Error.WriteLine(msg + ". Set AcknowledgeTrusted to silence.");
        }
        if (o.CodeRuntime != null) _rt = o.CodeRuntime;
        else
        {
            var runtime = o.Runtime;
            if (!string.IsNullOrEmpty(o.Node) && string.IsNullOrEmpty(runtime)) runtime = "node";
            _rt = CodeRuntimes.New(runtime, new RuntimeConfig { StateDir = o.StateDir, DefaultTimeout = o.ScriptTimeout, Command = o.Node });
            _ownRt = true;
            Ledger.SweepQuiet(o.StateDir);
        }
        if (o.Tools != null) SetBase(o.Tools);
    }

    /// <summary>The resolved engine (name and version), for diagnostics.</summary>
    public ICodeRuntime Runtime => _rt;

    /// <summary>Registers this adapter as "codemode" in <see cref="HarnessRegistry"/> (idempotent). The config is an
    /// <see cref="Options"/> or null.</summary>
    public static void Register()
        => HarnessRegistry.Register("codemode", HarnessRegistry.Api, cfg => cfg switch
        {
            null => new CodemodeHarness(new Options()),
            Options o => new CodemodeHarness(o),
            _ => throw new ArgumentException("toolnexus/codemode: config must be CodemodeHarness.Options, got " + cfg.GetType().Name),
        });

    private void SetBase(Toolkit? tk)
    {
        var m = new Dictionary<string, ITool>();
        if (tk != null)
            foreach (var t in tk.Tools())
                if (t.Name != "REPL" && t.Name != "Poll") m[t.Name] = t;
        lock (_mu) { _base = tk; _tools = m; }
    }

    private static string FirstLine(string? s)
    {
        s = (s ?? "").Trim();
        var i = s.IndexOf('\n');
        if (i >= 0) s = s[..i];
        if (s.Length > 100) s = s[..100] + "...";
        return s;
    }

    /// <summary>Renders one operation as name({a, b?}) from its input schema.</summary>
    internal static string Signature(ITool t)
    {
        var req = new HashSet<string>(StringComparer.Ordinal);
        if (t.InputSchema.TryGetValue("required", out var r) && r is IEnumerable en && r is not string)
            foreach (var x in en) if (x is string s) req.Add(s);
        var keys = new List<string>();
        if (t.InputSchema.TryGetValue("properties", out var props) && props is IDictionary<string, object?> pd) keys.AddRange(pd.Keys);
        keys.Sort(StringComparer.Ordinal);
        var parts = keys.Where(req.Contains).Concat(keys.Where(k => !req.Contains(k)).Select(k => k + "?"));
        var sig = t.Name + "({" + string.Join(", ", parts) + "})";
        var d = FirstLine(t.Description);
        if (d.Length > 0) sig += " - " + d;
        return sig;
    }

    private string OpList()
    {
        List<ITool> ts;
        lock (_mu) ts = _tools.Values.OrderBy(t => t.Name, StringComparer.Ordinal).ToList();
        return string.Join("\n", ts.Select(t => "- ops." + Signature(t)));
    }

    public string Prompt(string basePrompt)
    {
        var p = PromptText;
        if (_o.Tools != null) p += "\n\nOperations:\n" + OpList();
        return string.IsNullOrEmpty(basePrompt) ? p : basePrompt + "\n\n" + p;
    }

    /// <summary>Codemode adds none (inner hooks use <see cref="Options.Hooks"/>).</summary>
    public LlmClient.Hooks? Hooks() => null;

    public Toolnexus.ClientOverrides? ClientOverrides() => new Toolnexus.ClientOverrides { MaxTurns = _o.MaxTurns };

    /// <summary>The model sees REPL and Poll only; the base's tools become operations inside scripts. The base is not modified.</summary>
    public Toolkit? Tools(Toolkit? baseToolkit)
    {
        if (baseToolkit != null) SetBase(baseToolkit);
        var outTk = Toolkit.Map(baseToolkit, _ => null);
        outTk.Register(ReplTool(), PollTool());
        return outTk;
    }

    /// <summary>Kills the engine children and releases the runtime. Idempotent.</summary>
    public void Close()
    {
        ICodeSession? sess;
        lock (_mu)
        {
            if (_closed) return;
            _closed = true;
            sess = _sess;
            _sess = null;
        }
        Exception? first = null;
        try { sess?.Close(); } catch (Exception e) { first = e; }
        if (_ownRt)
        {
            try { _rt.Close(); } catch (Exception e) { first ??= e; }
        }
        if (first != null) throw first;
    }

    // ---- session ----

    private List<string> NamesLocked() => _tools.Keys.OrderBy(k => k, StringComparer.Ordinal).ToList();

    private List<Operation> OpsLocked()
        => NamesLocked().Select(n => new Operation { Name = n, Description = _tools[n].Description, Schema = _tools[n].InputSchema, Handler = Handler(n) }).ToList();

    /// <summary>The live session, opening it (or reopening after a lost one) and teaching it the current operation set.</summary>
    private async Task<ICodeSession> SessionAsync(CancellationToken ct)
    {
        await _sessGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            List<Operation> ops;
            string key;
            ICodeSession? have;
            lock (_mu)
            {
                if (_closed) throw new InvalidOperationException("codemode: harness is closed");
                key = string.Join("\0", NamesLocked());
                ops = OpsLocked();
                have = _sess;
            }
            if (have == null)
            {
                var s = await _rt.OpenAsync(ops, new SessionOptions(), ct).ConfigureAwait(false);
                lock (_mu) { _sess = s; _opKey = key; }
                return s;
            }
            if (key != _opKey)
            {
                await have.SetOperationsAsync(ops, ct).ConfigureAwait(false);
                lock (_mu) _opKey = key;
            }
            return have;
        }
        finally { _sessGate.Release(); }
    }

    private void DropSession(ICodeSession lost)
    {
        lock (_mu)
        {
            if (ReferenceEquals(_sess, lost)) { _sess = null; _pending.Clear(); }
        }
        try { lost.Close(); } catch { /* already gone */ }
    }

    /// <summary>Runs one operation: through the host's hooks when InnerHooks is on, directly on the toolkit otherwise.</summary>
    private Func<CallInfo, IDictionary<string, object?>, CancellationToken, Task<object?>> Handler(string name)
        => async (call, args, ct) =>
        {
            Toolkit? b;
            ITool? tool;
            lock (_mu) { b = _base; _tools.TryGetValue(name, out tool); }
            if (b == null) throw new InvalidOperationException($"operation \"{name}\": no toolkit");
            ToolResult res = _o.InnerHooks && _o.Hooks != null
                ? await ViaHooks(b, tool, name, args, call.ParentCallId, ct).ConfigureAwait(false)
                : await b.ExecuteAsync(name, args, new ToolContext(cancellationToken: ct)).ConfigureAwait(false);
            if (res.IsError) throw new InvalidOperationException(res.Output);
            return res.Output;
        };

    private async Task<ToolResult> ViaHooks(Toolkit b, ITool? tool, string name, IDictionary<string, object?> args, string? parentId, CancellationToken ct)
    {
        var h = _o.Hooks!;
        var parent = string.IsNullOrEmpty(parentId) ? "repl" : parentId!;
        var id = parent + "." + Interlocked.Increment(ref _inner);
        if (h.BeforeTool != null)
        {
            var ov = h.BeforeTool(new LlmClient.BeforeToolEvent(name, args, id, 0, tool?.Hints, parent));
            if (ov != null)
            {
                if (ov.Result != null) return ov.Result; // denied or answered by the gate; AfterTool does not run
                if (ov.Args != null) args = ov.Args;
            }
        }
        var res = await b.ExecuteAsync(name, args, new ToolContext(cancellationToken: ct)).ConfigureAwait(false);
        if (h.AfterTool != null)
        {
            var ov = h.AfterTool(new LlmClient.AfterToolEvent(name, args, res, id, 0, parent));
            if (ov?.Result != null) res = ov.Result;
        }
        return res;
    }

    // ---- REPL ----

    private ITool ReplTool()
    {
        var desc = "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll.";
        if (_o.Tools == null)
        {
            bool have;
            lock (_mu) have = _tools.Count > 0;
            if (have) desc += " Operations:\n" + OpList();
        }
        return new CustomTool("REPL", desc, Shared.Schema(new() { ["code"] = Shared.Typ("string"), ["detach"] = Shared.Typ("boolean") }, "code"), null, ExecRepl);
    }

    private async Task<ToolResult> ExecRepl(IDictionary<string, object?> args, ToolContext? tc)
    {
        var ct = tc?.CancellationToken ?? default;
        var callId = tc?.CallId;
        var code = args.TryGetValue("code", out var c) ? Shared.Str(c) : "<nil>";
        var detach = args.TryGetValue("detach", out var d) && Shared.IsTrue(d);
        ICodeSession s;
        try { s = await SessionAsync(ct).ConfigureAwait(false); }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { return ToolResult.Error("[cancelled]"); }
        catch (Exception e) { return ToolResult.Error("error: " + e.Message); }
        RunResult res;
        try
        {
            res = await s.RunAsync(code, new RunOptions { Timeout = _o.ScriptTimeout, Detach = detach, ParentCallId = callId }, ct).ConfigureAwait(false);
        }
        catch (SessionLostException lost)
        {
            DropSession(s);
            var msg = "error: " + lost.Reason;
            if (lost.Timeout) msg = "error: script timed out (" + lost.Reason + ")";
            return ToolResult.Error(msg + "; the session state was lost");
        }
        catch (OperationCanceledException) { return ToolResult.Error("[cancelled]"); }
        catch (Exception e) { return ToolResult.Error("error: " + e.Message); }
        if (detach)
        {
            lock (_mu)
            {
                _pending.Add(res.Handle);
                if (!res.Detached) _finished[res.Handle] = Format(res);
            }
            return ToolResult.Ok($"script {res.Handle} detached; call Poll");
        }
        var text = Format(res);
        return res.Status != "done" ? ToolResult.Error(text) : ToolResult.Ok(text);
    }

    private static string Format(RunResult r)
    {
        var b = new StringBuilder();
        foreach (var e in r.Events) b.Append(e).Append('\n');
        switch (r.Status)
        {
            case "done":
                if (r.Value != null) b.Append(r.Value is string s ? s : Json.Stringify(r.Value)).Append('\n');
                break;
            case "check":
                b.Append("error: check failed\n");
                foreach (var d in r.Diagnostics) b.Append(d).Append('\n');
                break;
            case "timeout": b.Append("error: script timed out\n"); break;
            case "cancelled": b.Append("error: cancelled\n"); break;
            default: b.Append("error: ").Append(r.Error.Length > 0 ? r.Error : r.Status).Append('\n'); break;
        }
        var outp = b.ToString().Trim();
        return outp.Length == 0 ? "(no output)" : outp;
    }

    // ---- Poll ----

    private ITool PollTool()
        => new CustomTool("Poll", "Wait for detached scripts to finish and return their output.",
            new Dictionary<string, object?>
            {
                ["type"] = "object",
                ["properties"] = new Dictionary<string, object?>
                {
                    ["handle"] = new Dictionary<string, object?> { ["type"] = "string", ["description"] = "one script (default: all detached scripts)" },
                    ["wait"] = new Dictionary<string, object?> { ["type"] = "boolean", ["description"] = "wait for completion (default true); false returns what is available now" },
                },
            }, null, ExecPoll);

    private async Task<ToolResult> ExecPoll(IDictionary<string, object?> args, ToolContext? tc)
    {
        var ct = tc?.CancellationToken ?? default;
        ICodeSession? s;
        List<string> handles;
        lock (_mu) { s = _sess; handles = _pending.ToList(); }
        if (args.TryGetValue("handle", out var hv) && hv is string hs && hs.Length > 0) handles = new List<string> { hs };
        var wait = !(args.TryGetValue("wait", out var wv) && wv is bool wb && !wb) && !(wv is System.Text.Json.JsonElement { ValueKind: System.Text.Json.JsonValueKind.False });
        if (handles.Count == 0) return ToolResult.Ok("(no pending events)");
        var lines = new List<string>();
        foreach (var h in handles)
        {
            string? fin;
            lock (_mu)
            {
                _finished.TryGetValue(h, out fin);
                _finished.Remove(h);
            }
            if (fin != null)
            {
                Forget(h);
                lines.Add($"script {h}: {fin}");
                continue;
            }
            if (s == null) { Forget(h); continue; }
            RunResult? r = null;
            while (true)
            {
                try { r = await s.PollAsync(h, wait ? TimeSpan.FromSeconds(5) : TimeSpan.Zero, ct).ConfigureAwait(false); }
                catch (SessionLostException lost)
                {
                    DropSession(s);
                    return ToolResult.Error("error: " + lost.Reason + "; the session state was lost");
                }
                catch (OperationCanceledException) { return ToolResult.Error("[cancelled]"); }
                catch (Exception e)
                {
                    if (ct.IsCancellationRequested) return ToolResult.Error("[cancelled]");
                    lines.Add($"script {h}: error: {e.Message}");
                    Forget(h);
                    r = null;
                    break;
                }
                if (r.Done || !wait) break;
            }
            if (r == null || r.Handle.Length == 0) continue;
            if (!r.Done) // wait=false peek at a script still running
            {
                if (r.Events.Count > 0) lines.Add($"script {h} (running): {string.Join("\n", r.Events)}");
                continue;
            }
            Forget(h);
            lines.Add($"script {h}: {FormatPoll(r)}");
        }
        return ToolResult.Ok(lines.Count == 0 ? "(no pending events)" : string.Join("\n", lines));
    }

    private static string FormatPoll(RunResult r)
    {
        r.Done = true;
        if (r.Status != "done" && r.Error.Length == 0) r.Error = r.Status;
        return Format(r);
    }

    private void Forget(string h)
    {
        lock (_mu) _pending.Remove(h);
    }
}

using System.Text.Json.Nodes;

namespace Toolnexus.CodeRuntime;

/// <summary>One persistent script scope backed by one engine child (port of the Go reference's engineSession).</summary>
internal sealed class EngineSession : ICodeSession
{
    private sealed class RunState
    {
        public string Id = "";
        public CancellationTokenSource Cts = new();
        public TimeSpan Limit;
        public int Waiting;       // outstanding waiting calls (guarded by _mu)
        public bool Detached;     // guarded by _mu
        public bool Done;         // guarded by _mu
        public string? ParentCallId;
    }

    private readonly EngineRuntime _rt;
    private readonly string _id;
    private readonly EngineChannel _ch;
    private readonly Action<string, string>? _onLog;
    private readonly IDictionary<string, int>? _limits;
    private readonly object _mu = new();
    private Dictionary<string, Operation> _ops = new();
    private readonly Dictionary<string, RunState> _runs = new();
    private SessionLostException? _lost;
    private bool _closed;
    private long _nextRun;
    private readonly CancellationTokenSource _stop = new();

    public Entry Entry { get; set; } = new();

    public EngineSession(EngineRuntime rt, string id, EngineChannel ch, IReadOnlyList<Operation> ops, SessionOptions o)
    {
        _rt = rt;
        _id = id;
        _ch = ch;
        _onLog = o.OnLog;
        _limits = o.Limits;
        SetOps(ops);
        ch.OnCall = OnCall;
        ch.OnLog = (run, text) => _onLog?.Invoke(run, text);
        _ = Task.Run(async () =>
        {
            await ch.Exited.ConfigureAwait(false);
            Lose("engine process exited", false);
            Ledger.RemoveEntry(_rt.Cfg.StateDir, _id);
        });
    }

    public string Id => _id;

    private void SetOps(IEnumerable<Operation> ops)
    {
        var m = new Dictionary<string, Operation>();
        foreach (var o in ops) m[o.Name] = o;
        lock (_mu) _ops = m;
    }

    private static JsonArray OpsWire(IEnumerable<Operation> ops)
    {
        var a = new JsonArray();
        foreach (var o in ops)
        {
            var w = new JsonObject { ["name"] = o.Name };
            if (o.Description.Length > 0) w["description"] = o.Description;
            if (o.Schema != null) w["schema"] = JsonConv.Node(o.Schema);
            if (o.Waiting) w["waiting"] = true;
            a.Add(w);
        }
        return a;
    }

    internal async Task HandshakeAsync(CancellationToken ct)
    {
        var r = await RequestAsync("version", null, TimeSpan.Zero, ct).ConfigureAwait(false);
        if (r["result"] is not JsonObject res || JsonConv.Num(res["protocol"]) != CodeRuntimes.ProtocolVersion)
            throw new InvalidOperationException($"coderuntime: engine driver speaks protocol {r["result"]?.ToJsonString() ?? "none"}, host speaks {CodeRuntimes.ProtocolVersion}");
        List<Operation> ops;
        lock (_mu) ops = _ops.Values.ToList();
        var p = new JsonObject { ["operations"] = OpsWire(ops) };
        if (_limits != null) p["limits"] = JsonConv.Node(_limits);
        await MustOkAsync("create", p, ct).ConfigureAwait(false);
        await MustOkAsync("session.open", new JsonObject { ["session"] = _id }, ct).ConfigureAwait(false);
    }

    private Exception WithTail(Exception e)
    {
        var t = _ch.StderrTail;
        return t.Length > 0 ? new InvalidOperationException(e.Message + " (engine stderr: " + t + ")", e) : e;
    }

    // ---- requests ----

    private (Task<JsonObject?> Reply, long Id) SendReq(string method, JsonObject? p)
    {
        lock (_mu)
        {
            if (_lost != null) throw _lost;
            if (_closed) throw new InvalidOperationException("coderuntime: session is closed");
        }
        try { return _ch.Send(method, p); }
        catch (IOException e) { throw WithTail(e); }
    }

    private SessionLostException LostErr()
    {
        lock (_mu) return _lost ?? new SessionLostException(_id, "session is closed", false);
    }

    /// <summary>Waits for a reply. A silent child (no reply within the timeout, zero = Config.ReplyTimeout) is
    /// wedged: the session is lost.</summary>
    private async Task<JsonObject> AwaitReply(Task<JsonObject?> reply, long id, string method, TimeSpan replyTimeout, CancellationToken ct)
    {
        if (replyTimeout == TimeSpan.Zero) replyTimeout = _rt.Cfg.ReplyTimeout;
        JsonObject? m;
        try { m = await reply.WaitAsync(replyTimeout, ct).ConfigureAwait(false); }
        catch (TimeoutException)
        {
            _ch.DropWait(id);
            throw Lose($"no reply to \"{method}\" within {replyTimeout} (engine wedged)", true);
        }
        catch (OperationCanceledException) { _ch.DropWait(id); throw; }
        return m ?? throw LostErr();
    }

    private async Task<JsonObject> RequestAsync(string method, JsonObject? p, TimeSpan replyTimeout, CancellationToken ct)
    {
        var (reply, id) = SendReq(method, p);
        return await AwaitReply(reply, id, method, replyTimeout, ct).ConfigureAwait(false);
    }

    private async Task<JsonObject> MustOkAsync(string method, JsonObject? p, CancellationToken ct)
    {
        JsonObject m;
        try { m = await RequestAsync(method, p, TimeSpan.Zero, ct).ConfigureAwait(false); }
        catch (InvalidOperationException e) { throw WithTail(e); }
        if (!JsonConv.Bool(m["ok"])) throw new InvalidOperationException($"coderuntime: {method}: {JsonConv.Str(m["error"]) ?? m["error"]?.ToJsonString() ?? "failed"}");
        return m["result"] as JsonObject ?? new JsonObject();
    }

    // ---- calls ----

    private void OnCall(JsonObject c)
    {
        var callId = (long)(JsonConv.Num(c["id"]) ?? 0);
        var run = JsonConv.Str(c["run"]) ?? "";
        var name = JsonConv.Str(c["name"]) ?? "";
        var args = JsonConv.PlainObject(c["args"]);
        var waiting = JsonConv.Bool(c["waiting"]);
        RunState? st;
        Operation? op;
        lock (_mu)
        {
            _runs.TryGetValue(run, out st);
            _ops.TryGetValue(name, out op);
            if (st != null && st.Done) st = null;
            if (op is { Waiting: true }) waiting = true;
            if (st != null && waiting) st.Waiting++;
        }
        void Reply(object? res, string? error)
        {
            if (st != null && waiting) lock (_mu) st.Waiting--;
            var msg = new JsonObject { ["id"] = callId };
            if (error != null) { msg["ok"] = false; msg["error"] = error; }
            else { msg["ok"] = true; msg["result"] = JsonConv.Node(res); }
            try { _ch.Write(new JsonObject { ["callResult"] = msg }); } catch { /* child gone */ }
        }
        if (st == null || op?.Handler == null)
        {
            _ = Task.Run(() => Reply(null, $"operation \"{name}\" unavailable (run \"{run}\" finished or unknown)"));
            return;
        }
        var info = new CallInfo(callId, run, _id, name, st.ParentCallId);
        var handler = op.Handler;
        var token = st.Cts.Token;
        _ = Task.Run(async () =>
        {
            try
            {
                var res = await handler(info, args, token).ConfigureAwait(false);
                Reply(res, null);
            }
            catch (OperationCanceledException) { Reply(null, "operation canceled"); }
            catch (Exception e) { Reply(null, e.Message); }
        });
    }

    // ---- loss and shutdown ----

    /// <summary>Marks the session lost, kills the child and fails everything in flight; the first reason wins.</summary>
    private SessionLostException Lose(string reason, bool timeout)
    {
        SessionLostException? e;
        List<RunState> runs;
        lock (_mu)
        {
            if (_lost == null && !_closed) _lost = new SessionLostException(_id, reason, timeout);
            e = _lost;
            runs = _runs.Values.ToList();
        }
        if (e != null) KillNow();
        _ch.FailAllWaits();
        foreach (var r in runs) r.Cts.Cancel();
        try { _stop.Cancel(); } catch { /* disposed */ }
        return e ?? new SessionLostException(_id, "session is closed", false);
    }

    internal void KillNow() => _ch.Kill();

    internal void StartHeartbeat()
    {
        _ = Task.Run(async () =>
        {
            while (true)
            {
                try { await Task.WhenAny(Task.Delay(_rt.Cfg.Heartbeat, _stop.Token), _ch.Exited).ConfigureAwait(false); }
                catch (OperationCanceledException) { return; }
                if (_stop.IsCancellationRequested || _ch.Exited.IsCompleted) return;
                try
                {
                    if (!File.Exists(Ledger.EntryPath(_rt.Cfg.StateDir, _id))) return;
                    var e = Entry.Copy();
                    e.LastSeenAt = Ledger.Now();
                    Ledger.WriteEntry(_rt.Cfg.StateDir, e);
                }
                catch { return; }
            }
        });
    }

    /// <summary>Ends the child cleanly: stdin EOF (the driver exits on it), a short wait, then kill; the ledger entry is
    /// removed. Idempotent.</summary>
    public void Close()
    {
        List<RunState> runs;
        lock (_mu)
        {
            if (_closed) { _ch.Exited.Wait(5000); return; }
            _closed = true;
            runs = _runs.Values.ToList();
        }
        _ch.FailAllWaits();
        foreach (var r in runs) r.Cts.Cancel();
        try { _stop.Cancel(); } catch { /* disposed */ }
        _ch.CloseStdin();
        if (!_ch.Exited.Wait(2000))
        {
            KillNow();
            _ch.Exited.Wait(5000);
        }
        Ledger.RemoveEntry(_rt.Cfg.StateDir, _id);
        _rt.Forget(this);
    }

    // ---- runs ----

    private RunState NewRun(RunOptions o)
    {
        // The run's token (handed to operation handlers) never follows the caller's cancellation directly:
        // RunAsync first asks the engine to stop the run, so the script dies uncatchably instead of seeing its
        // in-flight operation fail with "canceled". RunAsync (or Cancel/Close) cancels it afterwards.
        var limit = o.Timeout > TimeSpan.Zero ? o.Timeout : _rt.Cfg.DefaultTimeout;
        lock (_mu)
        {
            var st = new RunState { Id = (++_nextRun).ToString(System.Globalization.CultureInfo.InvariantCulture), Limit = limit, ParentCallId = o.ParentCallId };
            _runs[st.Id] = st;
            return st;
        }
    }

    private void FinishRun(RunState st)
    {
        lock (_mu) st.Done = true;
        st.Cts.Cancel();
    }

    public async Task<RunResult> RunAsync(string src, RunOptions? o = null, CancellationToken ct = default)
    {
        o ??= new RunOptions();
        var st = NewRun(o);
        var p = new JsonObject { ["session"] = _id, ["run"] = st.Id, ["src"] = src, ["timeout_ms"] = (long)st.Limit.TotalMilliseconds };
        if (o.Input != null) p["input"] = JsonConv.Node(o.Input);
        if (o.Limits is { Count: > 0 }) p["limits"] = JsonConv.Node(o.Limits);
        if (o.Detach) p["detach_ms"] = (long)o.DetachAfter.TotalMilliseconds;
        Task<JsonObject?> reply;
        long id;
        try { (reply, id) = SendReq("run", p); }
        catch { FinishRun(st); throw; }
        _ = WatchAsync(st);
        var cancelled = false;
        var cancelTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var reg = ct.Register(() => cancelTcs.TrySetResult());
        var first = await Task.WhenAny(reply, cancelTcs.Task, _ch.Exited).ConfigureAwait(false);
        JsonObject? m;
        if (first == reply || reply.IsCompleted) m = reply.Result;
        else if (first == cancelTcs.Task)
        {
            // The turn was cancelled: stop this run (not the session), then collect its final reply.
            cancelled = true;
            try { await RequestAsync("cancel", new JsonObject { ["run"] = st.Id }, TimeSpan.FromSeconds(3), CancellationToken.None).ConfigureAwait(false); }
            catch { /* the final reply below decides */ }
            try { m = await AwaitReply(reply, id, "run", TimeSpan.FromSeconds(3), CancellationToken.None).ConfigureAwait(false); }
            catch { FinishRun(st); throw; }
        }
        else { FinishRun(st); throw LostErr(); }
        if (m == null) { FinishRun(st); throw LostErr(); }
        var res = ParseRun(m);
        res.Handle = st.Id;
        if (res.Detached)
        {
            lock (_mu) st.Detached = true;
            return res;
        }
        FinishRun(st);
        if (cancelled) throw new RunCancelledException(res, ct);
        return res;
    }

    internal static RunResult ParseRun(JsonObject m)
    {
        var r = new RunResult();
        if (JsonConv.Bool(m["detached"])) { r.Detached = true; r.Status = "running"; return r; }
        r.Status = JsonConv.Str(m["status"]) ?? "";
        r.Error = JsonConv.Str(m["error"]) ?? "";
        r.Limit = JsonConv.Str(m["limit"]) ?? "";
        r.Events = Strs(m["events"]);
        if (m["diagnostics"] is JsonArray ds) { r.Status = "check"; r.Diagnostics = Diags(ds); }
        if (JsonConv.Bool(m["ok"]))
        {
            r.Status = "done"; r.Done = true; r.Value = JsonConv.Plain(m["result"]);
            return r;
        }
        if (r.Status.Length == 0) r.Status = "error";
        r.Done = true;
        return r;
    }

    private static List<string> Strs(JsonNode? n)
        => n is JsonArray a ? a.Select(x => JsonConv.Str(x)).Where(x => x != null).Select(x => x!).ToList() : new List<string>();

    private static List<Diagnostic> Diags(JsonArray ds)
    {
        var o = new List<Diagnostic>();
        foreach (var d in ds)
            o.Add(new Diagnostic((int)(JsonConv.Num(d?["line"]) ?? 0), (int)(JsonConv.Num(d?["col"]) ?? 0), JsonConv.Str(d?["message"]) ?? "", JsonConv.Str(d?["hint"]) ?? ""));
        return o;
    }

    /// <summary>The host-side watchdog for one run. A synchronous infinite loop cannot be interrupted inside the
    /// engine and silences the driver entirely, so the host enforces the limit too: limit plus a grace period (the
    /// engine's own timer fires first on a healthy child), the clock paused while a waiting call is outstanding. On
    /// expiry it probes the run with a poll: no reply means the child is wedged, so it is killed and the session
    /// marked lost; a reply means the engine is alive and its own timer is authoritative.</summary>
    private async Task WatchAsync(RunState st)
    {
        var tick = TimeSpan.FromMilliseconds(25);
        var deadline = st.Limit + _rt.Cfg.WatchdogGrace;
        var elapsed = TimeSpan.Zero;
        var last = DateTime.UtcNow;
        while (true)
        {
            try { await Task.WhenAny(Task.Delay(tick, _stop.Token), _ch.Exited).ConfigureAwait(false); }
            catch (OperationCanceledException) { return; }
            if (_stop.IsCancellationRequested || _ch.Exited.IsCompleted) return;
            var now = DateTime.UtcNow;
            bool done, paused;
            lock (_mu) { done = st.Done; paused = st.Waiting > 0; }
            if (done) return;
            if (!paused) elapsed += now - last;
            last = now;
            if (elapsed < deadline) continue;
            JsonObject m;
            try { m = await RequestAsync("poll", new JsonObject { ["handle"] = st.Id }, TimeSpan.FromSeconds(2), CancellationToken.None).ConfigureAwait(false); }
            catch { return; } // the session was lost (killed) or is closed
            if (m["result"] is JsonObject res) { if (JsonConv.Bool(res["done"])) return; }
            else if (!JsonConv.Bool(m["ok"])) return; // the engine no longer knows the run
            elapsed = st.Limit; // alive and not finished: give the engine another grace
        }
    }

    public async Task<IReadOnlyList<Diagnostic>> CheckAsync(string src, CancellationToken ct = default)
    {
        var res = await MustOkAsync("check", new JsonObject { ["src"] = src }, ct).ConfigureAwait(false);
        return res["diagnostics"] is JsonArray ds ? Diags(ds) : new List<Diagnostic>();
    }

    public async Task<RunResult> PollAsync(string handle, TimeSpan wait = default, CancellationToken ct = default)
    {
        var p = new JsonObject { ["handle"] = handle };
        if (wait > TimeSpan.Zero) p["wait_ms"] = (long)wait.TotalMilliseconds;
        var m = await RequestAsync("poll", p, wait + _rt.Cfg.ReplyTimeout, ct).ConfigureAwait(false);
        if (!JsonConv.Bool(m["ok"])) throw new InvalidOperationException($"coderuntime: poll {handle}: {JsonConv.Str(m["error"]) ?? m["error"]?.ToJsonString()}");
        var v = m["result"] as JsonObject ?? new JsonObject();
        var r = new RunResult
        {
            Handle = handle, Status = JsonConv.Str(v["status"]) ?? "", Done = JsonConv.Bool(v["done"]), Error = JsonConv.Str(v["error"]) ?? "",
            Value = JsonConv.Plain(v["value"]), Events = Strs(v["events"]),
        };
        if (r.Done)
        {
            RunState? st;
            lock (_mu) _runs.TryGetValue(handle, out st);
            if (st != null) FinishRun(st);
        }
        return r;
    }

    public async Task<bool> CancelAsync(string handle, CancellationToken ct = default)
    {
        RunState? st;
        lock (_mu) _runs.TryGetValue(handle, out st);
        JsonObject res;
        try { res = await MustOkAsync("cancel", new JsonObject { ["run"] = handle }, ct).ConfigureAwait(false); }
        finally { st?.Cts.Cancel(); }
        return JsonConv.Bool(res["cancelled"]);
    }

    public async Task<IReadOnlyList<Var>> VarsAsync(CancellationToken ct = default)
    {
        var res = await MustOkAsync("session.vars", new JsonObject { ["session"] = _id }, ct).ConfigureAwait(false);
        var outp = new List<Var>();
        if (res["vars"] is JsonArray a)
            foreach (var x in a)
                outp.Add(new Var(JsonConv.Str(x?["name"]) ?? "", JsonConv.PlainObject(x)));
        return outp.OrderBy(v => v.Name, StringComparer.Ordinal).ToList();
    }

    public async Task ResetAsync(CancellationToken ct = default)
        => await MustOkAsync("session.reset", new JsonObject { ["session"] = _id }, ct).ConfigureAwait(false);

    public async Task SetOperationsAsync(IReadOnlyList<Operation> ops, CancellationToken ct = default)
    {
        SetOps(ops);
        var p = new JsonObject { ["operations"] = OpsWire(ops) };
        if (_limits != null) p["limits"] = JsonConv.Node(_limits);
        await MustOkAsync("create", p, ct).ConfigureAwait(false);
    }
}

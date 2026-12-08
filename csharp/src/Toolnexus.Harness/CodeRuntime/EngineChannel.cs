using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Toolnexus.CodeRuntime;

/// <summary>Plain-CLR / JsonNode conversions for protocol messages.</summary>
internal static class JsonConv
{
    /// <summary>JsonNode to plain CLR: object =&gt; Dictionary, array =&gt; List, integral number =&gt; long, other number =&gt; double.</summary>
    public static object? Plain(JsonNode? n)
    {
        switch (n)
        {
            case null: return null;
            case JsonObject o:
                var d = new Dictionary<string, object?>();
                foreach (var kv in o) d[kv.Key] = Plain(kv.Value);
                return d;
            case JsonArray a:
                return a.Select(Plain).ToList();
            case JsonValue v:
                if (v.TryGetValue(out string? s)) return s;
                if (v.TryGetValue(out bool b)) return b;
                if (v.TryGetValue(out long l)) return l;
                if (v.TryGetValue(out double dbl)) return dbl;
                var je = v.GetValue<JsonElement>();
                return je.ValueKind switch
                {
                    JsonValueKind.String => je.GetString(),
                    JsonValueKind.True => true,
                    JsonValueKind.False => false,
                    JsonValueKind.Number => je.TryGetInt64(out var x) ? x : je.GetDouble(),
                    _ => null,
                };
        }
        return null;
    }

    public static Dictionary<string, object?> PlainObject(JsonNode? n) => Plain(n) as Dictionary<string, object?> ?? new Dictionary<string, object?>();

    /// <summary>A CLR value to a JsonNode ("undefined"/null =&gt; null).</summary>
    public static JsonNode? Node(object? v)
    {
        switch (v)
        {
            case null: return null;
            case JsonNode n: return n.DeepClone();
            default: return JsonSerializer.SerializeToNode(v);
        }
    }

    public static double? Num(JsonNode? n) => n is JsonValue v && v.TryGetValue(out double d) ? d : null;
    public static string? Str(JsonNode? n) => n is JsonValue v && v.TryGetValue(out string? s) ? s : null;
    public static bool Bool(JsonNode? n) => n is JsonValue v && v.TryGetValue(out bool b) && b;
}

/// <summary>
/// The wire to one engine child: spawn, JSON lines in and out, request/reply correlation, stdin close. The session
/// is built on this layer; so is the conformance replayer, which drives the same code path the host uses.
/// </summary>
internal sealed class EngineChannel
{
    private readonly Process _p;
    private readonly object _wmu = new();
    private readonly object _mu = new();
    private readonly Dictionary<long, TaskCompletionSource<JsonObject?>> _waits = new();
    private readonly StringBuilder _tail = new();
    private readonly TaskCompletionSource _exited = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private long _nextId;

    /// <summary>An engine-initiated <c>{"call":{...}}</c>. Must not block (it runs on the read loop).</summary>
    public Action<JsonObject>? OnCall { get; set; }

    /// <summary>An engine <c>{"log":text,"run":R}</c> line: (run, text). Must not block.</summary>
    public Action<string, string>? OnLog { get; set; }

    /// <summary>Completes when the process has exited and its stdout is drained.</summary>
    public Task Exited => _exited.Task;

    public int Pid => _p.Id;

    private EngineChannel(Process p) { _p = p; }

    /// <summary>The last 4 KiB of the engine's stderr (error context).</summary>
    public string StderrTail
    {
        get { lock (_tail) return _tail.ToString().Trim(); }
    }

    public static EngineChannel Start(string exe, IEnumerable<string> args, IDictionary<string, string>? env = null)
    {
        var psi = new ProcessStartInfo(exe)
        {
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false,
            StandardOutputEncoding = new UTF8Encoding(false), StandardErrorEncoding = new UTF8Encoding(false),
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        if (env != null) foreach (var kv in env) psi.Environment[kv.Key] = kv.Value;
        var p = new Process { StartInfo = psi, EnableRaisingEvents = true };
        var ch = new EngineChannel(p);
        p.ErrorDataReceived += (_, e) =>
        {
            if (e.Data == null) return;
            lock (ch._tail)
            {
                ch._tail.Append(e.Data).Append('\n');
                if (ch._tail.Length > 4096) ch._tail.Remove(0, ch._tail.Length - 4096);
            }
        };
        p.Start();
        p.BeginErrorReadLine();
        _ = Task.Run(ch.ReadLoop);
        return ch;
    }

    private async Task ReadLoop()
    {
        try
        {
            string? line;
            while ((line = await _p.StandardOutput.ReadLineAsync().ConfigureAwait(false)) != null)
            {
                if (line.Length == 0) continue;
                JsonObject? m;
                try { m = JsonNode.Parse(line) as JsonObject; } catch { continue; }
                if (m != null) Dispatch(m);
            }
        }
        catch { /* pipe closed */ }
        try { await _p.WaitForExitAsync().ConfigureAwait(false); } catch { /* gone */ }
        FailAllWaits();
        _exited.TrySetResult();
    }

    private void Dispatch(JsonObject m)
    {
        if (m["call"] is JsonObject c) { OnCall?.Invoke(c); return; }
        if (m["log"] is JsonValue lv && lv.TryGetValue(out string? txt))
        {
            OnLog?.Invoke(JsonConv.Str(m["run"]) ?? "", txt ?? "");
            return;
        }
        if (JsonConv.Num(m["id"]) is { } idf)
        {
            TaskCompletionSource<JsonObject?>? tcs;
            lock (_mu)
            {
                _waits.Remove((long)idf, out tcs);
            }
            tcs?.TrySetResult(m);
        }
    }

    /// <summary>Writes one JSON line to the child's stdin (raw UTF-8 bytes, serialised).</summary>
    public void Write(JsonObject msg)
    {
        var bytes = Encoding.UTF8.GetBytes(msg.ToJsonString() + "\n");
        lock (_wmu)
        {
            var s = _p.StandardInput.BaseStream;
            s.Write(bytes, 0, bytes.Length);
            s.Flush();
        }
    }

    /// <summary>Sends a request and returns its id and the pending reply (null when the channel closes first).</summary>
    public (Task<JsonObject?> Reply, long Id) Send(string method, JsonObject? p)
    {
        var tcs = new TaskCompletionSource<JsonObject?>(TaskCreationOptions.RunContinuationsAsynchronously);
        long id;
        lock (_mu) { id = ++_nextId; _waits[id] = tcs; }
        var msg = new JsonObject { ["id"] = id, ["method"] = method };
        if (p != null) msg["params"] = p;
        try { Write(msg); }
        catch (Exception e)
        {
            DropWait(id);
            var tail = StderrTail;
            throw new IOException("coderuntime: writing to engine: " + e.Message + (tail.Length > 0 ? " (engine stderr: " + tail + ")" : ""), e);
        }
        return (tcs.Task, id);
    }

    public void DropWait(long id)
    {
        lock (_mu) _waits.Remove(id);
    }

    /// <summary>Completes every pending request with null (the channel is closed or the session lost).</summary>
    public void FailAllWaits()
    {
        List<TaskCompletionSource<JsonObject?>> all;
        lock (_mu) { all = _waits.Values.ToList(); _waits.Clear(); }
        foreach (var t in all) t.TrySetResult(null);
    }

    public void CloseStdin()
    {
        lock (_wmu)
        {
            try { _p.StandardInput.Close(); } catch { /* closed */ }
        }
    }

    public void Kill()
    {
        try { if (!_p.HasExited) _p.Kill(); } catch { /* gone */ }
    }
}

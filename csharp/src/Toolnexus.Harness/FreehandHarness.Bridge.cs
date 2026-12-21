using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Toolnexus.Harness;

/// <summary>The host tools bash can reach through tn-tool, by name.</summary>
internal sealed class ToolSet
{
    internal readonly Toolkit? Base;
    internal readonly Dictionary<string, ITool> ByKey = new(StringComparer.Ordinal);
    internal readonly List<string> Names = new(); // code-point order

    internal ToolSet(Toolkit? baseToolkit, IEnumerable<ITool> tools)
    {
        Base = baseToolkit;
        foreach (var t in tools)
        {
            if (ByKey.ContainsKey(t.Name)) continue;
            ByKey[t.Name] = t;
            Names.Add(t.Name);
        }
        Names.Sort(FreehandUtil.CodePointComparer.Instance);
    }
}

/// <summary>
/// The tool bridge: a private 0700 directory holding the tn-tool script and a request FIFO the host reads. tn-tool writes
/// one line (<c>REPLYFIFO TAB base64(request)</c>, or <c>REPLYFIFO TAB @FILE</c> when long) and reads the answer from its own
/// reply FIFO. No network listener, nothing outside the directory is reachable.
/// </summary>
internal sealed class Bridge
{
    private sealed class BridgeRun
    {
        internal CancellationToken Ct;
        internal ToolSet Set = null!;
        internal string Parent = "";
        internal RunInfo? Run;
        internal Func<IReadOnlyList<ContentPart>, List<string>>? Save;
    }

    internal readonly string Dir;
    private readonly int _fd;
    private readonly Func<long> _seq;
    private readonly Func<RunInfo?, LlmClient.Hooks?> _hooks;
    private readonly CancellationTokenSource _closed = new();
    private readonly Thread _reader;
    private readonly object _mu = new();
    private readonly Dictionary<string, BridgeRun> _runs = new();
    private readonly ConcurrentDictionary<Task, byte> _handlers = new();
    private volatile bool _closing;
    private int _closeOnce;

    private const int DrainWindowMs = 150;
    private const int CloseGraceMs = 2000;
    private const string ClosedReply = "tn-tool: bridge closed\n";
    internal const string UsageLine = "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]";

    private Bridge(string dir, int fd, Func<long> seq, Func<RunInfo?, LlmClient.Hooks?> hooks)
    {
        Dir = dir;
        _fd = fd;
        _seq = seq;
        _hooks = hooks;
        _reader = new Thread(ReadLoop) { IsBackground = true, Name = "freehand-bridge" };
    }

    /// <summary>For tests: a bridge with no FIFO and no reader, only <see cref="Dispatch"/> and the run registry.</summary>
    internal static Bridge ForDispatchTest(string dir, Func<long> seq, Func<RunInfo?, LlmClient.Hooks?> hooks, bool closed)
    {
        var b = new Bridge(dir, -1, seq, hooks);
        if (closed) b._closed.Cancel();
        return b;
    }

    internal void RegisterForTest(string token, ToolSet set, string parent, Func<IReadOnlyList<ContentPart>, List<string>>? save)
    {
        lock (_mu) _runs[token] = new BridgeRun { Ct = CancellationToken.None, Set = set, Parent = parent, Save = save };
    }

    internal static Bridge Start(Func<long> seq, Func<RunInfo?, LlmClient.Hooks?> hooks)
    {
        if (OperatingSystem.IsWindows()) throw new PlatformNotSupportedException("the tool bridge needs a POSIX system (named pipes)");
        var dir = Path.GetFullPath(Path.Combine(Path.GetTempPath(), "toolnexus-freehand-" + Guid.NewGuid().ToString("N")[..12]));
        Directory.CreateDirectory(dir);
        try
        {
            File.SetUnixFileMode(dir, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            var script = Path.Combine(dir, "tn-tool");
            File.WriteAllText(script, TnToolScript.Text, new UTF8Encoding(false));
            File.SetUnixFileMode(script, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            var req = Path.Combine(dir, "req");
            if (Native.mkfifo(req, 384) != 0) throw new IOException("mkfifo failed (errno " + Marshal.GetLastPInvokeError() + ")");
            var fd = Native.open(req, Native.ORdwr | Native.NonBlock | Native.CloExec);
            if (fd < 0) throw new IOException("open of the request FIFO failed (errno " + Marshal.GetLastPInvokeError() + ")");
            var b = new Bridge(dir, fd, seq, hooks);
            b._reader.Start();
            return b;
        }
        catch
        {
            try { Directory.Delete(dir, true); } catch { /* best effort */ }
            throw;
        }
    }

    /// <summary>Registers one bash call so tn-tool calls it makes (identified by the returned token) run for it.</summary>
    internal string Enter(CancellationToken ct, ToolSet set, string parent, RunInfo? run, Func<IReadOnlyList<ContentPart>, List<string>>? save, out IDisposable leave)
    {
        var token = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
        lock (_mu) _runs[token] = new BridgeRun { Ct = ct, Set = set, Parent = parent, Run = run, Save = save };
        leave = new Leaver(() => { lock (_mu) _runs.Remove(token); });
        return token;
    }

    private sealed class Leaver(Action a) : IDisposable
    {
        public void Dispose() => a();
    }

    // ---------------------------------------------------------------- reading requests

    private void ReadLoop()
    {
        var buf = new byte[4096];
        var pending = new List<byte>();
        long drainUntil = 0;
        var fds = new Native.PollFd[1];
        while (true)
        {
            if (_closing && drainUntil == 0) drainUntil = Environment.TickCount64 + DrainWindowMs;
            if (drainUntil != 0 && Environment.TickCount64 >= drainUntil) return;
            fds[0] = new Native.PollFd { Fd = _fd, Events = Native.PollIn };
            var rc = Native.poll(fds, 1, 20);
            if (rc <= 0) continue;
            nint n;
            unsafe
            {
                fixed (byte* p = buf) n = Native.read(_fd, p, buf.Length);
            }
            if (n <= 0) continue;
            for (var i = 0; i < n; i++)
            {
                if (buf[i] != (byte)'\n') { pending.Add(buf[i]); continue; }
                var line = Encoding.UTF8.GetString(pending.ToArray());
                pending.Clear();
                var t = Task.Run(() => Handle(line));
                _handlers[t] = 0;
                t.ContinueWith(x => _handlers.TryRemove(x, out _), TaskScheduler.Default);
            }
        }
    }

    internal void Close()
    {
        if (Interlocked.Exchange(ref _closeOnce, 1) != 0) return;
        _closed.Cancel();
        var req = Path.Combine(Dir, "req");
        var tomb = Path.Combine(Dir, "req.closed");
        try
        {
            File.CreateSymbolicLink(tomb, "tn-tool/closed");
            File.Move(tomb, req, true);
        }
        catch
        {
            try { File.Delete(req); } catch { /* gone */ }
        }
        _closing = true;
        _reader.Join();
        Native.close(_fd);
        try { Task.WaitAll(_handlers.Keys.ToArray(), TimeSpan.FromSeconds(CloseGraceMs / 1000.0 + 3)); } catch { /* handlers never throw */ }
        Exception? err = null;
        for (var i = 0; i < 3; i++)
        {
            try
            {
                Directory.Delete(Dir, true);
                return;
            }
            catch (DirectoryNotFoundException) { return; }
            catch (Exception e)
            {
                err = e;
                Thread.Sleep(10);
            }
        }
        if (err != null) throw err;
    }

    private bool InDir(string p, string prefix)
    {
        try { return Path.GetFullPath(Path.GetDirectoryName(p) ?? "") == Dir && Path.GetFileName(p).StartsWith(prefix, StringComparison.Ordinal); }
        catch { return false; }
    }

    private async Task Handle(string line)
    {
        var tab = line.IndexOf('\t');
        if (tab < 0) return;
        var replyPath = line[..tab];
        var payload = line[(tab + 1)..];
        if (!InDir(replyPath, "r.")) return; // no reply path we may write to
        byte[]? body = null;
        var ok = true;
        if (payload.StartsWith('@'))
        {
            var qp = payload[1..];
            try
            {
                if (!InDir(qp, "q.")) ok = false;
                else
                {
                    var fi = new FileInfo(qp);
                    if (!fi.Exists || fi.LinkTarget != null) ok = false;
                    else
                    {
                        body = File.ReadAllBytes(qp);
                        try { File.Delete(qp); } catch { /* gone */ }
                    }
                }
            }
            catch { ok = false; }
        }
        else
        {
            try { body = Convert.FromBase64String(payload); }
            catch (FormatException) { ok = false; }
        }
        var status = "exit 2";
        var output = "tn-tool: bad request\n";
        BridgeRun? run = null;
        if (ok && body != null)
        {
            var d = await Dispatch(body).ConfigureAwait(false);
            run = (BridgeRun?)d.Run;
            status = d.Status;
            output = d.Output;
        }
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(run?.Ct ?? CancellationToken.None);
        if (run == null) cts.CancelAfter(5000);
        using var grace = _closed.Token.Register(() => { _ = Task.Delay(CloseGraceMs).ContinueWith(_ => { try { cts.Cancel(); } catch (ObjectDisposedException) { } }); });
        WriteReply(cts.Token, replyPath, Encoding.UTF8.GetBytes(status + "\n" + output));
    }

    // ---------------------------------------------------------------- dispatch

    internal async Task<(object? Run, string Status, string Output)> Dispatch(byte[] body)
    {
        var s = Encoding.UTF8.GetString(body);
        string rawArgs = "";
        var hasArgs = false;
        var ai = s.IndexOf(",\"args\":", StringComparison.Ordinal);
        if (ai >= 0 && s.EndsWith('}'))
        {
            rawArgs = s[(ai + 8)..^1];
            s = s[..ai] + "}";
            hasArgs = true;
        }
        string op, name, run;
        try
        {
            using var doc = JsonDocument.Parse(s);
            if (doc.RootElement.ValueKind != JsonValueKind.Object) return (null, "exit 2", UsageLine + "\n");
            string F(string k)
            {
                string v = "";
                foreach (var p in doc.RootElement.EnumerateObject())
                    if (string.Equals(p.Name, k, StringComparison.OrdinalIgnoreCase) && p.Value.ValueKind == JsonValueKind.String) v = p.Value.GetString() ?? "";
                return v;
            }
            op = F("op");
            name = F("name");
            run = F("run");
        }
        catch (JsonException) { return (null, "exit 2", UsageLine + "\n"); }
        if (_closed.IsCancellationRequested) return (null, "err", ClosedReply);
        BridgeRun? br;
        lock (_mu) _runs.TryGetValue(run, out br);
        if (br == null) return (null, "exit 2", "tn-tool: no tool bridge in this shell\n");
        var set = br.Set;
        (BridgeRun?, string, string) Unknown() => (br, "exit 2", "tn-tool: unknown tool " + name + "\n");
        switch (op)
        {
            case "list":
                var sb = new StringBuilder();
                foreach (var n in set.Names)
                {
                    if (!n.StartsWith(name, StringComparison.Ordinal)) continue;
                    sb.Append(n).Append(" - ").Append(ListDesc(set.ByKey[n].Description)).Append('\n');
                }
                return (br, "ok", sb.ToString());
            case "help":
                if (!set.ByKey.TryGetValue(name, out var ht)) return Unknown();
                return (br, "ok", ht.Name + "\n" + ht.Description + "\n" + CompactJson(ht.InputSchema) + "\n");
            case "call":
                if (!set.ByKey.TryGetValue(name, out var t)) return Unknown();
                IDictionary<string, object?> args = new Dictionary<string, object?>();
                if (hasArgs)
                {
                    object? v;
                    try
                    {
                        using var d = JsonDocument.Parse(rawArgs);
                        v = Json.FromElement(d.RootElement);
                    }
                    catch (JsonException e) { return (br, "exit 2", "tn-tool: invalid JSON arguments: " + FreehandHarness.Detail(e.Message) + "\n"); }
                    if (v is not Dictionary<string, object?> m) return (br, "exit 2", "tn-tool: invalid JSON arguments: not a JSON object\n");
                    args = m;
                }
                ToolResult res;
                try { res = await CallTool(br, t, args).ConfigureAwait(false); }
                catch (PendingException) { return (br, "exit 1", "tn-tool: " + t.Name + " needs host input and cannot run from bash\n"); }
                catch (HookException he) { return (br, "exit 1", "tn-tool: hook error: " + he.Message + "\n"); }
                catch (Exception e) { return _closed.IsCancellationRequested ? (br, "err", ClosedReply) : (br, "err", e.Message); }
                if (_closed.IsCancellationRequested) return (br, "err", ClosedReply);
                var outp = WithPartLines(res.Output, br, res.Parts);
                return (br, res.IsError ? "err" : "ok", outp);
        }
        return (br, "exit 2", UsageLine + "\n");
    }

    private sealed class PendingException : Exception { }
    private sealed class HookException(Exception inner) : Exception(inner.Message, inner) { }

    private async Task<ToolResult> CallTool(BridgeRun run, ITool t, IDictionary<string, object?> args)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(run.Ct, _closed.Token);
        var ct = cts.Token;
        var id = run.Parent + "." + _seq().ToString(System.Globalization.CultureInfo.InvariantCulture);
        var h = _hooks(run.Run);
        var old = RunInfo.Set(run.Run);
        try
        {
            if (h?.BeforeTool != null)
            {
                LlmClient.ToolOverride? ov;
                try { ov = h.BeforeTool(new LlmClient.BeforeToolEvent(t.Name, args, id, 0, t.Hints, run.Parent)); }
                catch (Exception e) { throw new HookException(e); }
                if (ov?.Result != null) return ov.Result; // denied or answered by the gate; the tool does not run
                if (ov?.Args != null) args = ov.Args;
            }
            var cur = run.Set.Base?.Tools().FirstOrDefault(x => x.Name == t.Name);
            if (cur == null) return ToolResult.Error("Unknown tool: " + t.Name);
            ToolResult res;
            try { res = await cur.ExecuteAsync(args, new ToolContext(null, ct, null, id)).ConfigureAwait(false); }
            catch (OperationCanceledException) { throw; }
            catch (Exception e) { res = ToolResult.Error($"tool {t.Name} panicked: {e.Message}"); }
            if (res.Metadata != null && res.Metadata.ContainsKey("pending")) throw new PendingException();
            if (h?.AfterTool != null)
            {
                LlmClient.ToolOverride? ov;
                try { ov = h.AfterTool(new LlmClient.AfterToolEvent(t.Name, args, res, id, 0, run.Parent)); }
                catch (Exception e) { throw new HookException(e); }
                if (ov?.Result != null) res = ov.Result;
            }
            return res;
        }
        finally { RunInfo.Set(old); }
    }

    private static string WithPartLines(string output, BridgeRun run, IReadOnlyList<ContentPart>? parts)
    {
        if (parts == null || parts.Count == 0 || run.Save == null) return output;
        var lines = run.Save(parts);
        if (lines.Count == 0) return output;
        if (output != "" && !output.EndsWith('\n')) output += "\n";
        return output + string.Join("\n", lines) + "\n";
    }

    internal static string ListDesc(string d)
    {
        var nl = d.IndexOf('\n');
        var first = (nl >= 0 ? d[..nl] : d).Trim();
        var runes = first.EnumerateRunes().ToList();
        if (runes.Count > 120) return string.Concat(runes.Take(120).Select(r => r.ToString())) + "…";
        return first;
    }

    internal static string CompactJson(object? v) => v == null ? "{}" : FreehandUtil.Marshal(v, false);

    // ---------------------------------------------------------------- reply FIFO

    private static void WriteReply(CancellationToken ct, string path, byte[] data)
    {
        try
        {
            var fi = new FileInfo(path);
            if (!fi.Exists || fi.LinkTarget != null) return;
            var fd = -1;
            var delay = 1;
            while (true)
            {
                fd = Native.open(path, Native.OWronly | Native.NonBlock | Native.CloExec);
                if (fd >= 0) break;
                var errno = Marshal.GetLastPInvokeError();
                if (errno != Native.ENxio && errno != Native.EIntr) return;
                if (ct.WaitHandle.WaitOne(delay)) return;
                if (delay < 50) delay *= 2;
            }
            try
            {
                var off = 0;
                var fds = new Native.PollFd[1];
                while (off < data.Length && !ct.IsCancellationRequested)
                {
                    nint n;
                    unsafe
                    {
                        fixed (byte* p = data) n = Native.write(fd, p + off, data.Length - off);
                    }
                    if (n > 0) { off += (int)n; continue; }
                    var errno = Marshal.GetLastPInvokeError();
                    if (errno == Native.EAgain || errno == Native.EIntr)
                    {
                        fds[0] = new Native.PollFd { Fd = fd, Events = Native.PollOut };
                        Native.poll(fds, 1, 50);
                        continue;
                    }
                    return; // the reader went away (EPIPE) or another error
                }
            }
            finally { Native.close(fd); }
        }
        finally
        {
            try { File.Delete(path); } catch { /* gone */ }
        }
    }

    private static unsafe class Native
    {
        // O_NONBLOCK and O_CLOEXEC differ between Linux and macOS; O_RDONLY/WRONLY/RDWR do not.
        internal const int OWronly = 1;
        internal const int ORdwr = 2;
        internal static readonly int NonBlock = OperatingSystem.IsMacOS() ? 0x4 : 0x800;
        internal static readonly int CloExec = OperatingSystem.IsMacOS() ? 0x1000000 : 0x80000;
        internal const short PollIn = 1;
        internal const short PollOut = 4;
        internal const int EIntr = 4;
        internal const int ENxio = 6;
        internal static readonly int EAgain = OperatingSystem.IsMacOS() ? 35 : 11;

        [StructLayout(LayoutKind.Sequential)]
        internal struct PollFd
        {
            public int Fd;
            public short Events;
            public short Revents;
        }

        [DllImport("libc", SetLastError = true)] internal static extern int mkfifo([MarshalAs(UnmanagedType.LPUTF8Str)] string path, uint mode);
        // open is variadic in C; the mode argument is never used (no O_CREAT), so it is left out
        [DllImport("libc", SetLastError = true)] internal static extern int open([MarshalAs(UnmanagedType.LPUTF8Str)] string path, int flags);
        [DllImport("libc", SetLastError = true)] internal static extern nint read(int fd, byte* buf, nint count);
        [DllImport("libc", SetLastError = true)] internal static extern nint write(int fd, byte* buf, nint count);
        [DllImport("libc", SetLastError = true)] internal static extern int close(int fd);
        [DllImport("libc", SetLastError = true)] internal static extern int poll([In, Out] PollFd[] fds, ulong nfds, int timeout);
    }
}

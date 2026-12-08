using System.Globalization;
using System.Text.Json.Nodes;

namespace Toolnexus.CodeRuntime;

/// <summary>A node or bun runtime: one engine child per session, all running the shared driver (protocol v1).</summary>
internal sealed class EngineRuntime : ICodeRuntime
{
    private readonly CodeRuntimes.Engine _e;
    internal readonly RuntimeConfig Cfg;
    private readonly object _mu = new();
    private readonly HashSet<EngineSession> _sessions = new();
    private long _n;
    private bool _shut;

    private EngineRuntime(CodeRuntimes.Engine e, RuntimeConfig cfg) { _e = e; Cfg = cfg.WithDefaults(); }

    /// <summary>Resolves the engine now (missing or too old throws <see cref="RuntimeUnavailableException"/>).</summary>
    public static EngineRuntime Create(string name, RuntimeConfig cfg) => new(CodeRuntimes.ResolveEngine(name, cfg), cfg);

    public string Name => _e.Name;
    public string Version => _e.Version;

    internal void Forget(EngineSession s)
    {
        lock (_mu) _sessions.Remove(s);
    }

    public void Close()
    {
        List<EngineSession> all;
        lock (_mu) { _shut = true; all = _sessions.ToList(); }
        foreach (var s in all) s.Close();
    }

    /// <summary>Spawns one engine child for the session, completes the protocol handshake (version, create,
    /// session.open) and records the child in the process ledger before any script runs.</summary>
    public async Task<ICodeSession> OpenAsync(IReadOnlyList<Operation>? ops = null, SessionOptions? options = null, CancellationToken ct = default)
    {
        options ??= new SessionOptions();
        long n;
        lock (_mu)
        {
            if (_shut) throw new InvalidOperationException("coderuntime: runtime is closed");
            n = ++_n;
        }
        var id = string.IsNullOrEmpty(options.Id) ? string.Create(CultureInfo.InvariantCulture, $"s{Environment.ProcessId}-{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}-{n}") : options.Id!;
        var driver = string.IsNullOrEmpty(Cfg.DriverPath) ? Driver.Ensure(Cfg.StateDir) : Cfg.DriverPath!;
        var started = DateTime.UtcNow;
        EngineChannel ch;
        try
        {
            ch = EngineChannel.Start(_e.Path, new[] { driver, "--toolnexus-proc=" + id }, new Dictionary<string, string> { ["TOOLNEXUS_PROC"] = id });
        }
        catch (Exception e) { throw new InvalidOperationException($"coderuntime: starting {_e.Name}: {e.Message}", e); }
        var s = new EngineSession(this, id, ch, ops ?? Array.Empty<Operation>(), options);
        using (var hc = CancellationTokenSource.CreateLinkedTokenSource(ct))
        {
            hc.CancelAfter(TimeSpan.FromSeconds(15));
            try { await s.HandshakeAsync(hc.Token).ConfigureAwait(false); }
            catch
            {
                s.KillNow();
                await Task.WhenAny(ch.Exited, Task.Delay(2000)).ConfigureAwait(false);
                throw;
            }
        }
        try
        {
            var stamp = started.ToString(Ledger.TimeFormat, CultureInfo.InvariantCulture);
            s.Entry = new Entry
            {
                Pid = ch.Pid, StartedAt = stamp, ProcStart = Native.ProcStartTime(ch.Pid) ?? "", HostPid = Environment.ProcessId,
                HostStartedAt = Ledger.HostStartedAt(), Runtime = _e.Name, RuntimeVersion = _e.Version, SessionId = id, LastSeenAt = stamp,
            };
            Ledger.WriteEntry(Cfg.StateDir, s.Entry);
        }
        catch (Exception e)
        {
            s.KillNow();
            await Task.WhenAny(ch.Exited, Task.Delay(2000)).ConfigureAwait(false);
            throw new InvalidOperationException("coderuntime: writing ledger entry: " + e.Message, e);
        }
        lock (_mu) _sessions.Add(s);
        s.StartHeartbeat();
        return s;
    }
}

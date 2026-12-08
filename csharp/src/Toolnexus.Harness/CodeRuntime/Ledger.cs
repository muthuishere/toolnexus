using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Toolnexus.CodeRuntime;

/// <summary>
/// One ledger file: a runtime child this host started (SPEC §8D.2). It is written before the child runs its
/// first script and removed when the child is closed, so a file that outlives its host marks a child that may
/// need reaping. Field names, file naming and timestamps match the Go reference so one ledger serves both.
/// </summary>
public class Entry
{
    [JsonPropertyName("pid")] public int Pid { get; set; }
    [JsonPropertyName("startedAt")] public string StartedAt { get; set; } = "";
    [JsonPropertyName("procStart")] public string ProcStart { get; set; } = "";
    [JsonPropertyName("hostPid")] public int HostPid { get; set; }
    [JsonPropertyName("hostStartedAt")] public string HostStartedAt { get; set; } = "";
    [JsonPropertyName("runtime")] public string Runtime { get; set; } = "";
    [JsonPropertyName("runtimeVersion")] public string RuntimeVersion { get; set; } = "";
    [JsonPropertyName("sessionId")] public string SessionId { get; set; } = "";
    [JsonPropertyName("lastSeenAt")] public string LastSeenAt { get; set; } = "";

    internal Entry Copy() => (Entry)MemberwiseClone();
}

/// <summary>A ledger entry plus what is true of it right now.</summary>
public class ProcInfo : Entry
{
    /// <summary>The ledger file.</summary>
    [JsonIgnore] public string Path { get; set; } = "";

    /// <summary>True for children of this very host process.</summary>
    [JsonPropertyName("current")] public bool Current { get; set; }
    [JsonPropertyName("hostAlive")] public bool HostAlive { get; set; }
    [JsonPropertyName("childAlive")] public bool ChildAlive { get; set; }

    /// <summary>True when the child's pid is live but its start time differs (the pid now belongs to someone else).</summary>
    [JsonPropertyName("pidReused")] public bool PidReused { get; set; }
}

/// <summary>What <see cref="Ledger.ReapStale"/> did (or would do) with one entry.</summary>
public sealed class ReapResult : ProcInfo
{
    /// <summary>One of: killed, would-kill, removed, would-remove (child gone, pid reused or start time unverifiable: nothing killed).</summary>
    [JsonPropertyName("action")] public string Action { get; set; } = "";
    [JsonPropertyName("reason")] public string Reason { get; set; } = "";
}

/// <summary>The toolnexus state directory and the process ledger under it (library API; this port has no CLI,
/// so <c>procs list</c> / <c>procs reap</c> are <see cref="ListProcs"/> and <see cref="ReapStale"/>).</summary>
public static class Ledger
{
    /// <summary>UTC RFC 3339 with whole seconds, as Go formats it.</summary>
    internal const string TimeFormat = "yyyy-MM-dd'T'HH:mm:ss'Z'";

    private static readonly JsonSerializerOptions Json = new() { WriteIndented = true };

    /// <summary>TOOLNEXUS_STATE_DIR, else XDG_STATE_HOME/toolnexus, else ~/Library/Application Support/toolnexus (macOS),
    /// %LOCALAPPDATA%\toolnexus (Windows), ~/.local/state/toolnexus.</summary>
    public static string StateDir()
    {
        var d = Environment.GetEnvironmentVariable("TOOLNEXUS_STATE_DIR");
        if (!string.IsNullOrEmpty(d)) return d;
        if (OperatingSystem.IsWindows())
        {
            var la = Environment.GetEnvironmentVariable("LOCALAPPDATA");
            if (!string.IsNullOrEmpty(la)) return Path.Combine(la, "toolnexus");
        }
        else
        {
            var xdg = Environment.GetEnvironmentVariable("XDG_STATE_HOME");
            if (!string.IsNullOrEmpty(xdg)) return Path.Combine(xdg, "toolnexus");
        }
        var home = Environment.GetEnvironmentVariable("HOME");
        if (string.IsNullOrEmpty(home)) home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        if (string.IsNullOrEmpty(home)) return Path.Combine(Path.GetTempPath(), "toolnexus");
        if (OperatingSystem.IsMacOS()) return Path.Combine(home, "Library", "Application Support", "toolnexus");
        if (OperatingSystem.IsWindows()) return Path.Combine(home, "AppData", "Local", "toolnexus");
        return Path.Combine(home, ".local", "state", "toolnexus");
    }

    /// <summary>Where the ledger keeps one JSON file per engine child.</summary>
    public static string ProcsDir(string? stateDir = null)
        => Path.Combine(string.IsNullOrEmpty(stateDir) ? StateDir() : stateDir, "procs");

    internal static string EntryPath(string? stateDir, string sessionId) => Path.Combine(ProcsDir(stateDir), Sanitize(sessionId) + ".json");

    private static string Sanitize(string s)
        => new(s.Select(c => c is >= 'a' and <= 'z' or >= 'A' and <= 'Z' or >= '0' and <= '9' or '-' or '_' or '.' ? c : '_').ToArray());

    internal static string Now() => DateTime.UtcNow.ToString(TimeFormat, CultureInfo.InvariantCulture);

    private static string? _hostStart;
    private static readonly object HostGate = new();

    /// <summary>This process's OS start time in the same format as <see cref="Entry.ProcStart"/> ("" when unreadable).</summary>
    internal static string HostStartedAt()
    {
        lock (HostGate) return _hostStart ??= Native.ProcStartTime(Environment.ProcessId) ?? "";
    }

    internal static void WriteEntry(string? stateDir, Entry e)
    {
        Directory.CreateDirectory(ProcsDir(stateDir));
        var path = EntryPath(stateDir, e.SessionId);
        var tmp = Path.Combine(Path.GetDirectoryName(path)!, ".tmp-" + Guid.NewGuid().ToString("N"));
        File.WriteAllText(tmp, JsonSerializer.Serialize(e, Json));
        File.Move(tmp, path, overwrite: true);
    }

    internal static void RemoveEntry(string? stateDir, string sessionId)
    {
        try { File.Delete(EntryPath(stateDir, sessionId)); } catch { /* gone */ }
    }

    private static Entry? ReadEntry(string path)
    {
        try
        {
            var e = JsonSerializer.Deserialize<Entry>(File.ReadAllText(path));
            return e is { Pid: > 0 } ? e : null;
        }
        catch { return null; }
    }

    private static ProcInfo Info(string path, Entry e)
    {
        var pi = new ProcInfo
        {
            Pid = e.Pid, StartedAt = e.StartedAt, ProcStart = e.ProcStart, HostPid = e.HostPid, HostStartedAt = e.HostStartedAt,
            Runtime = e.Runtime, RuntimeVersion = e.RuntimeVersion, SessionId = e.SessionId, LastSeenAt = e.LastSeenAt, Path = path,
        };
        var hs = HostStartedAt();
        pi.Current = e.HostPid == Environment.ProcessId && (e.HostStartedAt == "" || hs == "" || e.HostStartedAt == hs);
        pi.HostAlive = HostAlive(e);
        if (Native.PidAlive(e.Pid))
        {
            pi.ChildAlive = true;
            // The child counts as ours only when its live start time matches; an unreadable start time
            // cannot be verified, so it is never killed.
            var cur = Native.ProcStartTime(e.Pid);
            if (cur == null || e.ProcStart == "" || cur != e.ProcStart)
            {
                pi.ChildAlive = false;
                pi.PidReused = cur != null;
            }
        }
        return pi;
    }

    private static bool HostAlive(Entry e)
    {
        if (!Native.PidAlive(e.HostPid)) return false;
        if (e.HostStartedAt == "") return true;
        var cur = Native.ProcStartTime(e.HostPid);
        return cur == null || cur == e.HostStartedAt;
    }

    /// <summary>Reads the ledger under <paramref name="stateDir"/> (null = <see cref="StateDir"/>), oldest first.</summary>
    public static IReadOnlyList<ProcInfo> ListProcs(string? stateDir = null)
    {
        var dir = ProcsDir(stateDir);
        if (!Directory.Exists(dir)) return Array.Empty<ProcInfo>();
        var outp = new List<ProcInfo>();
        foreach (var p in Directory.GetFiles(dir, "*.json"))
        {
            var e = ReadEntry(p);
            if (e != null) outp.Add(Info(p, e));
        }
        return outp.OrderBy(x => x.StartedAt, StringComparer.Ordinal).ToList();
    }

    /// <summary>
    /// Kills children whose host is dead, or whose entry has not been refreshed for longer than
    /// <paramref name="olderThan"/> (zero = only dead hosts). It never touches this host's own children. A child is
    /// killed only when the live process's start time equals the recorded procStart; on mismatch (pid reuse) or when
    /// the process is gone, the entry is just removed. Kill is SIGTERM, then SIGKILL after the grace period (2s).
    /// </summary>
    public static IReadOnlyList<ReapResult> ReapStale(string? stateDir = null, TimeSpan olderThan = default, bool dryRun = false)
        => Reap(stateDir, olderThan, dryRun, TimeSpan.FromSeconds(2));

    internal static IReadOnlyList<ReapResult> Reap(string? stateDir, TimeSpan olderThan, bool dryRun, TimeSpan grace)
    {
        var outp = new List<ReapResult>();
        foreach (var p in ListProcs(stateDir))
        {
            if (p.Current) continue;
            var stale = false;
            var reason = "";
            if (!p.HostAlive) { stale = true; reason = "host is dead"; }
            else if (olderThan > TimeSpan.Zero)
            {
                if (!DateTime.TryParse(p.LastSeenAt, CultureInfo.InvariantCulture, DateTimeStyles.AdjustToUniversal | DateTimeStyles.AssumeUniversal, out var seen)
                    || DateTime.UtcNow - seen > olderThan)
                { stale = true; reason = "not seen for over " + olderThan; }
            }
            if (!stale) continue;
            var r = new ReapResult
            {
                Pid = p.Pid, StartedAt = p.StartedAt, ProcStart = p.ProcStart, HostPid = p.HostPid, HostStartedAt = p.HostStartedAt,
                Runtime = p.Runtime, RuntimeVersion = p.RuntimeVersion, SessionId = p.SessionId, LastSeenAt = p.LastSeenAt, Path = p.Path,
                Current = p.Current, HostAlive = p.HostAlive, ChildAlive = p.ChildAlive, PidReused = p.PidReused, Reason = reason,
            };
            var kill = false;
            if (p.PidReused) r.Reason = reason + "; pid now belongs to another process (start time differs), nothing killed";
            else if (!p.ChildAlive) r.Reason = reason + "; child already gone or not verifiable";
            else kill = true;
            if (kill && dryRun) r.Action = "would-kill";
            else if (kill) { r.Action = "killed"; KillGracefully(p.Pid, grace); }
            else r.Action = dryRun ? "would-remove" : "removed";
            if (!dryRun) { try { File.Delete(p.Path); } catch { /* gone */ } }
            outp.Add(r);
        }
        return outp;
    }

    internal static void KillGracefully(int pid, TimeSpan grace)
    {
        Native.Terminate(pid);
        var deadline = DateTime.UtcNow + grace;
        while (DateTime.UtcNow < deadline)
        {
            if (!Native.PidAlive(pid)) return;
            Thread.Sleep(25);
        }
        Native.ForceKill(pid);
    }

    /// <summary>The sweep run at client creation: dead hosts only, errors ignored.</summary>
    public static void SweepQuiet(string? stateDir = null)
    {
        try { ReapStale(stateDir, TimeSpan.Zero, false); } catch { /* quiet by contract */ }
    }
}

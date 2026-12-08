using System.Diagnostics;
using Toolnexus.CodeRuntime;

namespace Toolnexus.Tests;

/// <summary>Shared helpers for the harness-adapter-seam tests (SPEC §8D). Every test that touches the code runtime or the
/// ledger passes its OWN temp state directory: adapter creation runs a sweep, and against the real state directory it
/// could kill children of real hosts on this machine.</summary>
internal static class HX
{
    public static object? Get(IDictionary<string, object?> d, string k) => d.TryGetValue(k, out var v) ? v : null;

    public static bool Have(string cmd) => RuntimeConfig.DefaultLookPath(cmd) != null;

    /// <summary>The engines installed here (a theory with no rows fails, so "none" stands in and the test returns early).</summary>
    public static IEnumerable<object[]> Engines()
    {
        var any = false;
        foreach (var n in new[] { "node", "bun" })
            if (Have(n)) { any = true; yield return new object[] { n }; }
        if (!any) yield return new object[] { "none" };
    }

    public static string TempDir()
    {
        var d = Path.Combine(Path.GetTempPath(), "tn-harness-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(d);
        return d;
    }

    /// <summary>The repository root (the directory holding conformance/code-runtime/driver.mjs), or null outside a checkout.</summary>
    public static string? RepoRoot()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir != null)
        {
            if (File.Exists(Path.Combine(dir.FullName, "conformance", "code-runtime", "driver.mjs"))) return dir.FullName;
            dir = dir.Parent;
        }
        return null;
    }

    public static bool WaitDead(int pid, TimeSpan within)
    {
        var end = DateTime.UtcNow + within;
        while (DateTime.UtcNow < end)
        {
            if (!Native.PidAlive(pid)) return true;
            Thread.Sleep(20);
        }
        return !Native.PidAlive(pid);
    }

    /// <summary>A sleep reparented to init, like a child whose host died.</summary>
    public static int OrphanSleep()
    {
        var o = Sh("sleep 300 >/dev/null 2>&1 & echo $!");
        return int.Parse(o.Trim());
    }

    public static int DeadPid()
    {
        var psi = new ProcessStartInfo("true") { UseShellExecute = false };
        using var p = Process.Start(psi)!;
        p.WaitForExit();
        return p.Id;
    }

    public static string Sh(string script)
    {
        var psi = new ProcessStartInfo("sh") { RedirectStandardOutput = true, UseShellExecute = false };
        psi.ArgumentList.Add("-c");
        psi.ArgumentList.Add(script);
        using var p = Process.Start(psi)!;
        var o = p.StandardOutput.ReadToEnd();
        p.WaitForExit();
        return o;
    }

    public static Entry Seed(string dir, Entry e)
    {
        if (e.StartedAt.Length == 0) e.StartedAt = Ledger.Now();
        if (e.LastSeenAt.Length == 0) e.LastSeenAt = e.StartedAt;
        if (e.SessionId.Length == 0) e.SessionId = "seed-" + e.Pid;
        Ledger.WriteEntry(dir, e);
        return e;
    }

    /// <summary>Waits for a CLR number from a run value (the engine reports integers as long, others as double).</summary>
    public static double Num(object? v) => Convert.ToDouble(v, System.Globalization.CultureInfo.InvariantCulture);
}

/// <summary>An in-process model: step i returns steps[i] (the last repeats) and every request it was handed is kept.</summary>
internal sealed class Script
{
    private readonly object _mu = new();
    public readonly List<InProcess.Response> Steps;
    public readonly List<InProcess.Request> Reqs = new();
    public InProcess.Usage? Usage;

    public Script(params InProcess.Response[] steps) { Steps = steps.ToList(); }

    public InProcess.Response Gen(InProcess.Request req)
    {
        lock (_mu)
        {
            var n = Reqs.Count;
            Reqs.Add(req);
            if (n >= Steps.Count) n = Steps.Count - 1;
            var s = Steps[n];
            return new InProcess.Response { Content = s.Content, ToolCalls = s.ToolCalls, Usage = Usage };
        }
    }

    public static InProcess.Response CallBash(string id, string cmd) => InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = id, Name = "bash", Arguments = new Dictionary<string, object?> { ["command"] = cmd } });
    public static InProcess.Response CallHistory(string id, params string[] drop) => InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = id, Name = "history", Arguments = new Dictionary<string, object?> { ["drop"] = drop.ToList<object?>() } });
    public static InProcess.Response Say(string s) => InProcess.Response.FromContent(s);

    /// <summary>The content of the tool message answering call <paramref name="id"/> in a request ("&lt;absent&gt;" when none).</summary>
    public static string ToolMsg(InProcess.Request req, string id)
    {
        foreach (var m in req.Messages)
            if (m is System.Text.Json.JsonElement je && je.ValueKind == System.Text.Json.JsonValueKind.Object
                && je.TryGetProperty("role", out var r) && r.GetString() == "tool"
                && je.TryGetProperty("tool_call_id", out var i) && i.GetString() == id)
                return je.TryGetProperty("content", out var c) && c.ValueKind == System.Text.Json.JsonValueKind.String ? c.GetString() ?? "" : c.ToString();
        return "<absent>";
    }

    public static string? SystemOf(InProcess.Request req)
    {
        foreach (var m in req.Messages)
            if (m is System.Text.Json.JsonElement je && je.ValueKind == System.Text.Json.JsonValueKind.Object
                && je.TryGetProperty("role", out var r) && r.GetString() == "system")
                return je.GetProperty("content").GetString();
        return null;
    }

    public static string ToolNames(InProcess.Request req)
        => string.Join(",", req.Tools.OfType<System.Text.Json.JsonElement>().Select(t => t.GetProperty("function").GetProperty("name").GetString()));
}

using Toolnexus.CodeRuntime;

namespace Toolnexus.Tests;

/// <summary>The code runtime (SPEC §8D.2) and its process ledger, against the real node/bun on this machine. Every test
/// uses its own temp state directory.</summary>
public class CodeRuntimeTests
{
    private static ICodeRuntime Rt(string engine, string dir, Action<RuntimeConfig>? tune = null)
    {
        var cfg = new RuntimeConfig { StateDir = dir };
        tune?.Invoke(cfg);
        return CodeRuntimes.New(engine, cfg);
    }

    private static List<Operation> Ops() => new()
    {
        new Operation { Name = "echo", Description = "echo", Handler = (_, a, _) => Task.FromResult<object?>(a) },
        new Operation { Name = "upper", Description = "upper", Handler = (_, a, _) => Task.FromResult<object?>(((string)a["s"]!).ToUpperInvariant()) },
        new Operation { Name = "slow", Description = "slow", Handler = async (_, _, ct) => { await Task.Delay(700, ct); return "late"; } },
        new Operation { Name = "boom", Description = "fails", Handler = (_, _, _) => throw new InvalidOperationException("boom") },
    };

    [Fact]
    public void Unavailable_WhenMissing_OrTooOld()
    {
        var ex = Assert.Throws<RuntimeUnavailableException>(() => CodeRuntimes.New("node", new RuntimeConfig { LookPath = _ => null }));
        Assert.Equal("node", ex.Runtime);
        var old = Assert.Throws<RuntimeUnavailableException>(() => CodeRuntimes.New("node", new RuntimeConfig { LookPath = n => "/x/" + n, Exec = (_, _) => "v16.20.0" }));
        Assert.Contains("18.0.0", old.Message);
        var oldBun = Assert.Throws<RuntimeUnavailableException>(() => CodeRuntimes.New("bun", new RuntimeConfig { LookPath = n => "/x/" + n, Exec = (_, _) => "1.3.13" }));
        Assert.Contains("1.3.14", oldBun.Message);
        var ok = CodeRuntimes.New("bun", new RuntimeConfig { LookPath = n => "/x/" + n, Exec = (_, _) => "1.3.14" });
        Assert.Equal("1.3.14", ok.Version);
        Assert.Throws<RuntimeUnavailableException>(() => CodeRuntimes.New("auto", new RuntimeConfig { LookPath = _ => null }));
        Assert.Throws<ArgumentException>(() => CodeRuntimes.New("deno", new RuntimeConfig()));
        Assert.Equal(new[] { "bun", "node" }, CodeRuntimes.Names().Where(n => n is "bun" or "node").OrderBy(n => n).ToArray());
    }

    [Fact]
    public void ParseVersion_AcceptsPrefixAndSuffix()
    {
        Assert.True(CodeRuntimes.ParseVersion("v20.11.1", out var v));
        Assert.Equal(new[] { 20, 11, 1 }, v);
        Assert.True(CodeRuntimes.ParseVersion("1.3.14-canary", out v));
        Assert.Equal(new[] { 1, 3, 14 }, v);
        Assert.False(CodeRuntimes.ParseVersion("garbage", out _));
        Assert.True(CodeRuntimes.VersionLess(new[] { 1, 3, 13 }, new[] { 1, 3, 14 }));
        Assert.False(CodeRuntimes.VersionLess(new[] { 18, 0, 0 }, new[] { 18, 0, 0 }));
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task Session_RunsScripts_KeepsScope_AndLedgerLifecycle(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var rt = Rt(engine, dir);
            var logs = new List<string>();
            var s = await rt.OpenAsync(Ops(), new SessionOptions { Id = "life", OnLog = (_, t) => logs.Add(t) });
            var procs = Ledger.ListProcs(dir);
            var e = Assert.Single(procs);
            Assert.Equal("life", e.SessionId);
            Assert.True(e.ChildAlive); Assert.True(e.Current); Assert.True(e.HostAlive);
            Assert.Equal(Environment.ProcessId, e.HostPid);
            Assert.Equal(engine, e.Runtime);
            Assert.NotEmpty(e.ProcStart);

            var r = await s.RunAsync("const x = 20; print('hi'); x + 1");
            Assert.Equal("done", r.Status);
            Assert.Equal(21.0, HX.Num(r.Value));
            Assert.Contains("hi", r.Events);
            r = await s.RunAsync("x * 2");   // scope persists
            Assert.Equal(40.0, HX.Num(r.Value));
            r = await s.RunAsync("(await Promise.all([ops.upper({s:'a'}), ops.upper({s:'b'})])).join('')");
            Assert.Equal("AB", r.Value);
            r = await s.RunAsync("let m = ''; try { await ops.boom({}) } catch (e) { m = 'caught ' + e.message }; m");
            Assert.Contains("boom", (string)r.Value!);
            r = await s.RunAsync("throw new Error('nope')");
            Assert.Equal("error", r.Status);
            Assert.Contains("nope", r.Error);
            var vars = await s.VarsAsync();
            Assert.Contains(vars, v => v.Name == "x");
            await s.ResetAsync();
            r = await s.RunAsync("x");
            Assert.Equal("error", r.Status);
            Assert.Contains("not defined", r.Error);
            var diags = await s.CheckAsync("ops.nothere({})");
            Assert.NotEmpty(diags);

            s.Close();
            s.Close(); // idempotent
            Assert.Empty(Ledger.ListProcs(dir));
            Assert.True(HX.WaitDead(e.Pid, TimeSpan.FromSeconds(3)));
            rt.Close();
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task Detach_Poll_Cancel_AndHostCancellation(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            using var rt0 = new Closer(Rt(engine, dir));
            var s = await rt0.Rt.OpenAsync(Ops());
            var r = await s.RunAsync("await ops.slow({}); 'finished'", new RunOptions { Detach = true });
            Assert.True(r.Detached);
            Assert.NotEmpty(r.Handle);
            var p = await s.PollAsync(r.Handle, TimeSpan.FromSeconds(5));
            Assert.True(p.Done);
            Assert.Equal("finished", p.Value);

            r = await s.RunAsync("await ops.slow({}); await ops.slow({}); 'x'", new RunOptions { Detach = true });
            Assert.True(await s.CancelAsync(r.Handle));
            p = await s.PollAsync(r.Handle, TimeSpan.FromSeconds(3));
            Assert.True(p.Done);
            Assert.Equal("cancelled", p.Status);

            // the host's token cancels the run, not the session
            using var cts = new CancellationTokenSource();
            var t = s.RunAsync("await new Promise(r => setTimeout(r, 5000)); 1", null, cts.Token);
            cts.CancelAfter(300);
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => t);
            var again = await s.RunAsync("1 + 1");
            Assert.Equal(2.0, HX.Num(again.Value));

            // an uncatchable timeout
            r = await s.RunAsync("try { await new Promise(r => setTimeout(r, 5000)) } catch (e) { 'swallowed' }", new RunOptions { Timeout = TimeSpan.FromMilliseconds(400) });
            Assert.Equal("timeout", r.Status);
            again = await s.RunAsync("2 + 2");
            Assert.Equal(4.0, HX.Num(again.Value));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task Watchdog_KillsSyncInfiniteLoop_AndCallsCarryParentId(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            using var rt0 = new Closer(Rt(engine, dir, c => c.WatchdogGrace = TimeSpan.FromMilliseconds(500)));
            CallInfo? seen = null;
            var ops = new List<Operation> { new() { Name = "who", Handler = (ci, _, _) => { seen = ci; return Task.FromResult<object?>("k"); } } };
            var s = await rt0.Rt.OpenAsync(ops, new SessionOptions { Id = "wd" });
            await s.RunAsync("await ops.who({})", new RunOptions { ParentCallId = "call_7" });
            Assert.Equal("call_7", seen!.ParentCallId);
            Assert.Equal("who", seen.Name);
            var pid = Assert.Single(Ledger.ListProcs(dir)).Pid;
            var ex = await Assert.ThrowsAsync<SessionLostException>(() => s.RunAsync("while (true) {}", new RunOptions { Timeout = TimeSpan.FromMilliseconds(300) }));
            Assert.True(ex.Timeout);
            Assert.True(HX.WaitDead(pid, TimeSpan.FromSeconds(3)));
            Assert.Empty(Ledger.ListProcs(dir));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task SetOperations_ReplacesTheSet_KeepsScope(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            using var rt0 = new Closer(Rt(engine, dir));
            var s = await rt0.Rt.OpenAsync(Ops());
            await s.RunAsync("const keep = 5");
            await s.SetOperationsAsync(new[] { new Operation { Name = "fresh", Handler = (_, _, _) => Task.FromResult<object?>("new") } });
            var r = await s.RunAsync("keep + ' ' + await ops.fresh({})");
            Assert.Equal("5 new", r.Value);
            var d = await s.CheckAsync("ops.echo({})");
            Assert.NotEmpty(d);
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    private sealed class Closer : IDisposable
    {
        public readonly ICodeRuntime Rt;
        public Closer(ICodeRuntime rt) { Rt = rt; }
        public void Dispose() => Rt.Close();
    }

    // ---------------------------------------------------------------- ledger / reap (no engine needed)

    private static Entry Entry(int pid, string? procStart, int hostPid, string hostStarted = "")
        => new() { Pid = pid, ProcStart = procStart ?? "", HostPid = hostPid, HostStartedAt = hostStarted, Runtime = "node", RuntimeVersion = "v20" };

    [Fact]
    public void Reap_KillsOrphan_WhoseHostIsDead_OnlyWhenStartTimeMatches()
    {
        var dir = HX.TempDir();
        try
        {
            var pid = HX.OrphanSleep();
            Assert.True(Native.PidAlive(pid));
            HX.Seed(dir, Entry(pid, Native.ProcStartTime(pid), HX.DeadPid()));
            var dry = Ledger.ReapStale(dir, default, true);
            Assert.Equal("would-kill", Assert.Single(dry).Action);
            Assert.True(Native.PidAlive(pid));
            Assert.Single(Ledger.ListProcs(dir)); // a dry run keeps the entry
            var r = Assert.Single(Ledger.ReapStale(dir));
            Assert.Equal("killed", r.Action);
            Assert.True(HX.WaitDead(pid, TimeSpan.FromSeconds(4)));
            Assert.Empty(Ledger.ListProcs(dir));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public void Reap_PidReuse_NeverKillsStrangers()
    {
        var dir = HX.TempDir();
        var pid = HX.OrphanSleep();
        try
        {
            HX.Seed(dir, Entry(pid, "1999-01-01T00:00:00Z", HX.DeadPid())); // recorded start differs from the live one
            var p = Assert.Single(Ledger.ListProcs(dir));
            Assert.True(p.PidReused);
            Assert.False(p.ChildAlive);
            var r = Assert.Single(Ledger.ReapStale(dir));
            Assert.Equal("removed", r.Action);
            Assert.True(Native.PidAlive(pid));
            // an unverifiable (empty) start time is never killed either
            HX.Seed(dir, Entry(pid, "", HX.DeadPid()));
            Assert.Equal("removed", Assert.Single(Ledger.ReapStale(dir)).Action);
            Assert.True(Native.PidAlive(pid));
        }
        finally { Native.ForceKill(pid); try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public void Reap_SparesCurrentHost_LiveHosts_AndHostPidReuse()
    {
        var dir = HX.TempDir();
        var a = HX.OrphanSleep(); var b = HX.OrphanSleep(); var c = HX.OrphanSleep();
        try
        {
            // this very host: never reaped
            HX.Seed(dir, Entry(a, Native.ProcStartTime(a), Environment.ProcessId, Ledger.HostStartedAt()));
            // another live host (pid 1 is always alive): kept without an age threshold
            HX.Seed(dir, Entry(b, Native.ProcStartTime(b), 1));
            Assert.Empty(Ledger.ReapStale(dir));
            Assert.True(Native.PidAlive(a)); Assert.True(Native.PidAlive(b));
            // the host pid was reused by a process with a different start time: the host is dead, so reap
            HX.Seed(dir, Entry(c, Native.ProcStartTime(c), Environment.ProcessId, "1999-01-01T00:00:00Z"));
            var r = Assert.Single(Ledger.ReapStale(dir));
            Assert.Equal(c, r.Pid);
            Assert.Equal("killed", r.Action);
            // olderThan reaps a live host's child that stopped refreshing
            var e = Entry(b, Native.ProcStartTime(b), 1); e.LastSeenAt = "2000-01-01T00:00:00Z"; e.SessionId = "stale-b";
            Ledger.WriteEntry(dir, e);
            Assert.Equal("killed", Assert.Single(Ledger.ReapStale(dir, TimeSpan.FromMinutes(5))).Action);
            Assert.True(Native.PidAlive(a));
        }
        finally { foreach (var p in new[] { a, b, c }) Native.ForceKill(p); try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public void Reap_EscalatesToSigkill_WhenSigtermIsIgnored()
    {
        var dir = HX.TempDir();
        var o = HX.Sh("sh -c 'trap \"\" TERM; while :; do sleep 1; done' >/dev/null 2>&1 & echo $!");
        var pid = int.Parse(o.Trim());
        try
        {
            Thread.Sleep(300);
            HX.Seed(dir, Entry(pid, Native.ProcStartTime(pid), HX.DeadPid()));
            var r = Assert.Single(Ledger.Reap(dir, default, false, TimeSpan.FromMilliseconds(400)));
            Assert.Equal("killed", r.Action);
            Assert.True(HX.WaitDead(pid, TimeSpan.FromSeconds(4)));
        }
        finally { Native.ForceKill(pid); try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public void SweepQuiet_NeverThrows_AndStateDirResolution()
    {
        var dir = HX.TempDir();
        try
        {
            Ledger.SweepQuiet(Path.Combine(dir, "does-not-exist"));
            Directory.CreateDirectory(Path.Combine(dir, "procs"));
            File.WriteAllText(Path.Combine(dir, "procs", "bad.json"), "{not json");
            Ledger.SweepQuiet(dir);
            Assert.Empty(Ledger.ListProcs(dir));
            Assert.Equal(Path.Combine(dir, "procs"), Ledger.ProcsDir(dir));
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Fact]
    public void StateDir_FollowsEnvironment()
    {
        var saveT = Environment.GetEnvironmentVariable("TOOLNEXUS_STATE_DIR");
        var saveX = Environment.GetEnvironmentVariable("XDG_STATE_HOME");
        try
        {
            Environment.SetEnvironmentVariable("TOOLNEXUS_STATE_DIR", "/tmp/tn-explicit");
            Assert.Equal("/tmp/tn-explicit", Ledger.StateDir());
            Environment.SetEnvironmentVariable("TOOLNEXUS_STATE_DIR", null);
            Environment.SetEnvironmentVariable("XDG_STATE_HOME", "/tmp/tn-xdg");
            Assert.Equal("/tmp/tn-xdg/toolnexus", Ledger.StateDir());
            Environment.SetEnvironmentVariable("XDG_STATE_HOME", null);
            Assert.EndsWith("toolnexus", Ledger.StateDir());
        }
        finally
        {
            Environment.SetEnvironmentVariable("TOOLNEXUS_STATE_DIR", saveT);
            Environment.SetEnvironmentVariable("XDG_STATE_HOME", saveX);
        }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task KilledHost_ChildExitsOnStdinEof_AndEntryIsReapable(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var psi = new System.Diagnostics.ProcessStartInfo("dotnet") { RedirectStandardOutput = true, UseShellExecute = false };
            psi.ArgumentList.Add(Path.Combine(AppContext.BaseDirectory, "FakeCodeHost.dll"));
            psi.ArgumentList.Add(engine); psi.ArgumentList.Add(dir);
            using var host = System.Diagnostics.Process.Start(psi)!;
            var pid = int.Parse((await host.StandardOutput.ReadLineAsync())!.Trim());
            Assert.True(Native.PidAlive(pid));
            var info = Assert.Single(Ledger.ListProcs(dir));
            Assert.True(info.HostAlive);
            Assert.False(info.Current); // another host's child
            host.Kill(true);
            host.WaitForExit();
            Assert.True(HX.WaitDead(pid, TimeSpan.FromSeconds(4)), "the engine child must exit when its host is killed");
            var after = Assert.Single(Ledger.ListProcs(dir)); // the SIGKILLed host could not remove its entry
            Assert.False(after.HostAlive);
            Assert.Equal("removed", Assert.Single(Ledger.ReapStale(dir)).Action);
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }
}

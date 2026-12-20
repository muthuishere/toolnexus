using Toolnexus.CodeRuntime;
using Toolnexus.Harness;

namespace Toolnexus.Tests;

/// <summary>The freehand and codemode harness adapters (SPEC §8D.3, §8D.4) over the real loop with a scripted model.</summary>
public class FreehandAdapterTests
{
    private static FreehandHarness.Options O(Action<FreehandHarness.Options>? f = null)
    {
        var o = new FreehandHarness.Options { AcknowledgeTrusted = true, KeepTools = true }; // these tests pin the 0.32 surface
        f?.Invoke(o);
        return o;
    }

    private static LlmClient Client(Script m, IHarness h, string? sys = "HOST") => InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, SystemPrompt = sys, Harness = h });

    [Fact]
    public void ShellMissing_FailsAtCreation()
    {
        var ex = Assert.Throws<ShellMissingException>(() => new FreehandHarness(O(o => o.Shell = new[] { "no-such-shell-xyz", "-c" })));
        Assert.Equal("no-such-shell-xyz", ex.Shell);
    }

    [Fact]
    public void Prompt_Modes_AppendPrependReplace()
    {
        Assert.Equal("HOST\n\n" + FreehandHarness.AdapterPrompt, new FreehandHarness(O()).Prompt("HOST"));
        Assert.Equal(FreehandHarness.AdapterPrompt, new FreehandHarness(O()).Prompt(""));
        Assert.Equal("P\n\nHOST", new FreehandHarness(O(o => { o.Prompt = "P"; o.PromptMode = PromptMode.Prepend; })).Prompt("HOST"));
        Assert.Equal("P", new FreehandHarness(O(o => { o.Prompt = "P"; o.PromptMode = PromptMode.Replace; })).Prompt("HOST"));
        Assert.Equal("HOST\n\n" + FreehandHarness.OnlyBashPrompt, new FreehandHarness(O(o => o.HideOtherBuiltins = true)).Prompt("HOST"));
    }

    [Fact]
    public void ClientOverrides_DefaultsOffCompaction_KeepHostCompactionLeavesItOn()
    {
        var d = new FreehandHarness(O()).ClientOverrides()!;
        Assert.True(d.DisableCompaction); Assert.True(d.DisableStopRecovery);
        var k = new FreehandHarness(O(o => { o.KeepHostCompaction = true; o.MaxTurns = 9; })).ClientOverrides()!;
        Assert.False(k.DisableCompaction); Assert.False(k.DisableStopRecovery);
        Assert.Equal(9, k.MaxTurns);
        Assert.Null(k.OnMetric);
    }

    [Fact]
    public async Task Tools_BashReplacesBuiltinInPlace_KeepingHints_AndHidesOtherBuiltins()
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options());
        var orig = tk.Tools().First(t => t.Name == "bash");
        Assert.Equal("builtin", orig.Source);
        var n = tk.Tools().Count;
        Assert.True(n > 1);
        var h = new FreehandHarness(O());
        var mapped = h.Tools(tk)!;
        var bash = mapped.Tools().First(t => t.Name == "bash");
        Assert.Equal("custom", bash.Source);
        Assert.Same(orig.Hints, bash.Hints);
        Assert.Equal(1, mapped.Tools().Count(t => t.Name == "bash"));
        Assert.Contains(mapped.Tools(), t => t.Name == "history");
        Assert.Equal(n + 1, mapped.Tools().Count);   // everything else kept, history added
        Assert.Equal("builtin", tk.Tools().First(t => t.Name == "bash").Source); // base untouched
        var only = new FreehandHarness(O(o => o.HideOtherBuiltins = true)).Tools(tk)!;
        Assert.Equal(new[] { "bash", "history" }, only.Tools().Select(t => t.Name).OrderBy(x => x).ToArray());
        // no base toolkit at all
        Assert.Equal(new[] { "bash", "history" }, h.Tools(null)!.Tools().Select(t => t.Name).OrderBy(x => x).ToArray());
    }

    [Fact]
    public async Task Bash_RunsCommands_ReportsExit_AndHonoursDir()
    {
        var dir = HX.TempDir();
        try
        {
            File.WriteAllText(Path.Combine(dir, "marker.txt"), "x");
            var m = new Script(Script.CallBash("c1", "ls; echo out; echo err 1>&2"), Script.CallBash("c2", "exit 3"), Script.Say("done"));
            var c = Client(m, new FreehandHarness(O(o => o.Dir = dir)));
            var res = await c.RunAsync("go", null);
            Assert.Equal("done", res.Text);
            var last = m.Reqs[^1];
            var c1 = Script.ToolMsg(last, "c1");
            Assert.Contains("marker.txt", c1); Assert.Contains("out", c1); Assert.Contains("err", c1);
            Assert.Contains("[exit: exit status 3]", Script.ToolMsg(last, "c2"));
            Assert.Contains("bash", Script.ToolNames(m.Reqs[0]));
            Assert.Contains("bash", Script.SystemOf(m.Reqs[0])!);
            Assert.StartsWith("HOST", Script.SystemOf(m.Reqs[0])!);
        }
        finally { Directory.Delete(dir, true); }
    }

    [Fact]
    public async Task Bash_TimeoutAndCancellation_KillTheProcessTree()
    {
        var m = new Script(InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = "t1", Name = "bash", Arguments = new Dictionary<string, object?> { ["command"] = "sleep 30", ["timeout_seconds"] = 0.3 } }), Script.Say("ok"));
        var c = Client(m, new FreehandHarness(O()));
        var sw = System.Diagnostics.Stopwatch.StartNew();
        await c.RunAsync("go", null);
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(10));
        Assert.Contains("[exit: signal: killed]", Script.ToolMsg(m.Reqs[^1], "t1"));
    }

    [Fact]
    public async Task History_DropsAreBatched_AndStubsPersist()
    {
        // every=5: the drop queued after the third model call waits until five calls have passed since the last batch
        var m = new Script(Script.CallBash("c1", "echo one"), Script.CallBash("c2", "echo two"), Script.CallHistory("h1", "c1"), Script.CallBash("c3", "echo three"), Script.CallBash("c4", "echo four"), Script.Say("done"));
        var pruned = new List<PruneEvent>();
        var c = Client(m, new FreehandHarness(O(o => { o.PruneEveryTurns = 5; o.OnPrune = pruned.Add; })));
        await c.RunAsync("go", null);
        // request index: 0 asks c1, 1 asks c2, 2 asks h1, 3 asks c3, 4 asks c4, 5 done
        Assert.Contains("one", Script.ToolMsg(m.Reqs[3], "c1"));            // queued, not yet applied (batched)
        var applied = Enumerable.Range(3, 3).First(i => Script.ToolMsg(m.Reqs[i], "c1").StartsWith("[pruned by model: call c1]"));
        Assert.Equal(4, applied);
        for (var i = applied; i < m.Reqs.Count; i++) Assert.Equal("[pruned by model: call c1]", Script.ToolMsg(m.Reqs[i], "c1"));
        Assert.Contains("two", Script.ToolMsg(m.Reqs[^1], "c2"));            // untouched
        Assert.Contains("one", Script.ToolMsg(m.Reqs[3], "c1"));
        var ev = Assert.Single(pruned);
        Assert.Equal(new[] { "c1" }, ev.Stubbed);
    }

    [Fact]
    public async Task History_EmptyDrop_IsAnError_AndMetadataCarriesIds()
    {
        var h = new History(1);
        var tool = h.Tool();
        var bad = await tool.ExecuteAsync(new Dictionary<string, object?>());
        Assert.True(bad.IsError);
        var ok = await tool.ExecuteAsync(new Dictionary<string, object?> { ["drop"] = new List<object?> { "a", " b ", "" } });
        Assert.False(ok.IsError);
        Assert.Contains("2 tool result", ok.Output);
        Assert.NotNull(ok.Metadata);
        Assert.Equal("history", tool.Name);
    }

    [Fact]
    public async Task Meter_AppendsOneLine_ToTheOutgoingRequestOnly_CostNaWithoutAFunc()
    {
        var m = new Script(Script.CallBash("c1", "echo hi"), Script.Say("done"))
        {
            Usage = new InProcess.Usage { PromptTokens = 1500, CompletionTokens = 20, TotalTokens = 1520 },
        };
        var c = Client(m, new FreehandHarness(O(o => o.Meter = new MeterOptions())));
        var res = await c.RunAsync("go", null);
        Assert.DoesNotContain("[meter]", string.Join("\n", m.Reqs[0].Messages.Select(x => x.ToString())));
        var tail = m.Reqs[1].Messages[^1].ToString()!;
        Assert.Contains("[meter] context 1.5k tokens | cache hit n/a | cost n/a", tail);
        Assert.DoesNotContain(res.Messages, x => x?.ToString()!.Contains("[meter]") == true); // never stored
        var m2 = new Script(Script.CallBash("c1", "echo hi"), Script.Say("done")) { Usage = m.Usage };
        await Client(m2, new FreehandHarness(O(o => o.Meter = new MeterOptions { Cost = _ => 0.0123 }))).RunAsync("go", null);
        Assert.Contains("cost $0.0123", m2.Reqs[1].Messages[^1].ToString()!);
    }

    [Fact]
    public async Task Registry_AndKit()
    {
        FreehandHarness.Register();
        FreehandHarness.Register(); // idempotent
        Assert.Contains(HarnessRegistry.List(), i => i.Name == "freehand");
        var h = HarnessRegistry.Lookup("freehand", O());
        Assert.IsType<FreehandHarness>(h);
        h.Close();
        await HarnessTestKit.RunAsync(new HarnessTestKit.Case
        {
            New = () => new FreehandHarness(O()),
            CancelTool = "bash",
            CancelArgs = new Dictionary<string, object?> { ["command"] = "sleep 30" },
        });
    }
}

public class CodemodeAdapterTests
{
    private static CodemodeHarness Mk(string engine, string dir, Action<CodemodeHarness.Options>? f = null, Toolkit? tk = null)
    {
        var o = new CodemodeHarness.Options { Runtime = engine, StateDir = dir, AcknowledgeTrusted = true, Tools = tk };
        f?.Invoke(o);
        return new CodemodeHarness(o);
    }

    private static InProcess.Response Repl(string id, string code, bool detach = false)
        => InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = id, Name = "REPL", Arguments = new Dictionary<string, object?> { ["code"] = code, ["detach"] = detach } });

    private static InProcess.Response Poll(string id) => InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = id, Name = "Poll", Arguments = new Dictionary<string, object?>() });

    private static async Task<Toolkit> HostTools()
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("shout", "Upper-cases text.\nSecond line.", new Dictionary<string, object?>
        {
            ["type"] = "object",
            ["properties"] = new Dictionary<string, object?> { ["text"] = new Dictionary<string, object?> { ["type"] = "string" }, ["times"] = new Dictionary<string, object?> { ["type"] = "number" } },
            ["required"] = new List<object?> { "text" },
        }, a => ((string)a["text"]!).ToUpperInvariant()));
        return tk;
    }

    [Fact]
    public void Signature_ListsRequiredFirst_AndFirstLine()
    {
        var t = NativeTool.Of("shout", "Upper-cases text.\nSecond line.", new Dictionary<string, object?>
        {
            ["type"] = "object",
            ["properties"] = new Dictionary<string, object?> { ["times"] = new Dictionary<string, object?>(), ["text"] = new Dictionary<string, object?>() },
            ["required"] = new List<object?> { "text" },
        }, _ => "");
        Assert.Equal("shout({text, times?}) - Upper-cases text.", CodemodeHarness.Signature(t));
    }

    [Fact]
    public void Creation_FailsFast_WhenTheRuntimeIsMissing()
    {
        var dir = HX.TempDir();
        try
        {
            var ex = Assert.Throws<RuntimeUnavailableException>(() => new CodemodeHarness(new CodemodeHarness.Options { Runtime = "node", Node = "/no/such/node-binary", StateDir = dir, AcknowledgeTrusted = true }));
            Assert.Equal("node", ex.Runtime);
        }
        finally { Directory.Delete(dir, true); }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task ModelSeesOnlyReplAndPoll_AndScriptsCallOps(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var tk = await HostTools();
            var h = Mk(engine, dir);
            var m = new Script(Repl("r1", "const a = await ops.shout({text:'hi'}); print('got ' + a); a + '!'"), Repl("r2", "a + '?'"), Script.Say("done"));
            var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, SystemPrompt = "HOST", Harness = h });
            var res = await c.RunAsync("go", tk);
            Assert.Equal("done", res.Text);
            Assert.Equal("REPL,Poll", Script.ToolNames(m.Reqs[0]));
            Assert.Contains("ops.shout({text, times?}) - Upper-cases text.", string.Join("", m.Reqs[0].Tools.Select(t => t.ToString())));
            var r1 = Script.ToolMsg(m.Reqs[1], "r1");
            Assert.Contains("got HI", r1); Assert.Contains("HI!", r1);
            Assert.Contains("HI?", Script.ToolMsg(m.Reqs[2], "r2"));   // scope survived between calls
            Assert.Single(Ledger.ListProcs(dir));
            c.Close();
            Assert.Empty(Ledger.ListProcs(dir));
            c.Close(); // idempotent
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task InnerHooks_RouteOpsThroughTheHostGate_WithParentId(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var tk = await HostTools();
            var seen = new List<(string Name, string Id, string? Parent)>();
            var after = new List<string>();
            var hooks = new LlmClient.Hooks
            {
                BeforeTool = ev =>
                {
                    lock (seen) seen.Add((ev.Name, ev.Id, ev.ParentId));
                    return ev.Args.TryGetValue("text", out var t) && (string?)t == "forbidden" ? LlmClient.ToolOverride.WithResult(ToolResult.Error("denied by host")) : null;
                },
                AfterTool = ev => { lock (after) after.Add(ev.Name + ":" + ev.Id); return null; },
            };
            var h = Mk(engine, dir, o => { o.InnerHooks = true; o.Hooks = hooks; }, tk);
            var code = "const ok = await ops.shout({text:'fine'}); let denied = ''; try { await ops.shout({text:'forbidden'}) } catch (e) { denied = e.message } ok + '|' + denied";
            var m = new Script(Repl("rr", code), Script.Say("done"));
            var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, Hooks = hooks, Harness = h });
            await c.RunAsync("go", tk);
            var msg = Script.ToolMsg(m.Reqs[1], "rr");
            Assert.Contains("FINE|", msg); Assert.Contains("denied by host", msg);
            var inner = seen.Where(s => s.Name == "shout").ToList();
            Assert.Equal(2, inner.Count);
            Assert.All(inner, s => Assert.Equal("rr", s.Parent));
            Assert.Equal(new[] { "rr.1", "rr.2" }, inner.Select(s => s.Id).ToArray());
            Assert.Contains(seen, s => s.Name == "REPL" && s.Id == "rr" && s.Parent == null);
            Assert.Contains("shout:rr.1", after);
            Assert.DoesNotContain("shout:rr.2", after);   // a gate answer short-circuits AfterTool
            c.Close();
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task Detach_ThenPoll_CollectsTheOutput_AndNothingPending(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var tk = await HostTools();
            var h = Mk(engine, dir);
            var m = new Script(Repl("d1", "await new Promise(r => setTimeout(r, 300)); print('bg done'); 'v'", true), Poll("p1"), Poll("p2"), Script.Say("done"));
            var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, Harness = h });
            await c.RunAsync("go", tk);
            var d = Script.ToolMsg(m.Reqs[1], "d1");
            Assert.Contains("detached; call Poll", d);
            var p1 = Script.ToolMsg(m.Reqs[2], "p1");
            Assert.Contains("bg done", p1);
            Assert.Equal("(no pending events)", Script.ToolMsg(m.Reqs[3], "p2"));
            c.Close();
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task ScriptTimeout_AndSyncLoop_ReopenTheSession(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var tk = await HostTools();
            var h = Mk(engine, dir, o => o.ScriptTimeout = TimeSpan.FromMilliseconds(500));
            var m = new Script(Repl("s1", "const keep = 1"), Repl("s2", "while (true) {}"), Repl("s3", "typeof keep === 'undefined' ? 'fresh' : 'kept'"), Script.Say("done"));
            var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, Harness = h });
            await c.RunAsync("go", tk);
            Assert.Contains("timed out", Script.ToolMsg(m.Reqs[2], "s2"));
            Assert.Contains("state was lost", Script.ToolMsg(m.Reqs[2], "s2"));
            Assert.Contains("not defined", Script.ToolMsg(m.Reqs[3], "s3"));   // a new session after the loss: the scope is gone
            c.Close();
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task Kit_AndRegistry(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            CodemodeHarness.Register();
            Assert.Contains(HarnessRegistry.List(), i => i.Name == "codemode");
            await HarnessTestKit.RunAsync(new HarnessTestKit.Case
            {
                New = () => Mk(engine, dir),
                CancelTool = "REPL",
                CancelArgs = new Dictionary<string, object?> { ["code"] = "await new Promise(r => setTimeout(r, 30000))" },
            });
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }

    [Theory]
    [MemberData(nameof(HX.Engines), MemberType = typeof(HX))]
    public async Task UseAfterClose_Errors(string engine)
    {
        if (engine == "none") return;
        var dir = HX.TempDir();
        try
        {
            var tk = await HostTools();
            var h = Mk(engine, dir);
            var tools = h.Tools(tk)!;
            h.Close();
            var r = await tools.ExecuteAsync("REPL", new Dictionary<string, object?> { ["code"] = "1" });
            Assert.True(r.IsError);
            Assert.Contains("closed", r.Output);
            h.Close();
        }
        finally { try { Directory.Delete(dir, true); } catch { } }
    }
}

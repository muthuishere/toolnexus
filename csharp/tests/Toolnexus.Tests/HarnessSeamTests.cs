using Toolnexus;

namespace Toolnexus.Tests;

/// <summary>The harness seam in core (SPEC §8D.1): ChainHooks, the registry, WithHarness, ClientOverrides, MapTools and the
/// reusable test kit. No node, no network: an in-process model drives the loop.</summary>
public class HarnessSeamTests
{
    private sealed class FakeHarness : IHarness
    {
        public LlmClient.Hooks? H;
        public ClientOverrides? Over;
        public Func<string, string>? PromptFn;
        public int Closed;
        public Toolkit? Tools(Toolkit? b) => b;
        public string Prompt(string b) => PromptFn != null ? PromptFn(b) : b;
        public LlmClient.Hooks? Hooks() => H;
        public ClientOverrides? ClientOverrides() => Over;
        public void Close() => Closed++;
    }

    private static LlmClient.Hooks Mk(string n, List<string> order) => new()
    {
        BeforeLLM = ev => { order.Add(n + ".beforeLLM"); return new LlmClient.LLMOverride(Messages: new List<object?>(ev.Messages) { n }); },
        BeforeTool = ev => { order.Add(n + ".beforeTool"); return null; },
        AfterTool = ev => { order.Add(n + ".afterTool"); return null; },
        AfterLLM = ev => order.Add(n + ".afterLLM"),
        AfterRound = ev => LlmClient.RoundInjection.Of(n),
    };

    private static LlmClient.BeforeLLMEvent LlmEv(params object?[] msgs) => new(msgs.ToList(), new(), "m", 0);

    [Fact]
    public void ChainHooks_RunsInOrder_HostFirst()
    {
        var order = new List<string>();
        var h = LlmClient.ChainHooks(Mk("host", order), null, Mk("harness", order))!;
        var ov = h.BeforeLLM!(LlmEv("m"))!;
        Assert.Equal(3, ov.Messages!.Count);
        Assert.Equal("host", ov.Messages[1]);
        Assert.Equal("harness", ov.Messages[2]); // the second hook saw the first's rewrite
        var args = new Dictionary<string, object?>();
        h.BeforeTool!(new LlmClient.BeforeToolEvent("t", args, "1", 0));
        h.AfterTool!(new LlmClient.AfterToolEvent("t", args, ToolResult.Ok("x"), "1", 0));
        h.AfterLLM!(new LlmClient.AfterLLMEvent(new(), "m", 0));
        var inj = h.AfterRound!(new LlmClient.AfterRoundEvent(0, false, "", new()))!;
        Assert.Equal("host.beforeLLM,harness.beforeLLM,host.beforeTool,harness.beforeTool,host.afterTool,harness.afterTool,host.afterLLM,harness.afterLLM", string.Join(",", order));
        Assert.Equal("host,harness", string.Join(",", inj.Inject!));
    }

    [Fact]
    public void ChainHooks_DenyShortCircuits_AndNilCases()
    {
        Assert.Null(LlmClient.ChainHooks());
        Assert.Null(LlmClient.ChainHooks(null, null));
        var only = new LlmClient.Hooks();
        Assert.Same(only, LlmClient.ChainHooks(null, only));
        var ran = false;
        var deny = ToolResult.Error("denied");
        var h = LlmClient.ChainHooks(
            new LlmClient.Hooks { BeforeTool = _ => LlmClient.ToolOverride.WithResult(deny) },
            new LlmClient.Hooks { BeforeTool = _ => { ran = true; return null; } })!;
        var ov = h.BeforeTool!(new LlmClient.BeforeToolEvent("t", new Dictionary<string, object?>(), "1", 0));
        Assert.Same(deny, ov!.Result);
        Assert.False(ran);
        var boom = new InvalidOperationException("boom");
        var h2 = LlmClient.ChainHooks(new LlmClient.Hooks { AfterLLM = _ => throw boom }, new LlmClient.Hooks { AfterLLM = _ => ran = true })!;
        Assert.Same(boom, Assert.Throws<InvalidOperationException>(() => h2.AfterLLM!(new LlmClient.AfterLLMEvent(new(), "m", 0))));
    }

    [Fact]
    public void ChainHooks_ArgsRewriteFlowsToTheNextHook()
    {
        var seen = "";
        var h = LlmClient.ChainHooks(
            new LlmClient.Hooks { BeforeTool = _ => LlmClient.ToolOverride.WithArgs(new Dictionary<string, object?> { ["p"] = "rewritten" }) },
            new LlmClient.Hooks { BeforeTool = ev => { seen = (string)ev.Args["p"]!; return null; } })!;
        var ov = h.BeforeTool!(new LlmClient.BeforeToolEvent("t", new Dictionary<string, object?> { ["p"] = "orig" }, "1", 0));
        Assert.Equal("rewritten", seen);
        Assert.Equal("rewritten", ov!.Args!["p"]);
    }

    [Fact]
    public void Registry_UnknownApiAndListing()
    {
        var ex = Assert.Throws<UnknownHarnessException>(() => HarnessRegistry.Lookup("nope-xyz"));
        Assert.Contains("nope-xyz", ex.Message);
        var cex = Assert.Throws<UnknownHarnessException>(() => LlmClient.Create(new LlmClient.Options { HarnessName = "nope-xyz", BaseUrl = "http://x.invalid", ApiKey = "YOUR_KEY_HERE" }));
        Assert.Contains("nope-xyz", cex.Message);
        Assert.Throws<HarnessApiException>(() => HarnessRegistry.Register("future-xyz", HarnessRegistry.Api + 1, _ => new FakeHarness()));
        Assert.DoesNotContain(HarnessRegistry.List(), i => i.Name == "future-xyz");
        try
        {
            HarnessRegistry.Register("zeta-xyz", HarnessRegistry.Api, _ => new FakeHarness());
            HarnessRegistry.Register("alpha-xyz", HarnessRegistry.Api, _ => new FakeHarness());
            var names = HarnessRegistry.List().Select(i => i.Name).Where(n => n.EndsWith("-xyz")).ToList();
            Assert.Equal(new[] { "alpha-xyz", "zeta-xyz" }, names);
            Assert.All(HarnessRegistry.List(), i => Assert.Equal(HarnessRegistry.Api, i.Api));
            var c = LlmClient.Create(new LlmClient.Options { HarnessName = "alpha-xyz", BaseUrl = "http://x.invalid", ApiKey = "YOUR_KEY_HERE" });
            Assert.Single(c.Harnesses);
        }
        finally { HarnessRegistry.Unregister("zeta-xyz"); HarnessRegistry.Unregister("alpha-xyz"); }
        Assert.Equal(1, HarnessRegistry.HarnessApi);
    }

    [Fact]
    public void ClientOverrides_HostBudgetsWin()
    {
        var seen = new List<string>();
        var h = new FakeHarness { Over = new ClientOverrides { DisableCompaction = true, DisableStopRecovery = true, MaxTurns = 7, OnMetric = _ => seen.Add("harness") } };
        var got = LlmClient.ApplyHarness(new LlmClient.Options
        {
            MaxTurns = 3, StopRecovery = true, CompactOnOverflow = _ => null, OnMetric = _ => seen.Add("host"),
        }, h);
        Assert.Equal(3, got.MaxTurns);
        Assert.Null(got.CompactOnOverflow);
        Assert.False(got.StopRecovery);
        got.OnMetric!(MetricEvent.Run("m", 1, 0, 0, 0));
        Assert.Equal("host,harness", string.Join(",", seen));
        Assert.Equal(7, LlmClient.ApplyHarness(new LlmClient.Options(), h).MaxTurns);
        // the caller's options instance is never mutated
        var host = new LlmClient.Options { SystemPrompt = "HOST", MaxTurns = 0 };
        LlmClient.ApplyHarness(host, new FakeHarness { PromptFn = b => b + "+H", Over = new ClientOverrides { MaxTurns = 9 } });
        Assert.Equal("HOST", host.SystemPrompt);
        Assert.Equal(0, host.MaxTurns);
    }

    private static async Task<(string System, LlmClient.RunResult Res)> RunOnce(LlmClient c, Toolkit? tk = null)
    {
        // the model is wired in the caller; this just runs
        var res = await c.RunAsync("go", tk);
        return ("", res);
    }

    [Fact]
    public async Task Prompt_Appends_LayeringKeepsReceiver_CloseReachesHarnesses()
    {
        string? sys = null;
        InProcess.Response Gen(InProcess.Request r)
        {
            sys = Script.SystemOf(r);
            return InProcess.Response.FromContent("ok");
        }
        var h1 = new FakeHarness { PromptFn = b => b + "+H" };
        var h2 = new FakeHarness { PromptFn = b => b + "+G" };
        var plain = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = Gen, SystemPrompt = "HOST" });
        var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = Gen, SystemPrompt = "HOST", Harness = h1 });
        await c.RunAsync("go", null);
        Assert.Equal("HOST+H", sys);
        var d = c.WithHarness(h2);
        await d.RunAsync("go", null);
        Assert.Equal("HOST+H+G", sys);
        Assert.Equal(2, d.Harnesses.Count);
        Assert.Single(c.Harnesses);   // layering never touches the receiver
        d.Close();
        Assert.Equal(1, h1.Closed);
        Assert.Equal(1, h2.Closed);
        await plain.RunAsync("go", null);
        Assert.Equal("HOST", sys);    // no harness => unchanged
        Assert.Same(plain, plain.WithHarness(null));
    }

    [Fact]
    public async Task HarnessTools_ApplyPerRun_OnRunAndStream()
    {
        var harness = new FakeToolsHarness();
        var seen = new List<string>();
        InProcess.Response Gen(InProcess.Request r)
        {
            seen.Add(Script.ToolNames(r));
            return InProcess.Response.FromContent("ok");
        }
        var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = Gen, Harness = harness,
            GenerateStream = (req, emit, ct) => Task.FromResult(Gen(req)) });
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("base_tool", "b", null, _ => "x"));
        await c.RunAsync("go", tk);
        Assert.Equal("base_tool,added", seen[0]);
        Assert.Single(tk.Tools());   // the base toolkit is not mutated
        var events = new List<LlmClient.StreamEvent>();
        await c.StreamAsync("go", tk, events.Add);
        Assert.Equal("base_tool,added", seen[^1]);
    }

    private sealed class FakeToolsHarness : IHarness
    {
        public Toolkit? Tools(Toolkit? b)
        {
            var o = Toolkit.Map(b, t => t);
            o.Register(NativeTool.Of("added", "a", null, _ => "y"));
            return o;
        }
        public string Prompt(string b) => b;
        public LlmClient.Hooks? Hooks() => null;
        public ClientOverrides? ClientOverrides() => null;
        public void Close() { }
    }

    [Fact]
    public async Task MapTools_DoesNotMutateBase_AndNullMapsToEmpty()
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("a", "a", null, _ => ""), NativeTool.Of("b", "b", null, _ => ""));
        var m = tk.MapTools(t => t.Name != "a" ? t : null);
        Assert.Equal(2, tk.Tools().Count);
        Assert.Equal("b", Assert.Single(m.Tools()).Name);
        Assert.Empty(Toolkit.Map(null, t => t).Tools());
    }

    [Fact]
    public async Task NoHarness_IsByteIdentical()
    {
        var bodies = new List<string>();
        InProcess.Response Gen(InProcess.Request r) { bodies.Add(Json.Stringify(r.Body)); return InProcess.Response.FromContent("ok"); }
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("t", "d", null, _ => ""));
        var plain = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = Gen, SystemPrompt = "HOST" });
        var viaOptions = LlmClient.Create(new LlmClient.Options { BaseUrl = "http://x.invalid", ApiKey = "YOUR_KEY_HERE", Model = "m", SystemPrompt = "HOST" });
        await plain.RunAsync("go", tk);
        Assert.Empty(plain.Harnesses);
        Assert.Empty(viaOptions.Harnesses);
        // A harness that changes nothing yields the same request body as no harness at all.
        var same = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = Gen, SystemPrompt = "HOST", Harness = new FakeHarness() });
        await same.RunAsync("go", tk);
        Assert.Equal(bodies[0], bodies[1]);
    }

    private sealed class GoodHarness : IHarness
    {
        public Toolkit? Tools(Toolkit? b)
        {
            var o = Toolkit.Map(b, t => t);
            o.Register(NativeTool.OfAsync("blocker", "blocks until cancelled", null, async (_, ctx) =>
            {
                try { await Task.Delay(TimeSpan.FromSeconds(30), ctx?.CancellationToken ?? default); } catch (OperationCanceledException) { }
                return "stopped";
            }));
            return o;
        }
        public string Prompt(string b) => b + " +good";
        public LlmClient.Hooks? Hooks() => null;
        public ClientOverrides? ClientOverrides() => null;
        public void Close() { }
    }

    private sealed class PromptStealer : IHarness
    {
        public Toolkit? Tools(Toolkit? b) => b;
        public string Prompt(string b) => "REPLACED";
        public LlmClient.Hooks? Hooks() => null;
        public ClientOverrides? ClientOverrides() => null;
        public void Close() { }
    }

    private sealed class BadCloser : IHarness
    {
        private int _n;
        public Toolkit? Tools(Toolkit? b) => b;
        public string Prompt(string b) => b;
        public LlmClient.Hooks? Hooks() => null;
        public ClientOverrides? ClientOverrides() => null;
        public void Close() { if (++_n > 1) throw new InvalidOperationException("closed twice"); }
    }

    [Fact]
    public async Task HarnessTestKit_PassesAGoodHarness_AndCatchesThreeKindsOfBreakage()
    {
        await HarnessTestKit.RunAsync(new HarnessTestKit.Case { New = () => new GoodHarness(), CancelTool = "blocker" });
        var ex1 = await Assert.ThrowsAsync<HarnessTestException>(() => HarnessTestKit.RunAsync(new HarnessTestKit.Case { New = () => new PromptStealer() }));
        Assert.Contains("overwritten", ex1.Message);
        var ex2 = await Assert.ThrowsAsync<HarnessTestException>(() => HarnessTestKit.RunAsync(new HarnessTestKit.Case { New = () => new BadCloser() }));
        Assert.Contains("Close", ex2.Message);
    }
}

using System.Text.Json;
using Toolnexus.Harness;

namespace Toolnexus.Tests;

/// <summary>The default freehand surface (SPEC §8D) end to end over the real loop with a scripted model.</summary>
public class FreehandHarnessE2ETests
{
    private static FreehandHarness.Options O(Action<FreehandHarness.Options>? f = null)
    {
        var o = new FreehandHarness.Options { AcknowledgeTrusted = true, Hooks = new LlmClient.Hooks() };
        f?.Invoke(o);
        return o;
    }

    private static IDictionary<string, object?> Schema() => new Dictionary<string, object?> { ["type"] = "object", ["properties"] = new Dictionary<string, object?> { ["text"] = new Dictionary<string, object?> { ["type"] = "string" } } };

    private static async Task<(Toolkit Tk, int[] Calls)> HostToolkit()
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        var calls = new[] { 0 };
        tk.Register(NativeTool.Of("echo_tool", "Echoes its text argument back", Schema(), a => { calls[0]++; return "echo:" + (a.TryGetValue("text", out var t) ? t : ""); }));
        return (tk, calls);
    }

    private static LlmClient Client(Script m, IHarness h, LlmClient.Hooks? hooks = null)
        => InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, SystemPrompt = "HOST", Harness = h, Hooks = hooks });

    private static InProcess.Response CallBashTimeout(string id, string cmd, int secs)
        => InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = id, Name = "bash", Arguments = new Dictionary<string, object?> { ["command"] = cmd, ["timeout_s"] = (long)secs } });

    /// <summary>The (role, text) of every message of a request, in order.</summary>
    private static List<(string Role, string Text)> Msgs(InProcess.Request req)
    {
        var outp = new List<(string, string)>();
        foreach (var m in req.Messages)
            if (m is JsonElement je && je.ValueKind == JsonValueKind.Object)
            {
                var role = je.TryGetProperty("role", out var r) ? r.GetString() ?? "" : "";
                var text = je.TryGetProperty("content", out var c) ? (c.ValueKind == JsonValueKind.String ? c.GetString() ?? "" : c.ToString()) : "";
                outp.Add((role, text));
            }
        return outp;
    }

    private static string TranscriptPathIn(string system)
    {
        var i = system.IndexOf("the file ", StringComparison.Ordinal);
        var rest = system[(i + 9)..];
        return rest[..rest.IndexOf("transcript.json", StringComparison.Ordinal)] + "transcript.json";
    }

    [Fact]
    public async Task Default_OneBashTool_PinnedPrompt_ContextBlock()
    {
        var (tk, _) = await HostToolkit();
        using var h = new Closer(new FreehandHarness(O()));
        var m = new Script(Script.Say("done"));
        var res = await Client(m, h.H).RunAsync("list files", tk);
        Assert.Equal("done", res.Text);
        Assert.Equal("bash", Script.ToolNames(m.Reqs[0]));
        var sys = Script.SystemOf(m.Reqs[0])!;
        Assert.StartsWith("HOST\n\n", sys);
        var ph = FreehandHarness.SystemPrompt.IndexOf(FreehandHarness.TranscriptPlaceholder, StringComparison.Ordinal);
        Assert.Contains(FreehandHarness.SystemPrompt[..ph], sys);
        Assert.DoesNotContain(FreehandHarness.TranscriptPlaceholder, sys);
        var msgs = Msgs(m.Reqs[0]);
        Assert.StartsWith("Environment: cwd ", msgs[1].Text);
        Assert.Contains("1 more tools are reachable from bash: tn-tool list", msgs[1].Text);
        Assert.Equal("list files", msgs[2].Text);
        var path = TranscriptPathIn(sys);
        Assert.True(File.Exists(path), path);
        Assert.Equal(448, (int)(File.GetUnixFileMode(Path.GetDirectoryName(path)!) & (UnixFileMode)0x1FF));
    }

    [Fact]
    public async Task TnTool_ListHelpCall_RunHooksWithParentId()
    {
        var (tk, calls) = await HostToolkit();
        var seen = new List<string>();
        var o = O();
        o.Hooks!.BeforeTool = ev => { seen.Add($"before {ev.Name} {ev.Id} parent={ev.ParentId}"); return null; };
        o.Hooks.AfterTool = ev => { seen.Add($"after {ev.Name} {ev.Id} parent={ev.ParentId}"); return null; };
        using var h = new Closer(new FreehandHarness(o));
        var m = new Script(
            Script.CallBash("c1", "tn-tool list e; tn-tool help echo_tool; tn-tool call echo_tool '{\"text\":\"hi\"}'"),
            Script.Say("done"));
        await Client(m, h.H).RunAsync("go", tk);
        var outp = Script.ToolMsg(m.Reqs[1], "c1");
        Assert.Contains("echo_tool - Echoes its text argument back", outp);
        Assert.Contains("echo:hi", outp);
        Assert.Matches(@"\[exit 0, \d+\.\ds\]$", outp);
        Assert.Equal(1, calls[0]);
        Assert.Equal(new[] { "before echo_tool c1.1 parent=c1", "after echo_tool c1.1 parent=c1" }, seen);
    }

    [Fact]
    public async Task HostHooks_GateBridgedCalls_WhenAdapterHasNoHooksOfItsOwn()
    {
        var (tk, calls) = await HostToolkit();
        var host = new LlmClient.Hooks
        {
            BeforeTool = ev => ev.Name == "echo_tool" ? LlmClient.ToolOverride.WithResult(ToolResult.Error("denied by host")) : null,
        };
        using var h = new Closer(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
        var m = new Script(Script.CallBash("c1", "tn-tool call echo_tool '{\"text\":\"x\"}'; echo rc=$?"), Script.Say("done"));
        await Client(m, h.H, host).RunAsync("go", tk);
        var outp = Script.ToolMsg(m.Reqs[1], "c1");
        Assert.Contains("denied by host", outp);
        Assert.Contains("rc=1", outp);
        Assert.Equal(0, calls[0]);
    }

    [Fact]
    public async Task ModelTools_StayModelTools_AndKeepHistoryToolAddsHistory()
    {
        var (tk, _) = await HostToolkit();
        using var h = new Closer(new FreehandHarness(O(o => { o.ModelTools = new[] { "echo_tool" }; o.KeepHistoryTool = true; })));
        var m = new Script(Script.Say("done"));
        await Client(m, h.H).RunAsync("go", tk);
        Assert.Equal(new[] { "bash", "echo_tool", "history" }, Script.ToolNames(m.Reqs[0]).Split(',').OrderBy(x => x, StringComparer.Ordinal).ToArray());
        Assert.Contains(FreehandHarness.HistorySentence, Script.SystemOf(m.Reqs[0])!);
        Assert.DoesNotContain("tn-tool list", Msgs(m.Reqs[0])[1].Text); // nothing is bridged: no tools line
    }

    [Fact]
    public async Task LongOutput_IsCutInTheMiddle_AndSavedWholeUnderOutputs()
    {
        using var h = new Closer(new FreehandHarness(O(o => o.ToolOutputMaxChars = 40)));
        var m = new Script(Script.CallBash("c1", "printf 'abcdefghij%.0s' 1 2 3 4 5 6 7 8 9 10"), Script.Say("done"));
        await Client(m, h.H).RunAsync("go", null);
        var outp = Script.ToolMsg(m.Reqs[1], "c1");
        Assert.StartsWith("abcdefghijabcdefghij\n…[60 chars truncated; full output: ", outp);
        var path = outp[(outp.IndexOf("full output: ", StringComparison.Ordinal) + 13)..outp.IndexOf("]…", StringComparison.Ordinal)];
        Assert.EndsWith("outputs/t001_c1.txt", path);
        Assert.Equal(100, File.ReadAllText(path).Length);
        Assert.Matches(@"\n\[exit 0, \d+\.\ds\]$", outp);
    }

    [Fact]
    public async Task Timeout_KillsTheCommand_AndSaysSo()
    {
        using var h = new Closer(new FreehandHarness(O()));
        var m = new Script(CallBashTimeout("c1", "echo partial; sleep 30", 1), Script.Say("done"));
        var sw = System.Diagnostics.Stopwatch.StartNew();
        await Client(m, h.H).RunAsync("go", null);
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(10));
        Assert.Equal("partial\n\n[killed after 1s timeout]", Script.ToolMsg(m.Reqs[1], "c1"));
    }

    [Fact]
    public async Task Cancel_KillsTheRunningCommand_PromptlyAndCloseDoesNotHang()
    {
        var (tk, _) = await HostToolkit();
        var h = new FreehandHarness(O());
        var m = new Script(Script.CallBash("c1", "sleep 30"), Script.Say("done"));
        using var cts = new CancellationTokenSource();
        var run = Client(m, h).RunAsync("go", tk, null, cts.Token);
        await Task.Delay(700);
        cts.Cancel();
        var sw = System.Diagnostics.Stopwatch.StartNew();
        try { await run; } catch (OperationCanceledException) { /* either way */ }
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(8), "cancel took " + sw.Elapsed);
        var close = Task.Run(h.Close);
        Assert.True(await Task.WhenAny(close, Task.Delay(10000)) == close, "Close hung");
        await close;
        h.Close(); // idempotent
    }

    [Fact]
    public async Task Close_RemovesBridgeAndPrivateStateDirs()
    {
        var (tk, _) = await HostToolkit();
        var h = new FreehandHarness(O());
        var m = new Script(Script.CallBash("c1", "tn-tool list"), Script.Say("done"));
        await Client(m, h).RunAsync("go", tk);
        var bridge = h.BridgeDir;
        var statePath = Path.GetDirectoryName(Path.GetDirectoryName(TranscriptPathIn(Script.SystemOf(m.Reqs[0])!)))!;
        Assert.True(Directory.Exists(bridge));
        Assert.True(Directory.Exists(statePath));
        h.Close();
        Assert.False(Directory.Exists(bridge));
        Assert.False(Directory.Exists(statePath));
        h.Close();
    }

    [Fact]
    public async Task HostStateDir_KeepsTranscriptAfterClose()
    {
        var dir = HX.TempDir();
        try
        {
            var h = new FreehandHarness(O(o => o.StateDir = dir));
            var m = new Script(Script.CallBash("c1", "echo hi"), Script.Say("done"));
            await Client(m, h).RunAsync("go", null);
            h.Close();
            var text = File.ReadAllText(Path.Combine(dir, "transcript.json"));
            using var doc = JsonDocument.Parse(text);
            var items = doc.RootElement.GetProperty("items");
            Assert.Equal("user", items[0].GetProperty("role").GetString()); // the context block
            Assert.Contains("hi", text);
            Assert.Contains("\"call\": \"c1\"", text);
        }
        finally { Directory.Delete(dir, true); }
    }

    [Fact]
    public async Task MeterNote_FollowsEachCall()
    {
        using var h = new Closer(new FreehandHarness(O(o => o.ContextWindow = 1000)));
        var m = new Script(Script.CallBash("c1", "echo hi"), Script.Say("done")) { Usage = new InProcess.Usage { PromptTokens = 100, CompletionTokens = 5 } };
        await Client(m, h.H).RunAsync("go", null);
        var last = Msgs(m.Reqs[1]).Last();
        Assert.Equal("user", last.Role);
        Assert.StartsWith("[harness] turn 1 | context 100 / 1,000 tokens | total in 100 (cached 0) out 5 | ", last.Text);
        Assert.EndsWith(" min elapsed", last.Text);
    }

    [Fact]
    public async Task NoHarness_RequestsCarryNoFreehandSurface()
    {
        var (tk, _) = await HostToolkit();
        var m = new Script(Script.Say("done"));
        var c = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = m.Gen, SystemPrompt = "HOST" });
        await c.RunAsync("hi", tk);
        Assert.Equal("echo_tool", Script.ToolNames(m.Reqs[0]));
        Assert.Equal("HOST", Script.SystemOf(m.Reqs[0]));
        Assert.Equal(2, Msgs(m.Reqs[0]).Count);
    }

    [Fact]
    public void HooksNotice_PrintsOnceWhateverAcknowledgeSays_AttachIsSilent()
    {
        var w = new StringWriter();
        FreehandHarness.WarnOutput = w;
        FreehandHarness.ResetWarningForTests();
        try
        {
            new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }).Close();
            new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }).Close();
            Assert.Equal(FreehandHarness.HooksNotice + Environment.NewLine, w.ToString());
            FreehandHarness.ResetWarningForTests();
            w.GetStringBuilder().Clear();
            FreehandHarness.Attach(InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = _ => Script.Say("x") }), new FreehandHarness.Options { AcknowledgeTrusted = true });
            new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true, Hooks = new LlmClient.Hooks() }).Close();
            Assert.Equal("", w.ToString());
        }
        finally
        {
            FreehandHarness.WarnOutput = null;
            FreehandHarness.ResetWarningForTests();
        }
    }

    [Fact]
    public async Task ConcurrentRuns_GetSeparateStateDirs()
    {
        using var h = new Closer(new FreehandHarness(O()));
        var ms = Enumerable.Range(0, 3).Select(_ => new Script(Script.CallBash("c1", "echo x"), Script.Say("done"))).ToList();
        await Task.WhenAll(ms.Select(m => Client(m, h.H).RunAsync("go", null)));
        var paths = ms.Select(m => TranscriptPathIn(Script.SystemOf(m.Reqs[0])!)).ToList();
        Assert.Equal(3, paths.Distinct().Count());
        Assert.All(paths, p => Assert.True(File.Exists(p), p));
    }

    private static async Task<(Toolkit Tk, int[] Ran)> GuardedToolkit()
    {
        var ran = new int[1];
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("guarded", "denied by the host", Schema(), a => { ran[0]++; return "ran"; }));
        return (tk, ran);
    }

    private static LlmClient.Hooks Deny(string why) => new()
    {
        BeforeTool = ev => ev.Name == "guarded" ? LlmClient.ToolOverride.WithResult(ToolResult.Error(why)) : null,
    };

    [Fact]
    public async Task HostHooks_ReachTnTool_ThroughOptionsHarness_AndWithHarness()
    {
        foreach (var how in new[] { "Options.Harness", "WithHarness" })
        {
            var (tk, ran) = await GuardedToolkit();
            using var h = new Closer(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
            var m = new Script(Script.CallBash("c1", "tn-tool call guarded 2>&1; echo \"rc=$?\""), Script.Say("done"));
            var o = new InProcess.Options { Model = "m", Generate = m.Gen, Hooks = Deny("denied by host policy") };
            if (how == "Options.Harness") o.Harness = h.H;
            var c = InProcess.CreateClient(o);
            if (how == "WithHarness") c = c.WithHarness(h.H);
            var res = await c.RunAsync("go", tk);
            Assert.Equal("done", res.Text);
            var outp = Script.ToolMsg(m.Reqs[^1], "c1");
            Assert.True(outp.Contains("denied by host policy") && outp.Contains("rc=1"), $"{how}: the host BeforeTool must gate the bridged call: {outp}");
            Assert.True(ran[0] == 0, $"{how}: a denied tool ran");
        }
    }

    [Fact]
    public async Task HostHooks_ArePerClient_ForOneAdapter()
    {
        var (tk, ran) = await GuardedToolkit();
        using var h = new Closer(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
        const string cmd = "tn-tool call guarded 2>&1; echo \"rc=$?\"";
        var mA = new Script(Script.CallBash("c1", cmd), Script.Say("done"));
        var mB = new Script(Script.CallBash("c1", cmd), Script.Say("done"));
        var cA = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = mA.Gen, Hooks = Deny("client A denies"), Harness = h.H });
        var cB = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = mB.Gen }).WithHarness(h.H); // layered last, no hooks
        await cA.RunAsync("go", tk);
        await cB.RunAsync("go", tk);
        var outA = Script.ToolMsg(mA.Reqs[^1], "c1");
        var outB = Script.ToolMsg(mB.Reqs[^1], "c1");
        Assert.True(outA.Contains("client A denies") && outA.Contains("rc=1"), $"client A's run must pass client A's hooks: {outA}");
        Assert.True(outB.StartsWith("ranrc=0\n"), $"client B's run must not pass client A's hooks: {outB}");
        Assert.Equal(1, ran[0]);
    }

    [Fact]
    public async Task ModelTools_StayModelTools_BesideBash_AndBashHistoryAreIgnored()
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        foreach (var n in new[] { "write_plan", "other_a", "other_b" })
            tk.Register(NativeTool.Of(n, n, Schema(), a => n + " ran"));
        using var h = new Closer(new FreehandHarness(O(o => o.ModelTools = new[] { "write_plan", "bash", "history", "missing" })));
        var m = new Script(
            InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = "c1", Name = "write_plan", Arguments = new Dictionary<string, object?>() }),
            Script.CallBash("c2", "tn-tool list"),
            Script.Say("done"));
        var res = await Client(m, h.H).RunAsync("go", tk);
        Assert.Equal("done", res.Text);
        Assert.Equal("bash,write_plan", string.Join(",", Script.ToolNames(m.Reqs[0]).Split(',').OrderBy(x => x, StringComparer.Ordinal)));
        Assert.Contains("2 more tools are reachable from bash", Msgs(m.Reqs[0])[1].Text);
        Assert.Equal("write_plan ran", Script.ToolMsg(m.Reqs[^1], "c1"));
        var listed = Script.ToolMsg(m.Reqs[^1], "c2");
        Assert.DoesNotContain("write_plan", listed);
        Assert.Contains("other_a", listed);
    }

    private sealed class Closer(FreehandHarness h) : IDisposable
    {
        public FreehandHarness H => h;
        public void Dispose() => h.Close();
    }
}

using System.Diagnostics;
using System.Net;
using System.Text.Json;
using System.Text.Json.Nodes;
using Toolnexus.Harness;

namespace Toolnexus.Tests;

/// <summary>OPT-IN client styles (Toolnexus.Harness): FreehandClient and CodeModeClient, against a scripted
/// OpenAI-shaped mock LLM on a local port. Hermetic: no network, the key is a placeholder.</summary>
[Collection("HarnessStyles")]
public class HarnessStylesTests
{
    private delegate Dictionary<string, object?> Step(JsonNode? req);

    private static Dictionary<string, object?> Call(string id, string name, object args) => new()
    {
        ["role"] = "assistant", ["content"] = null,
        ["tool_calls"] = new object[] { new Dictionary<string, object?> {
            ["id"] = id, ["type"] = "function",
            ["function"] = new Dictionary<string, object?> { ["name"] = name, ["arguments"] = JsonSerializer.Serialize(args) } } },
    };

    private static Dictionary<string, object?> Say(string t) => new() { ["role"] = "assistant", ["content"] = t };

    private sealed class Mock : IDisposable
    {
        public readonly HttpListener Listener = new();
        public readonly string Url;
        public readonly List<JsonNode> Requests = new();
        public readonly List<int> Sizes = new();

        public Mock(params Step[] steps)
        {
            int port;
            { var t = new System.Net.Sockets.TcpListener(IPAddress.Loopback, 0); t.Start(); port = ((IPEndPoint)t.LocalEndpoint).Port; t.Stop(); }
            Url = $"http://127.0.0.1:{port}/";
            Listener.Prefixes.Add(Url);
            Listener.Start();
            var i = 0;
            _ = Task.Run(async () =>
            {
                while (Listener.IsListening)
                {
                    HttpListenerContext c;
                    try { c = await Listener.GetContextAsync(); } catch { return; }
                    byte[] body;
                    using (var ms = new MemoryStream()) { await c.Request.InputStream.CopyToAsync(ms); body = ms.ToArray(); }
                    int n;
                    JsonNode? req = null;
                    try { req = JsonNode.Parse(body); } catch { }
                    lock (Listener) { n = i++; Sizes.Add(body.Length); if (req != null) Requests.Add(req); }
                    if (n >= steps.Length) n = steps.Length - 1;
                    var msg = steps[n](req);
                    var resp = new Dictionary<string, object?>
                    {
                        ["choices"] = new object[] { new Dictionary<string, object?> { ["message"] = msg, ["finish_reason"] = msg.ContainsKey("tool_calls") ? "tool_calls" : "stop" } },
                        ["usage"] = new Dictionary<string, object?> { ["prompt_tokens"] = 1, ["completion_tokens"] = 1, ["total_tokens"] = 2 },
                    };
                    var rb = JsonSerializer.SerializeToUtf8Bytes(resp);
                    c.Response.ContentType = "application/json";
                    c.Response.ContentLength64 = rb.Length;
                    await c.Response.OutputStream.WriteAsync(rb);
                    c.Response.Close();
                }
            });
        }

        public void Dispose() { try { Listener.Stop(); } catch { } }
    }

    private static LlmClient.Options Opts(Mock m) => new()
    {
        BaseUrl = m.Url, Style = "openai", Model = "mock", ApiKey = "YOUR_KEY_HERE", MaxTurns = 10, Retries = 0,
    };

    private static Dictionary<string, object?> Obj(Dictionary<string, object?> props) => new() { ["type"] = "object", ["properties"] = props };
    private static Dictionary<string, object?> Typ(string t) => new() { ["type"] = t };

    private static string[] ToolNames(JsonNode req)
        => req["tools"]!.AsArray().Select(t => t!["function"]!["name"]!.GetValue<string>()).ToArray();

    /// <summary>Runs <paramref name="body"/> with Console.Error captured; returns what was written.</summary>
    private static async Task<string> CaptureStderr(Func<Task> body)
    {
        var old = Console.Error;
        var sw = new StringWriter();
        Console.SetError(sw);
        try { await body(); } finally { Console.SetError(old); }
        return sw.ToString();
    }

    // ---------------------------------------------------------------- freehand

    [Fact]
    public async Task Freehand_ExposesExactlyBashAndHistory_WithTinyPrompt()
    {
        using var m = new Mock(_ => Say("done"));
        var c = await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m), AcknowledgeTrusted = true });
        var res = await c.RunAsync("hi");
        Assert.Equal("done", res.Status);
        Assert.Empty(c.Toolkit.Tools()); // bash and history are added per run by the harness, not registered on the host toolkit
        var req = m.Requests[0];
        Assert.Equal(new[] { "bash", "history" }, ToolNames(req).OrderBy(x => x).ToArray());
        // the pinned prompt with the transcript path in place of the placeholder
        var sys = req["messages"]![0]!["content"]!.GetValue<string>();
        var ph = FreehandClient.Prompt.IndexOf(FreehandHarness.TranscriptPlaceholder, StringComparison.Ordinal);
        Assert.StartsWith(FreehandClient.Prompt[..ph], sys);
        Assert.Contains("transcript.json", sys);
        var bash = req["tools"]!.AsArray().First(t => t!["function"]!["name"]!.GetValue<string>() == "bash")!["function"]!["parameters"]!;
        Assert.Equal("command", bash["required"]![0]!.GetValue<string>());
        Assert.NotNull(bash["properties"]!["timeout_s"]);
    }

    [Fact]
    public async Task Freehand_WarnsOnce_AndAcknowledgeSilences()
    {
        FreehandClient.ResetWarningForTests();
        using var m = new Mock(_ => Say("done"));
        var first = await CaptureStderr(async () => { await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m) }); });
        var second = await CaptureStderr(async () => { await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m) }); });
        Assert.Contains("toolnexus/freehand: trusted mode", first);
        Assert.Equal(1, first.Split("trusted mode").Length - 1);
        Assert.Equal("", second);

        FreehandClient.ResetWarningForTests();
        var quiet = await CaptureStderr(async () => { await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m), AcknowledgeTrusted = true }); });
        Assert.DoesNotContain("trusted mode", quiet); // the hooks notice is separate and printed once per process
    }

    [Fact]
    public async Task Freehand_BashRunsAndReportsExit()
    {
        // 0.32 pinned "[exit: exit status N]" and "[exit: signal: killed]" on a bare toolkit call; the bash tool now lives
        // in the harness (added per run) and ends with "[exit RC, S.Ss]" / "[killed after Ts timeout]" (SPEC §8D).
        using var m = new Mock(
            _ => Call("c1", "bash", new { command = "echo hello" }),
            _ => Call("c2", "bash", new { command = "echo oops >&2; exit 3" }),
            _ => Call("c3", "bash", new { command = "sleep 30", timeout_s = 1 }),
            _ => Say("done"));
        var c = await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m), AcknowledgeTrusted = true });
        var res = await c.RunAsync("go");
        Assert.Equal("done", res.Status);
        string ToolContent(int req, string id)
            => m.Requests[req]["messages"]!.AsArray().Single(x => x!["role"]!.GetValue<string>() == "tool" && x["tool_call_id"]!.GetValue<string>() == id)!["content"]!.GetValue<string>();
        Assert.Matches(@"^hello\n\n\[exit 0, \d+\.\ds\]$", ToolContent(1, "c1"));
        Assert.Matches(@"^oops\n\n\[exit 3, \d+\.\ds\]$", ToolContent(2, "c2"));
        Assert.Equal("[killed after 1s timeout]", ToolContent(3, "c3"));
        c.Close();
    }

    [Fact]
    public async Task Freehand_Prune_ShrinksLaterRequest_KeepsPrefix_NeverOrphans()
    {
        var big = string.Concat(Enumerable.Repeat("noisy-build-log-line\n", 400));
        using var m = new Mock(
            _ => Call("c1", "bash", new { command = "printf 'noisy-build-log-line\\n%.0s' $(seq 1 400)" }),
            _ => Call("c2", "bash", new { command = "printf 'noisy-build-log-line\\n%.0s' $(seq 1 400)" }),
            _ => Call("c3", "history", new { drop = new[] { "c1", "c2" } }),
            _ => Call("c4", "bash", new { command = "echo ok" }),
            _ => Say("done"));
        var c = await FreehandClient.CreateAsync(new FreehandClient.Options { Client = Opts(m), AcknowledgeTrusted = true });
        var res = await c.RunAsync("build and test");
        Assert.Equal("done", res.Status);
        Assert.Equal(5, m.Requests.Count);

        // request 3 (index 2) is the last un-pruned one; request 4 (index 3) follows the history call.
        Assert.True(m.Sizes[3] < m.Sizes[2] / 4, $"prune must shrink the request: {m.Sizes[2]} -> {m.Sizes[3]}");
        Assert.True(m.Sizes[2] > 8000);

        // system + tools prefix is byte-identical across every request.
        foreach (var r in m.Requests)
        {
            Assert.Equal(m.Requests[0]["messages"]![0]!.ToJsonString(), r["messages"]![0]!.ToJsonString());
            Assert.Equal(m.Requests[0]["tools"]!.ToJsonString(), r["tools"]!.ToJsonString());
        }

        // the last turn is untouched; older tool outputs are stubbed.
        var msgs = m.Requests[3]["messages"]!.AsArray();
        var tools = msgs.Where(x => x!["role"]!.GetValue<string>() == "tool").ToList();
        Assert.Equal(3, tools.Count);
        Assert.Equal(History.StubText("c1"), tools[0]!["content"]!.GetValue<string>());
        Assert.Equal(History.StubText("c2"), tools[1]!["content"]!.GetValue<string>());
        Assert.StartsWith("ok: 2 tool result(s) queued", tools[2]!["content"]!.GetValue<string>());

        // never orphans: every tool_call id has exactly one tool message and vice versa, in every request.
        foreach (var r in m.Requests)
        {
            var all = r["messages"]!.AsArray();
            var calls = all.SelectMany(x => x!["tool_calls"]?.AsArray().Select(tc => tc!["id"]!.GetValue<string>()) ?? Enumerable.Empty<string>()).ToList();
            var results = all.Where(x => x!["role"]!.GetValue<string>() == "tool").Select(x => x!["tool_call_id"]!.GetValue<string>()).ToList();
            Assert.Equal(calls.OrderBy(x => x), results.OrderBy(x => x));
        }

        // before the history call nothing is stubbed.
        Assert.DoesNotContain("[pruned by model", m.Requests[2].ToJsonString());
        Assert.Contains("noisy-build-log-line", m.Requests[2].ToJsonString());
    }

    [Fact]
    public async Task Freehand_DoesNotMutateCallerOptions_AndCoreIsUnchanged()
    {
        using var m = new Mock(_ => Say("done"));
        var o = Opts(m);
        o.SystemPrompt = "mine";
        var c = await FreehandClient.CreateAsync(new FreehandClient.Options { Client = o, AcknowledgeTrusted = true });
        Assert.Equal("mine", o.SystemPrompt);
        Assert.Null(o.Hooks);
        Assert.False(o.StopRecovery); // no stop-recovery switched on by the style
        await c.RunAsync("hi");

        // a default client is untouched by the existence of the styles: its system prompt and tools are its own.
        using var m2 = new Mock(_ => Say("done"));
        var plain = LlmClient.Create(Opts(m2));
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("noop", "n", Obj(new()), _ => "x"));
        await plain.RunAsync("hi", tk);
        Assert.Equal(new[] { "noop" }, ToolNames(m2.Requests[0]));
        Assert.DoesNotContain(FreehandClient.Prompt, m2.Requests[0].ToJsonString());
        // core never references the harness assembly: users who never use the styles pull in nothing.
        Assert.DoesNotContain(typeof(LlmClient).Assembly.GetReferencedAssemblies(), a => a.Name == "Toolnexus.Harness");
    }

    // ---------------------------------------------------------------- codemode

    private static async Task<(Toolkit Inner, int[] Calls)> InnerToolkit()
    {
        var calls = new int[1];
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("add", "add two numbers", Obj(new() { ["a"] = Typ("number"), ["b"] = Typ("number") }),
            args => { Interlocked.Increment(ref calls[0]); return (Shared(args["a"]) + Shared(args["b"])).ToString(System.Globalization.CultureInfo.InvariantCulture); }));
        return (tk, calls);
    }

    private static double Shared(object? v) => v is JsonElement je ? je.GetDouble() : Convert.ToDouble(v);

    private const string FanOut = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";

    private static string ToolMessage(JsonNode req, int fromEnd = 1)
        => req["messages"]!.AsArray().Where(x => x!["role"]!.GetValue<string>() == "tool").Reverse().Skip(fromEnd - 1).First()!["content"]!.GetValue<string>();

    [Fact]
    public async Task CodeMode_ModelSeesOnlyReplAndPoll_InnerToolsInPromptOnly()
    {
        var (inner, _) = await InnerToolkit();
        using var m = new Mock(_ => Say("done"));
        var c = await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(m), Tools = inner, AcknowledgeTrusted = true });
        await c.RunAsync("hi");
        var req = m.Requests[0];
        Assert.Equal(new[] { "Poll", "REPL" }, ToolNames(req).OrderBy(x => x, StringComparer.Ordinal).ToArray());
        Assert.Equal(CodeModeClient.PromptPrefix + "add", req["messages"]![0]!["content"]!.GetValue<string>());
        Assert.Equal(new[] { "Poll", "REPL" }, c.Front.Tools().Select(t => t.Name).OrderBy(x => x, StringComparer.Ordinal).ToArray());
        var repl = req["tools"]!.AsArray().First(t => t!["function"]!["name"]!.GetValue<string>() == "REPL")!["function"]!["parameters"]!;
        Assert.Equal("code", repl["required"]![0]!.GetValue<string>());
        Assert.NotNull(repl["properties"]!["detach"]);
    }

    [Fact]
    public async Task CodeMode_WarnsOnce_AndAcknowledgeSilences()
    {
        CodeModeClient.ResetWarningForTests();
        var (inner, _) = await InnerToolkit();
        using var m = new Mock(_ => Say("done"));
        var first = await CaptureStderr(async () => { await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(m), Tools = inner }); });
        var second = await CaptureStderr(async () => { await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(m), Tools = inner }); });
        Assert.Contains("toolnexus/codemode: trusted mode", first);
        Assert.Equal(1, first.Split("trusted mode").Length - 1);
        Assert.Equal("", second);
        CodeModeClient.ResetWarningForTests();
        var quiet = await CaptureStderr(async () => { await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(m), Tools = inner, AcknowledgeTrusted = true }); });
        Assert.Equal("", quiet);
    }

    [Fact]
    public async Task CodeMode_PromiseAllFanOut_AndInnerCallsSkipHooks()
    {
        var (inner, calls) = await InnerToolkit();
        using var m = new Mock(_ => Call("c1", "REPL", new { code = FanOut }), _ => Say("done"));
        var beforeTool = new List<string>();
        var co = Opts(m);
        co.Hooks = new LlmClient.Hooks { BeforeTool = ev => { lock (beforeTool) beforeTool.Add(ev.Name); return null; } };
        var c = await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = co, Tools = inner, AcknowledgeTrusted = true });
        var res = await c.RunAsync("sum");
        Assert.Equal("done", res.Status);
        Assert.Equal("sum 3,30", ToolMessage(m.Requests[1]));
        Assert.Equal(2, calls[0]);
        Assert.Equal(new[] { "REPL" }, beforeTool.ToArray()); // the two inner add calls never reached BeforeTool
    }

    [Fact]
    public async Task CodeMode_DetachThenPoll()
    {
        var (inner, _) = await InnerToolkit();
        using var m = new Mock(
            _ => Call("c1", "REPL", new { code = FanOut, detach = true }),
            _ => Call("c2", "Poll", new { }),
            _ => Call("c3", "Poll", new { }),
            _ => Say("done"));
        var c = await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(m), Tools = inner, AcknowledgeTrusted = true });
        var res = await c.RunAsync("sum");
        Assert.Equal("done", res.Status);
        Assert.Equal("script 1 detached; call Poll", ToolMessage(m.Requests[1]));
        Assert.Equal("script 1: sum 3,30", ToolMessage(m.Requests[2]));
        Assert.Equal("(no pending events)", ToolMessage(m.Requests[3]));
    }

    [Fact]
    public async Task CodeMode_ThrowingScript_ReportsError()
    {
        var (inner, _) = await InnerToolkit();
        var c = await CodeModeClient.CreateAsync(new CodeModeClient.Options { Client = Opts(new Mock(_ => Say("x"))), Tools = inner, AcknowledgeTrusted = true });
        var r = await c.Front.ExecuteAsync("REPL", new Dictionary<string, object?> { ["code"] = "log('before'); throw new Error('boom')" });
        Assert.Contains("before", r.Output);
        Assert.Contains("error: boom", r.Output);
        var u = await c.Front.ExecuteAsync("REPL", new Dictionary<string, object?> { ["code"] = "const x = await tools.nope({}); log('done', typeof x)" });
        Assert.Equal("done string", u.Output); // an unknown inner tool resolves (never hangs the script)
    }

    [Fact]
    public async Task CodeMode_HangingScript_TimesOut_AndChildIsKilled()
    {
        var (inner, _) = await InnerToolkit();
        var c = await CodeModeClient.CreateAsync(new CodeModeClient.Options
        {
            Client = Opts(new Mock(_ => Say("x"))), Tools = inner, AcknowledgeTrusted = true, ScriptTimeout = TimeSpan.FromSeconds(1.5),
        });
        var sw = Stopwatch.StartNew();
        var r = await c.Front.ExecuteAsync("REPL", new Dictionary<string, object?> { ["code"] = "log('pid', process.pid); await new Promise(()=>{ setInterval(()=>{}, 1000); })" });
        sw.Stop();
        Assert.Contains("error: script timed out", r.Output);
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(20), "the hang must be cut off by the timeout");
        var pid = int.Parse(r.Output.Split('\n').First(l => l.StartsWith("pid ")).Split(' ')[1]);
        var alive = false;
        for (var i = 0; i < 20; i++)
        {
            try { using var p = Process.GetProcessById(pid); alive = !p.HasExited; }
            catch (ArgumentException) { alive = false; }
            if (!alive) break;
            await Task.Delay(100);
        }
        Assert.False(alive, "the timed-out node child must be killed (no orphan)");
    }

    [Fact]
    public async Task CodeMode_MissingRuntime_IsAClearError()
    {
        var (inner, _) = await InnerToolkit();
        var ex = await Assert.ThrowsAsync<InvalidOperationException>(() => CodeModeClient.CreateAsync(
            new CodeModeClient.Options { Client = Opts(new Mock(_ => Say("x"))), Tools = inner, Node = "definitely-not-a-runtime-xyz", AcknowledgeTrusted = true }));
        Assert.Contains("codemode: runtime \"definitely-not-a-runtime-xyz\" not found", ex.Message);
    }
}

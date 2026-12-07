using System.Collections.Concurrent;
using System.Net;
using System.Text;
using Toolnexus.Agents;

namespace Toolnexus.Tests;

/// <summary>SPEC §8E long autonomous runs: verify-and-retry, resume after a limit stop (turn-atomic
/// stored history) and the cache-hit share. Hermetic: a scripted handler replays replies
/// ("@call" = an echo tool call); the last reply repeats.</summary>
public class LongRunTests
{
    private sealed class Wire : HttpMessageHandler
    {
        private readonly string[] _replies;
        public readonly List<Dictionary<string, object?>> Bodies = new();
        public string? Usage; // raw JSON object text for the "usage" field, or null
        public Wire(params string[] replies) => _replies = replies;

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            var raw = await request.Content!.ReadAsStringAsync(ct);
            var body = Json.ParseObjectLoose(raw);
            string reply;
            lock (Bodies) { Bodies.Add(body); reply = _replies[Math.Min(Bodies.Count - 1, _replies.Length - 1)]; }
            var call = reply == "@call";
            var anthropic = request.RequestUri!.AbsolutePath.EndsWith("/messages");
            var stream = body.Get("stream") is true;
            var usage = Usage == null ? "" : ",\"usage\":" + Usage;
            const string args = "{\\\"text\\\":\\\"hi\\\"}";
            string text, type;
            if (stream)
            {
                type = "text/event-stream";
                if (anthropic)
                    text = call
                        ? "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"echo\"}}\n\n" +
                          "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"" + args + "\"}}\n\n" +
                          "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"
                        : "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                          "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"" + reply + "\"}}\n\n" +
                          "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n";
                else
                    text = call
                        ? "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"echo\",\"arguments\":\"" + args + "\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
                        : "data: {\"choices\":[{\"delta\":{\"content\":\"" + reply + "\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
            }
            else
            {
                type = "application/json";
                if (anthropic)
                    text = call
                        ? "{\"content\":[{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"echo\",\"input\":{\"text\":\"hi\"}}],\"stop_reason\":\"tool_use\"" + usage + "}"
                        : "{\"content\":[{\"type\":\"text\",\"text\":\"" + reply + "\"}],\"stop_reason\":\"end_turn\"" + usage + "}";
                else
                    text = call
                        ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"echo\",\"arguments\":\"" + args + "\"}}]},\"finish_reason\":\"tool_calls\"}]" + usage + "}"
                        : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + reply + "\"},\"finish_reason\":\"stop\"}]" + usage + "}";
            }
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(text, Encoding.UTF8, type) };
        }

        public List<object?> Sent(int i) => (List<object?>)Bodies[i]["messages"]!;
    }

    private static LlmClient.Options Opts(Wire w, string style, int maxTurns = 10, IConversationStore? store = null) => new()
    {
        Store = store,
        BaseUrl = "http://stub.invalid/v1", Style = style, Model = "m", ApiKey = "k",
        HttpClient = new HttpClient(w), MaxTurns = maxTurns,
    };

    private static async Task<Toolkit> Kit(Func<string>? onEcho = null)
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        tk.Register(NativeTool.Of("echo", "echo", null, (IDictionary<string, object?> a) => (object)ToolResult.Ok(onEcho?.Invoke() ?? a.Get("text")?.ToString() ?? "")));
        return tk;
    }

    public static IEnumerable<object[]> Entries()
    {
        foreach (var style in new[] { "openai", "anthropic" })
            foreach (var mode in new[] { "run", "stream" })
                yield return new object[] { style, mode };
    }

    private static async Task<LlmClient.RunResult> Go(string mode, LlmClient client, Toolkit tk, string? id = null, CancellationToken ct = default)
        => mode == "run" ? await client.AskAsync("go", tk, id, null, ct) : await client.StreamAsync("go", tk, _ => { }, id, ct);

    private static string Role(object? m) => (string)((IDictionary<string, object?>)m!)["role"]!;
    private static object? Content(object? m) => ((IDictionary<string, object?>)m!)["content"];

    // ------------------------------------------------------------------ verify

    [Theory, MemberData(nameof(Entries))]
    public async Task Verify_PassFirstTime_IsDoneWithOutcome(string style, string mode)
    {
        var w = new Wire("all green");
        var o = Opts(w, style).WithVerify(_ => new LlmClient.VerifyResult(true, "fine"));
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(o), tk);
        Assert.Equal("done", r.Status);
        Assert.Null(r.Limit);
        Assert.Equal(new LlmClient.VerifyOutcome(true, 0, "fine"), r.Verify);
        Assert.Single(w.Bodies);
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Verify_FailThenPass_AppendsOutputAsUserMessageAndRetries(string style, string mode)
    {
        var w = new Wire("draft", "fixed");
        var seen = new List<string>();
        var o = Opts(w, style).WithVerify(ev =>
        {
            seen.Add($"{ev.Turn}:{ev.Text}");
            return ev.Text == "fixed" ? new LlmClient.VerifyResult(true, "ok") : new LlmClient.VerifyResult(false, "tests red");
        });
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(o), tk);
        Assert.Equal("done", r.Status);
        Assert.Equal("fixed", r.Text);
        Assert.Equal(new LlmClient.VerifyOutcome(true, 1, "ok"), r.Verify);
        Assert.Equal(new[] { "0:draft", "1:fixed" }, seen);
        var second = w.Sent(1);
        Assert.Equal("user", Role(second[^1]));
        Assert.Equal("tests red", Content(second[^1]));
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Verify_RetriesExhausted_IsIncompleteWithLimitVerify(string style, string mode)
    {
        var w = new Wire("nope");
        var o = Opts(w, style).WithVerify(_ => new LlmClient.VerifyResult(false, "still red")).WithMaxVerifyRetries(2);
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(o), tk);
        Assert.Equal("incomplete", r.Status);
        Assert.Equal("verify", r.Limit);
        Assert.True(r.Resumable);
        Assert.Equal(new LlmClient.VerifyOutcome(false, 2, "still red"), r.Verify);
        Assert.Equal(3, w.Bodies.Count); // first answer + 2 retries
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Verify_RunsOnTheLastAllowedTurn_AndNeverSilentlyDone(string style, string mode)
    {
        var w = new Wire("only answer");
        var o = Opts(w, style, maxTurns: 1).WithVerify(_ => new LlmClient.VerifyResult(false, "red"));
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(o), tk);
        Assert.Equal("incomplete", r.Status);
        Assert.Equal("verify", r.Limit);
        Assert.Equal(0, r.Verify!.Retries);
        Assert.False(r.Verify.Passed);
        Assert.Single(w.Bodies);

        // ...and a pass on that same last turn is a normal done.
        var w2 = new Wire("only answer");
        var r2 = await Go(mode, LlmClient.Create(Opts(w2, style, maxTurns: 1).WithVerify(_ => new LlmClient.VerifyResult(true))), tk);
        Assert.Equal("done", r2.Status);
        Assert.True(r2.Verify!.Passed);
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Verify_Throw_CountsAsFailureWithErrorText(string style, string mode)
    {
        var w = new Wire("a", "b");
        var n = 0;
        var o = Opts(w, style).WithVerifyAsync(async _ =>
        {
            await Task.Yield();
            if (n++ == 0) throw new InvalidOperationException("checker crashed");
            return new LlmClient.VerifyResult(true);
        });
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(o), tk);
        Assert.Equal("done", r.Status);
        Assert.Equal(1, r.Verify!.Retries);
        Assert.Equal("checker crashed", Content(w.Sent(1)[^1]));
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task AbsentOptions_LeaveBehaviourUnchanged(string style, string mode)
    {
        var w = new Wire("@call", "done");
        await using var tk = await Kit();
        var r = await Go(mode, LlmClient.Create(Opts(w, style)), tk);
        Assert.Equal("done", r.Status);
        Assert.Null(r.Verify);
        Assert.False(r.Resumable);
        Assert.Equal("", r.ConversationId);
        Assert.Equal(2, w.Bodies.Count);
        foreach (var b in w.Bodies) Assert.DoesNotContain("verif", Json.Stringify(b).ToLowerInvariant());
        // the second request is exactly [..., assistant call, tool result]: nothing injected after it
        var last = w.Sent(1)[^1];
        Assert.Equal(style == "openai" ? "tool" : "user", Role(last));
    }

    // ------------------------------------------------------------------ resume / turn-atomic store

    [Theory, MemberData(nameof(Entries))]
    public async Task Resume_AfterLimitStop_ContinuesFromPersistedHistory(string style, string mode)
    {
        var w = new Wire("@call", "finished");
        var store = new InMemoryConversationStore();
        var client = LlmClient.Create(Opts(w, style, maxTurns: 1, store: store));
        await using var tk = await Kit();
        var r1 = await Go(mode, client, tk, "job-1");
        Assert.Equal("incomplete", r1.Status);
        Assert.Equal("maxTurns", r1.Limit);
        Assert.True(r1.Resumable);
        Assert.Equal("job-1", r1.ConversationId);
        var stored = await store.GetAsync("job-1");
        Assert.NotNull(stored);
        Assert.Equal(r1.Messages.Count, stored!.Count);

        var r2 = await Go(mode, client, tk, "job-1");
        Assert.Equal("done", r2.Status);
        Assert.False(r2.Resumable);
        Assert.Equal("finished", r2.Text);
        // the continuation request carries the first run's history (user "go", call, result) before the new prompt
        Assert.True(w.Sent(1).Count >= stored.Count + 1);
    }

    private static void AssertTurnAtomic(IReadOnlyList<object?> msgs, string style)
    {
        var resultIds = new HashSet<string>();
        var callIds = new List<string>();
        foreach (var m in msgs.OfType<IDictionary<string, object?>>())
        {
            if (style == "openai")
            {
                if (m.Get("role") as string == "tool") resultIds.Add(m.Get("tool_call_id")!.ToString()!);
                if (m.Get("tool_calls") is List<object?> tcs)
                    callIds.AddRange(tcs.OfType<IDictionary<string, object?>>().Select(c => c.Get("id")!.ToString()!));
            }
            else if (m.Get("content") is List<object?> blocks)
            {
                foreach (var b in blocks.OfType<IDictionary<string, object?>>())
                {
                    if (b.Get("type") as string == "tool_use") callIds.Add(b.Get("id")!.ToString()!);
                    if (b.Get("type") as string == "tool_result") resultIds.Add(b.Get("tool_use_id")!.ToString()!);
                }
            }
        }
        Assert.NotEmpty(callIds);
        foreach (var id in callIds) Assert.Contains(id, resultIds);
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Store_NeverHoldsAToolCallWithoutItsResult_WhenTheTurnIsCancelledMidTool(string style, string mode)
    {
        var w = new Wire("@call", "unreachable");
        var store = new InMemoryConversationStore();
        var client = LlmClient.Create(Opts(w, style, store: store));
        var started = new ManualResetEventSlim();
        var gate = new ManualResetEventSlim();
        await using var tk = await Kit(() => { started.Set(); gate.Wait(TimeSpan.FromSeconds(20)); return "late"; });
        using var cts = new CancellationTokenSource();
        var run = Go(mode, client, tk, "cancelled", cts.Token);
        Assert.True(started.Wait(TimeSpan.FromSeconds(10)));
        cts.Cancel();
        try { await Assert.ThrowsAnyAsync<OperationCanceledException>(() => run); }
        finally { gate.Set(); }
        var stored = await store.GetAsync("cancelled");
        Assert.NotNull(stored);
        AssertTurnAtomic(stored!, style);
    }

    [Theory, MemberData(nameof(Entries))]
    public async Task Store_NeverHoldsAToolCallWithoutItsResult_WhenTheTurnFails(string style, string mode)
    {
        await using var tk = await Kit();
        // fail the SECOND LLM call, after the first turn executed its tool
        var failing = new Wire("@call");
        var store = new InMemoryConversationStore();
        var client2 = LlmClient.Create(new LlmClient.Options
        {
            Store = store,
            BaseUrl = "http://stub.invalid/v1", Style = style, Model = "m", ApiKey = "k", Retries = 0,
            HttpClient = new HttpClient(new FailSecond(failing)),
        });
        await Assert.ThrowsAnyAsync<Exception>(() => Go(mode, client2, tk, "failed"));
        var stored = await store.GetAsync("failed");
        Assert.NotNull(stored);
        AssertTurnAtomic(stored!, style);
    }

    private sealed class FailSecond : DelegatingHandler
    {
        private int _n;
        public FailSecond(HttpMessageHandler inner) : base(inner) { }
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
            => Interlocked.Increment(ref _n) >= 2
                ? Task.FromResult(new HttpResponseMessage(HttpStatusCode.BadRequest) { Content = new StringContent("{\"error\":\"boom\"}") })
                : base.SendAsync(request, ct);
    }

    // ------------------------------------------------------------------ cache-hit share

    private static async Task<List<MetricEvent>> Llm(string style, string usage, bool stream = false)
    {
        var w = new Wire("ok") { Usage = usage };
        var events = new ConcurrentQueue<MetricEvent>();
        var o = Opts(w, style);
        o.OnMetric = events.Enqueue;
        await using var tk = await Kit();
        var c = LlmClient.Create(o);
        if (stream) await c.StreamAsync("hi", tk, _ => { }); else await c.RunAsync("hi", tk);
        return events.Where(e => e.Event == "llm").ToList();
    }

    [Fact]
    public async Task CacheHitShare_Anthropic_IsReadOverPromptPlusReadPlusWrite()
    {
        var e = Assert.Single(await Llm("anthropic", "{\"input_tokens\":50,\"output_tokens\":4,\"cache_read_input_tokens\":300,\"cache_creation_input_tokens\":50}"));
        Assert.Equal(0.75, e.CacheHitShare, 6);
    }

    [Fact]
    public async Task CacheHitShare_OpenAi_IsCachedOverPrompt()
    {
        var e = Assert.Single(await Llm("openai", "{\"prompt_tokens\":500,\"completion_tokens\":4,\"total_tokens\":504,\"prompt_tokens_details\":{\"cached_tokens\":125}}"));
        Assert.Equal(0.25, e.CacheHitShare, 6);
    }

    [Fact]
    public async Task CacheHitShare_IsZeroWithoutCacheData()
    {
        var e = Assert.Single(await Llm("openai", "{\"prompt_tokens\":5,\"completion_tokens\":4,\"total_tokens\":9}"));
        Assert.Equal(0, e.CacheHitShare);
        Assert.DoesNotContain("share", e.Event);
    }

    // ------------------------------------------------------------------ compaction keeps the cacheable prefix

    [Theory]
    [InlineData("openai")]
    [InlineData("anthropic")]
    public async Task Compaction_KeepsSystemAndToolsPrefixByteIdentical(string style)
    {
        var w = new Wire("@call", "@call", "@call", "@call", "done");
        var compactions = 0;
        var o = Opts(w, style);
        o.SystemPrompt = "You are a careful agent. Stable prefix.";
        o.Hooks = new LlmClient.Hooks
        {
            BeforeLLM = Compaction.Compactor(new Compaction.Options
            {
                MaxTokens = 40, KeepTail = 2, Summarize = older => "summary of " + older.Count,
                OnCompact = _ => compactions++,
            }),
        };
        await using var tk = await Kit();
        var r = await LlmClient.Create(o).RunAsync("go", tk);
        Assert.Equal("done", r.Status);
        Assert.True(compactions > 0, "the test must actually compact");
        string Prefix(Dictionary<string, object?> b) => style == "openai"
            ? Json.Stringify(((List<object?>)b["messages"]!)[0]) + Json.Stringify(b["tools"])
            : Json.Stringify(b["system"]) + Json.Stringify(b["tools"]);
        var first = Prefix(w.Bodies[0]);
        Assert.Contains("Stable prefix", first);
        foreach (var b in w.Bodies) Assert.Equal(first, Prefix(b));
    }
}

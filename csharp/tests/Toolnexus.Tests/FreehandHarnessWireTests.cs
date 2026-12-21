using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Toolnexus.Harness;

namespace Toolnexus.Tests;

/// <summary>
/// The freehand seam over the real HTTP loops: streaming and non-streaming, openai and anthropic, rejection rollback, attachments
/// and resume. A scripted handler plays the provider; nothing leaves the process.
/// </summary>
public class FreehandHarnessWireTests
{
    private abstract record Act;
    private sealed record Call(string Id, string Cmd) : Act;
    private sealed record Say(string Text) : Act;
    private sealed record Fail(int Status, string Body) : Act;

    private sealed class Wire : HttpMessageHandler
    {
        private readonly Func<int, string, Act> _fn;
        private readonly string _style;
        private readonly object _gate = new();
        public readonly List<string> Raw = new();
        public long Prompt = 100, Completion = 5, CacheRead = 0;

        public Wire(string style, Func<int, string, Act> fn) { _style = style; _fn = fn; }

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            var raw = await request.Content!.ReadAsStringAsync(ct);
            int n;
            lock (_gate) { Raw.Add(raw); n = Raw.Count - 1; }
            var stream = raw.Contains("\"stream\":true", StringComparison.Ordinal);
            var act = _fn(n, raw);
            if (act is Fail f)
                return new HttpResponseMessage((HttpStatusCode)f.Status) { Content = new StringContent(f.Body, Encoding.UTF8, "application/json") };
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(Render(act, stream), Encoding.UTF8, stream ? "text/event-stream" : "application/json") };
        }

        private static string J(object o) => JsonSerializer.Serialize(o);

        private string Render(Act act, bool stream)
        {
            if (_style == "openai")
            {
                var usage = new { prompt_tokens = Prompt, completion_tokens = Completion, total_tokens = Prompt + Completion };
                if (!stream)
                    return act is Call c
                        ? J(new { choices = new[] { new { message = new { role = "assistant", content = (string?)null, tool_calls = new[] { new { id = c.Id, type = "function", function = new { name = "bash", arguments = J(new { command = c.Cmd }) } } } }, finish_reason = "tool_calls" } }, usage })
                        : J(new { choices = new[] { new { message = new { role = "assistant", content = ((Say)act).Text }, finish_reason = "stop" } }, usage });
                var sb = new StringBuilder();
                if (act is Call sc)
                    sb.Append("data: ").Append(J(new { choices = new[] { new { delta = new { tool_calls = new[] { new { index = 0, id = sc.Id, function = new { name = "bash", arguments = J(new { command = sc.Cmd }) } } } }, finish_reason = "tool_calls" } } })).Append("\n\n");
                else
                    sb.Append("data: ").Append(J(new { choices = new[] { new { delta = new { content = ((Say)act).Text }, finish_reason = "stop" } } })).Append("\n\n");
                sb.Append("data: [DONE]\n\n");
                return sb.ToString();
            }
            var u = new { input_tokens = Prompt, output_tokens = Completion, cache_read_input_tokens = CacheRead };
            if (!stream)
                return act is Call c
                    ? J(new { content = new object[] { new { type = "tool_use", id = c.Id, name = "bash", input = new { command = c.Cmd } } }, stop_reason = "tool_use", usage = u })
                    : J(new { content = new object[] { new { type = "text", text = ((Say)act).Text } }, stop_reason = "end_turn", usage = u });
            var s = new StringBuilder();
            s.Append("data: ").Append(J(new { type = "message_start", message = new { usage = new { input_tokens = Prompt } } })).Append("\n\n");
            if (act is Call ac)
            {
                s.Append("data: ").Append(J(new { type = "content_block_start", index = 0, content_block = new { type = "tool_use", id = ac.Id, name = "bash" } })).Append("\n\n");
                s.Append("data: ").Append(J(new { type = "content_block_delta", index = 0, delta = new { type = "input_json_delta", partial_json = J(new { command = ac.Cmd }) } })).Append("\n\n");
                s.Append("data: ").Append(J(new { type = "message_delta", delta = new { stop_reason = "tool_use" }, usage = new { output_tokens = Completion } })).Append("\n\n");
            }
            else
            {
                s.Append("data: ").Append(J(new { type = "content_block_start", index = 0, content_block = new { type = "text", text = "" } })).Append("\n\n");
                s.Append("data: ").Append(J(new { type = "content_block_delta", index = 0, delta = new { type = "text_delta", text = ((Say)act).Text } })).Append("\n\n");
                s.Append("data: ").Append(J(new { type = "message_delta", delta = new { stop_reason = "end_turn" }, usage = new { output_tokens = Completion } })).Append("\n\n");
            }
            s.Append("data: {\"type\":\"message_stop\"}\n\n");
            return s.ToString();
        }
    }

    private static LlmClient Client(Wire w, string style) => LlmClient.Create(new LlmClient.Options
    {
        BaseUrl = "http://stub.invalid/v1", Style = style, Model = "m", ApiKey = "k", HttpClient = new HttpClient(w), Retries = 0, MaxTurns = 10, SystemPrompt = "HOST",
    });

    private static FreehandHarness.Options O(Action<FreehandHarness.Options>? f = null)
    {
        var o = new FreehandHarness.Options { AcknowledgeTrusted = true, Hooks = new LlmClient.Hooks() };
        f?.Invoke(o);
        return o;
    }

    private static string PathIn(string raw)
    {
        var m = Regex.Match(raw, @"(/[A-Za-z0-9_./-]+/transcript\.json)");
        Assert.True(m.Success, "no transcript path in the request");
        return m.Groups[1].Value;
    }

    private static string EditCmd(string path, string extraItem)
        => "printf '%s' '{\"items\":[{\"id\":\"c0\",\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"ctx\"}]},{\"id\":\"i1\",\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"go\"}]}," + extraItem + "]}' > " + path;

    private const string Marker = "EDITED-MARKER-XYZ";
    private const string MarkerItem = "{\"id\":\"i9\",\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"" + Marker + "\"}]}";

    [Theory]
    [InlineData("openai", false)]
    [InlineData("openai", true)]
    [InlineData("anthropic", false)]
    [InlineData("anthropic", true)]
    public async Task MultiTurn_ToolUsePairs_ContextBlockAndMeter(string style, bool stream)
    {
        var w = new Wire(style, (n, _) => n == 0 ? new Call("c1", "echo hi") : new Say("done")) { CacheRead = style == "anthropic" ? 50 : 0 };
        using var h = new FreehandHarness(O());
        var c = Client(w, style).WithHarness(h);
        var res = stream ? await c.StreamAsync("go", null, _ => { }) : await c.RunAsync("go", null);
        Assert.Equal("done", res.Text);
        Assert.Equal(2, w.Raw.Count);
        using var req2 = JsonDocument.Parse(w.Raw[1]);
        var all = w.Raw[1];
        Assert.Contains("Environment: cwd ", all);
        Assert.Contains("hi\\n\\n[exit 0, ", all);
        var msgs = req2.RootElement.GetProperty("messages").EnumerateArray().ToList();
        if (style == "anthropic")
        {
            Assert.Contains(PathIn(all), all); // the system prompt carries the transcript path
            var use = msgs.SelectMany(m => m.GetProperty("content").ValueKind == JsonValueKind.Array ? m.GetProperty("content").EnumerateArray() : Enumerable.Empty<JsonElement>())
                .Where(b => b.GetProperty("type").GetString() == "tool_use").ToList();
            var res2 = msgs.SelectMany(m => m.GetProperty("content").ValueKind == JsonValueKind.Array ? m.GetProperty("content").EnumerateArray() : Enumerable.Empty<JsonElement>())
                .Where(b => b.GetProperty("type").GetString() == "tool_result").ToList();
            Assert.Single(use);
            Assert.Single(res2);
            Assert.Equal("c1", use[0].GetProperty("id").GetString());
            Assert.Equal("c1", res2[0].GetProperty("tool_use_id").GetString());
            if (!stream) Assert.Contains("[harness] turn 1 | context 150 tokens", all); // anthropic: input + cache read
        }
        else if (!stream) Assert.Contains("[harness] turn 1 | context 100 tokens", all);
        var path = PathIn(w.Raw[0]);
        Assert.True(File.Exists(path));
        Assert.Contains("\"call\": \"c1\"", File.ReadAllText(path));
    }

    [Theory]
    [InlineData("openai")]
    [InlineData("anthropic")]
    public async Task ModelAddsRemoteImageWithNoMimeType_ReachesTheWire(string style)
    {
        const string item = "{\"id\":\"i9\",\"role\":\"user\",\"parts\":[{\"type\":\"image\",\"url\":\"https://example.com/x.png\"}]}";
        var w = new Wire(style, (n, raw) => n == 0 ? new Call("c1", EditCmd(PathIn(raw), item)) : new Say("done"));
        using var h = new FreehandHarness(O());
        var res = await Client(w, style).WithHarness(h).RunAsync("go", null);
        Assert.Equal("done", res.Text);
        Assert.Contains("https://example.com/x.png", w.Raw[1]);
        Assert.Contains(style == "openai" ? "image_url" : "\"type\":\"image\"", w.Raw[1]);
    }

    [Fact]
    public async Task ModelAddsUnknownPartType_BecomesATextLine_NotAFailure()
    {
        const string item = "{\"id\":\"i9\",\"role\":\"user\",\"parts\":[{\"type\":\"hologram\",\"url\":\"/tmp/x\"}]}";
        var w = new Wire("anthropic", (n, raw) => n == 0 ? new Call("c1", EditCmd(PathIn(raw), item)) : new Say("done"));
        using var h = new FreehandHarness(O());
        var res = await Client(w, "anthropic").WithHarness(h).RunAsync("go", null);
        Assert.Equal("done", res.Text);
        Assert.Contains("hologram not attached: only images can be added by path", w.Raw[1]);
    }

    private static readonly byte[] Png = Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");

    [Fact]
    public async Task Attachments_ImageSent_AudioPlaceholderOnAnthropic()
    {
        var w = new Wire("anthropic", (_, _) => new Say("done"));
        using var h = new FreehandHarness(O());
        var parts = new List<ContentPart>
        {
            ContentPart.FromText("look"),
            ContentPart.FromBytes(Png, "image/png", "shot.png"),
            ContentPart.FromBytes(new byte[16], "audio/wav", "clip.wav"),
        };
        var res = await Client(w, "anthropic").WithHarness(h).AskAsync(parts, null);
        Assert.Equal("done", res.Text);
        var raw = w.Raw[0];
        Assert.Contains("\"type\":\"image\"", raw);
        Assert.Contains("[audio attached: blobs/", raw);
        Assert.Contains("audio/wav 16 bytes; open it from bash]", raw);
        Assert.Contains("Attachments (files on disk, open them from bash):", raw);
        Assert.Contains("shot.png", raw);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task EditRolledBackOnProviderRejection_OneRetry_WithNote(bool stream)
    {
        var w = new Wire("openai", (n, raw) =>
        {
            if (n == 0) return new Call("c1", EditCmd(PathIn(raw), MarkerItem));
            if (n == 1) return new Fail(400, "{\"error\":{\"message\":\"invalid message sequence\"}}");
            return new Say("done");
        });
        var edits = new List<TranscriptEdit>();
        using var h = new FreehandHarness(O(o => o.OnTranscriptEdit = edits.Add));
        var c = Client(w, "openai").WithHarness(h);
        var res = stream ? await c.StreamAsync("go", null, _ => { }) : await c.RunAsync("go", null);
        Assert.Equal("done", res.Text);
        Assert.Equal(3, w.Raw.Count); // exactly one retry
        // the marker is in the bash command (an assistant call, kept) and, until the rollback, in the edited item
        Assert.Equal(2, Regex.Matches(w.Raw[1], Marker).Count);
        Assert.Equal(1, Regex.Matches(w.Raw[2], Marker).Count);
        Assert.Contains("the provider rejected your edited transcript.json; restored the last accepted version.", w.Raw[2]);
        Assert.Contains(edits, e => e.Result == "adopted");
        Assert.Contains(edits, e => e.Result == "rolled back" && e.When == "rejected");
    }

    [Fact]
    public async Task ContextOverflowRejection_IsNotRetriedByTheHarness()
    {
        const string body = "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"This model's maximum context length is 8 tokens\"}}";
        Assert.True(LlmClient.IsContextOverflow(400, body));
        var w = new Wire("openai", (n, raw) =>
        {
            if (n == 0) return new Call("c1", EditCmd(PathIn(raw), MarkerItem));
            return new Fail(400, body);
        });
        using var h = new FreehandHarness(O());
        await Assert.ThrowsAnyAsync<Exception>(() => Client(w, "openai").WithHarness(h).RunAsync("go", null));
        Assert.Equal(2, w.Raw.Count);
    }

    [Fact]
    public async Task Resume_PerConversationDir_ContinuesTheFile_StoreKeepsUneditedMessages()
    {
        var dir = HX.TempDir();
        try
        {
            var calls = 0;
            var w = new Wire("openai", (_, _) => calls++ switch { 0 => new Call("c1", "echo one"), 1 => new Say("first"), _ => new Say("second") });
            var store = new InMemoryConversationStore();
            using var h = new FreehandHarness(O(o => o.StateDir = dir));
            var client = LlmClient.Create(new LlmClient.Options
            {
                BaseUrl = "http://stub.invalid/v1", Style = "openai", Model = "m", ApiKey = "k", HttpClient = new HttpClient(w), Retries = 0, Store = store,
            }).WithHarness(h);
            await client.AskAsync("q1", null, "conv-1");
            await client.AskAsync("q2", null, "conv-1");
            var file = Path.Combine(dir, "conv-1", "transcript.json");
            Assert.True(File.Exists(file));
            var text = File.ReadAllText(file);
            Assert.Equal(1, Regex.Matches(text, "Environment: cwd").Count);
            foreach (var want in new[] { "q1", "first", "q2", "second" }) Assert.Contains(want, text);
            var last = w.Raw[^1];
            Assert.Contains("q1", last);
            Assert.Contains("first", last);
            // the host store keeps the unedited conversation: no context block, no meter note
            var stored = JsonSerializer.Serialize(await store.GetAsync("conv-1"));
            Assert.DoesNotContain("Environment: cwd", stored);
            Assert.DoesNotContain("[harness] turn", stored);
            Assert.Contains("q2", stored);
        }
        finally { Directory.Delete(dir, true); }
    }
}

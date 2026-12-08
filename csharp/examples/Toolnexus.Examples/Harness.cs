using System.Net;
using System.Text;
using System.Text.Json;
using Toolnexus.Harness;

namespace Toolnexus.Examples;

/// <summary>
/// The two opt-in harness styles on the 0.32 seam (SPEC 8D), hermetic: a loopback stub plays an OpenAI-compatible
/// model, so no key or network is needed. Codemode needs <c>node</c> or <c>bun</c> on PATH; freehand needs <c>bash</c>.
/// <para>Freehand is attached to YOUR client (its host BeforeTool hook and system prompt still apply); codemode is
/// layered over a toolkit, so scripts call <c>ops.add({a:2,b:3})</c> and <c>print(...)</c>.</para>
/// <para><c>dotnet run --project examples/Toolnexus.Examples -- harness</c> (from the csharp/ directory)</para>
/// </summary>
internal static class Harness
{
    private const string HostPrompt = "You are the host's assistant.";

    private static void Check(bool cond, string what)
    {
        if (!cond) throw new InvalidOperationException("harness example failed: " + what);
    }

    public static async Task<int> Run()
    {
        // 1) Freehand on the host's client: bash + history added, host hook + host prompt kept.
        var fReqs = new List<string>();
        var seenBash = new List<string>();
        using (var stub = new OpenAiStub(fReqs, n => n == 1
            ? ToolCall("c1", "bash", """{"command":"echo hi"}""")
            : Text("The shell said hi.")))
        {
            var host = LlmClient.Create(Opts(stub.BaseUrl)
                .WithSystemPrompt(HostPrompt)
                .WithHooks(new LlmClient.Hooks
                {
                    BeforeTool = ev => { if (ev.Name == "bash") seenBash.Add(ev.Args["command"]?.ToString() ?? ""); return null; },
                }));
            var fh = host.WithHarness(new FreehandHarness(new FreehandHarness.Options { AcknowledgeTrusted = true }));
            try
            {
                var res = await fh.RunAsync("Run echo hi and tell me what it printed.", null);
                var toolOut = ToolMessage(fReqs[1]);
                Console.WriteLine($"freehand: answer=\"{res.Text}\" toolOutput={toolOut.Trim()} hostHookSawBash=[{string.Join(",", seenBash)}]");
                Check(res.Text.Contains("hi"), "freehand answer");
                Check(toolOut.Contains("hi"), "bash result reached the model");
                Check(seenBash.SequenceEqual(new[] { "echo hi" }), "host BeforeTool observed bash");
                Check(fReqs[0].Contains(HostPrompt), "host system prompt kept");
                Check(fReqs[0].Contains("bash"), "freehand prompt/tools present");
            }
            finally { fh.Close(); }
        }

        // 2) Codemode: REPL + Poll over a toolkit with one native tool; the script calls ops.add and print.
        var cReqs = new List<string>();
        using (var stub = new OpenAiStub(cReqs, n => n == 1
            ? ToolCall("c1", "REPL", """{"code":"print(await ops.add({a:2,b:3}))"}""")
            : Text("2 + 3 = 5")))
        {
            await using var tk = await Toolkit.CreateAsync(new Toolkit.Options
            {
                Builtins = false,
                ExtraTools = new List<ITool>
                {
                    NativeTool.Of("add", "Add two numbers", new Dictionary<string, object?>
                    {
                        ["type"] = "object",
                        ["properties"] = new Dictionary<string, object?>
                        {
                            ["a"] = new Dictionary<string, object?> { ["type"] = "number" },
                            ["b"] = new Dictionary<string, object?> { ["type"] = "number" },
                        },
                    }, (IDictionary<string, object?> a) => (Convert.ToDouble(a["a"]?.ToString()) + Convert.ToDouble(a["b"]?.ToString())).ToString()),
                },
            });
            var host = LlmClient.Create(Opts(stub.BaseUrl).WithSystemPrompt(HostPrompt));
            var cm = host.WithHarness(new CodemodeHarness(new CodemodeHarness.Options { AcknowledgeTrusted = true }));
            try
            {
                var res = await cm.RunAsync("What is 2 + 3? Use the add tool.", tk);
                var toolOut = ToolMessage(cReqs[1]);
                Console.WriteLine($"codemode: answer=\"{res.Text}\" replOutput={toolOut.Trim()}");
                Check(res.Text.Contains("5"), "codemode answer");
                Check(toolOut.Trim() == "5", "REPL printed 5 via ops.add");
                Check(cReqs[0].Contains(HostPrompt), "host system prompt kept");
                Check(cReqs[0].Contains("REPL") && !cReqs[0].Contains("\"name\":\"add\""), "model sees REPL, not add directly");
            }
            finally { cm.Close(); }
        }

        Console.WriteLine("ok");
        return 0;
    }

    private static LlmClient.Options Opts(string baseUrl) => new()
    {
        BaseUrl = baseUrl,
        Style = "openai",
        Model = "mock",
        ApiKey = "YOUR_KEY_HERE", // a local BaseUrl needs an explicit key
    };

    /// <summary>Concatenated content of every role=tool message in a request body.</summary>
    private static string ToolMessage(string body)
    {
        var sb = new StringBuilder();
        foreach (var m in JsonDocument.Parse(body).RootElement.GetProperty("messages").EnumerateArray())
            if (m.GetProperty("role").GetString() == "tool") sb.Append(m.GetProperty("content").ToString());
        return sb.ToString();
    }

    private static string ToolCall(string id, string name, string args) =>
        JsonSerializer.Serialize(new
        {
            choices = new[] { new { finish_reason = "tool_calls", message = new { role = "assistant", content = (string?)null,
                tool_calls = new[] { new { id, type = "function", function = new { name, arguments = args } } } } } },
            usage = new { prompt_tokens = 1, completion_tokens = 1, total_tokens = 2 },
        });

    private static string Text(string t) =>
        JsonSerializer.Serialize(new
        {
            choices = new[] { new { finish_reason = "stop", message = new { role = "assistant", content = t } } },
            usage = new { prompt_tokens = 1, completion_tokens = 1, total_tokens = 2 },
        });

    /// <summary>A loopback OpenAI-compatible server: reply(n) is the n-th (1-based) response body.</summary>
    private sealed class OpenAiStub : IDisposable
    {
        private readonly HttpListener _listener = new();
        public string BaseUrl { get; }

        public OpenAiStub(List<string> requests, Func<int, string> reply)
        {
            var probe = new System.Net.Sockets.TcpListener(IPAddress.Loopback, 0);
            probe.Start();
            var port = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
            BaseUrl = $"http://127.0.0.1:{port}";
            _listener.Prefixes.Add(BaseUrl + "/");
            _listener.Start();
            _ = Task.Run(async () =>
            {
                while (_listener.IsListening)
                {
                    HttpListenerContext ctx;
                    try { ctx = await _listener.GetContextAsync(); } catch { break; }
                    using var reader = new StreamReader(ctx.Request.InputStream);
                    var body = await reader.ReadToEndAsync();
                    int n;
                    lock (requests) { requests.Add(body); n = requests.Count; }
                    var bytes = Encoding.UTF8.GetBytes(reply(n));
                    ctx.Response.ContentType = "application/json";
                    ctx.Response.ContentLength64 = bytes.Length;
                    await ctx.Response.OutputStream.WriteAsync(bytes);
                    ctx.Response.Close();
                }
            });
        }

        public void Dispose()
        {
            try { _listener.Stop(); _listener.Close(); } catch { }
        }
    }
}

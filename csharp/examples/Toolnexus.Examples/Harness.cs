using System.Net;
using System.Text;
using System.Text.Json;
using Toolnexus.Harness;

namespace Toolnexus.Examples;

/// <summary>
/// The two opt-in harness styles (SPEC 8D), hermetic: a loopback stub plays an OpenAI-compatible model, so no key
/// or network is needed. Codemode needs <c>node</c> on PATH.
/// <para><c>dotnet run --project examples/Toolnexus.Examples -- harness</c></para>
/// </summary>
internal static class Harness
{
    public static async Task<int> Run()
    {
        var ok = true;

        // 1) Freehand: bash + history. The model runs "echo hi", then answers.
        var fReqs = new List<string>();
        using (var stub = new OpenAiStub(fReqs, n => n == 1
            ? ToolCall("c1", "bash", """{"command":"echo hi"}""")
            : Text("The shell said hi.")))
        {
            var fh = await FreehandClient.CreateAsync(new FreehandClient.Options
            {
                Client = Opts(stub.BaseUrl),
                AcknowledgeTrusted = true,
            });
            var res = await fh.RunAsync("Run echo hi and tell me what it printed.");
            var toolSeen = fReqs.Count > 1 && ToolMessage(fReqs[1]).Contains("hi");
            Console.WriteLine($"freehand: answer=\"{res.Text}\" toolResultHasHi={toolSeen}");
            ok &= res.Text.Contains("hi") && toolSeen;
        }

        // 2) Codemode: REPL + Poll over a toolkit with one native tool.
        var cReqs = new List<string>();
        using (var stub = new OpenAiStub(cReqs, n => n == 1
            ? ToolCall("c1", "REPL", """{"code":"log(await tools.add({a:2,b:3}))"}""")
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
            var cm = await CodeModeClient.CreateAsync(new CodeModeClient.Options
            {
                Client = Opts(stub.BaseUrl),
                Tools = tk,
                AcknowledgeTrusted = true,
            });
            var res = await cm.RunAsync("What is 2 + 3? Use the add tool.");
            var toolSeen = cReqs.Count > 1 && ToolMessage(cReqs[1]).Contains("5");
            Console.WriteLine($"codemode: answer=\"{res.Text}\" replResultHas5={toolSeen}");
            ok &= res.Text.Contains("5") && toolSeen;
        }

        return ok ? 0 : 1;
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

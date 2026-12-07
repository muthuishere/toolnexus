// Spike: three opt-in harness styles on the PUBLIC toolnexus C# API only.
//   dotnet run -- freehand | codemode | verify
using System.Diagnostics;
using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Toolnexus;

static class P
{
    delegate Dictionary<string, object?> Step(JsonNode? req);

    static Dictionary<string, object?> Call(string id, string name, object args) => new()
    {
        ["role"] = "assistant", ["content"] = null,
        ["tool_calls"] = new object[] { new Dictionary<string, object?> {
            ["id"] = id, ["type"] = "function",
            ["function"] = new Dictionary<string, object?> { ["name"] = name, ["arguments"] = JsonSerializer.Serialize(args) } } },
    };
    static Dictionary<string, object?> Say(string t) => new() { ["role"] = "assistant", ["content"] = t };

    // Scripted OpenAI-shaped mock LLM on a local HTTP port. sizes records request body bytes per call.
    static (HttpListener, string) Mock(Step[] steps, List<int>? sizes)
    {
        var l = new HttpListener();
        int port;
        { var t = new System.Net.Sockets.TcpListener(IPAddress.Loopback, 0); t.Start(); port = ((IPEndPoint)t.LocalEndpoint).Port; t.Stop(); }
        var url = $"http://127.0.0.1:{port}/";
        l.Prefixes.Add(url);
        l.Start();
        int i = 0;
        _ = Task.Run(async () =>
        {
            while (l.IsListening)
            {
                HttpListenerContext c;
                try { c = await l.GetContextAsync(); } catch { return; }
                byte[] body;
                using (var ms = new MemoryStream()) { await c.Request.InputStream.CopyToAsync(ms); body = ms.ToArray(); }
                int n;
                lock (l) { n = i++; sizes?.Add(body.Length); }
                if (n >= steps.Length) n = steps.Length - 1;
                JsonNode? req = null;
                try { req = JsonNode.Parse(body); } catch { }
                var msg = steps[n](req);
                var fin = msg.ContainsKey("tool_calls") ? "tool_calls" : "stop";
                var resp = new Dictionary<string, object?>
                {
                    ["choices"] = new object[] { new Dictionary<string, object?> { ["message"] = msg, ["finish_reason"] = fin } },
                    ["usage"] = new Dictionary<string, object?> { ["prompt_tokens"] = body.Length / 4, ["completion_tokens"] = 10, ["total_tokens"] = body.Length / 4 + 10 },
                };
                var rb = JsonSerializer.SerializeToUtf8Bytes(resp);
                c.Response.ContentType = "application/json";
                c.Response.ContentLength64 = rb.Length;
                await c.Response.OutputStream.WriteAsync(rb);
                c.Response.Close();
            }
        });
        return (l, url);
    }

    static LlmClient Client(string url, LlmClient.Options o)
    {
        o.BaseUrl = url; o.Style = "openai"; o.Model = "mock"; o.ApiKey = "YOUR_KEY_HERE";
        return LlmClient.Create(o);
    }

    static async Task<Toolkit> NewTk(params ITool[] tools)
    {
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false });
        return tk.Register(tools);
    }

    static Dictionary<string, object?> Schema(Dictionary<string, object?> props) => new() { ["type"] = "object", ["properties"] = props };
    static Dictionary<string, object?> Typ(string t) => new() { ["type"] = t };

    static async Task Main(string[] a)
    {
        switch (a[0])
        {
            case "freehand": await Freehand(); break;
            case "codemode": await Codemode(); break;
            case "verify": await Verify(); break;
        }
    }

    // spike 1: FreeHand = one bash tool + model-triggered history prune.
    static async Task Freehand()
    {
        var big = string.Concat(Enumerable.Repeat("noisy-build-log-line\n", 400));
        async Task<(List<int>, LlmClient.RunResult)> Run(bool prune)
        {
            var steps = new List<Step> {
                _ => Call("c1", "bash", new { command = "make build" }),
                _ => Call("c2", "bash", new { command = "make test" }),
            };
            if (prune) steps.Add(_ => Call("c3", "history", new { prune = true }));
            steps.Add(_ => Call("c4", "bash", new { command = "echo ok" }));
            steps.Add(_ => Say("done"));
            var sizes = new List<int>();
            var (srv, url) = Mock(steps.ToArray(), sizes);
            try
            {
                bool pruned = false;
                var bash = NativeTool.Of("bash", "Run a shell command.", Schema(new() { ["command"] = Typ("string") }), _ => big);
                var hist = NativeTool.Of("history", "Prune stale tool output from your own context.", Schema(new() { ["prune"] = Typ("boolean") }), _ => { pruned = true; return "pruned"; });
                var tools = new List<ITool> { bash };
                if (prune) tools.Add(hist);
                var c = Client(url, new LlmClient.Options
                {
                    SystemPrompt = "You have a shell. Context is yours to manage.", MaxTurns = 10,
                    Hooks = new LlmClient.Hooks
                    {
                        BeforeLLM = ev =>
                        {
                            if (!pruned) return null;
                            var o = new List<object?>();
                            for (int i = 0; i < ev.Messages.Count; i++)
                            {
                                if (ev.Messages[i] is IDictionary<string, object?> mm && Equals(Role(mm), "tool") && i < ev.Messages.Count - 2)
                                {
                                    var cp = new Dictionary<string, object?>(mm) { ["content"] = "[pruned by model]" };
                                    o.Add(cp);
                                }
                                else o.Add(ev.Messages[i]);
                            }
                            return new LlmClient.LLMOverride(Messages: o);
                        }
                    }
                });
                var res = await c.RunAsync("build and test", await NewTk(tools.ToArray()));
                return (sizes, res);
            }
            finally { srv.Stop(); }
        }
        var (a1, ra) = await Run(false);
        var (b1, rb) = await Run(true);
        Console.WriteLine($"default  request bytes per turn: [{string.Join(" ", a1)}] status {ra.Status}");
        Console.WriteLine($"freehand request bytes per turn: [{string.Join(" ", b1)}] status {rb.Status}");
    }

    // spike 2: codemode = only REPL + Poll visible; node subprocess; tools.<name>(args) RPC.
    static async Task Codemode()
    {
        var events = new List<(int, string)>();
        var running = new List<Task>();
        var gate = new object();
        int next = 0;
        Toolkit? tk = null;
        const string prelude = @"const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});
const log=(...a)=>console.log(a.join(' '));";
        async Task<string> Work(string code)
        {
            var psi = new ProcessStartInfo("node") { RedirectStandardInput = true, RedirectStandardOutput = true, UseShellExecute = false };
            psi.ArgumentList.Add("-e");
            psi.ArgumentList.Add(prelude + "(async()=>{" + code + "\n})().then(()=>process.exit(0))");
            var p = Process.Start(psi)!;
            var o = new StringBuilder();
            string? line;
            while ((line = await p.StandardOutput.ReadLineAsync()) != null)
            {
                if (line.StartsWith("@@"))
                {
                    var rpc = JsonNode.Parse(line[2..])!;
                    var args = JsonSerializer.Deserialize<Dictionary<string, object?>>(rpc["args"]?.ToJsonString() ?? "{}")!;
                    string txt;
                    try { txt = (await tk!.ExecuteAsync(rpc["name"]!.GetValue<string>(), Norm(args))).Output; }
                    catch (Exception e) { txt = "error: " + e.Message; }
                    await p.StandardInput.WriteLineAsync(JsonSerializer.Serialize(new Dictionary<string, object?> { ["id"] = rpc["id"]!.GetValue<int>(), ["result"] = txt }));
                    await p.StandardInput.FlushAsync();
                    continue;
                }
                o.Append(line).Append('\n');
            }
            await p.WaitForExitAsync();
            return o.ToString();
        }
        var repl = NativeTool.OfAsync("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
            Schema(new() { ["code"] = Typ("string"), ["detach"] = Typ("boolean") }),
            async (args, _) =>
            {
                int sid; lock (gate) sid = ++next;
                var code = args["code"]?.ToString() ?? "";
                if (args.TryGetValue("detach", out var d) && (d is true || (d is JsonElement je && je.ValueKind == JsonValueKind.True)))
                {
                    var t = Task.Run(async () => { var o = await Work(code); lock (gate) events.Add((sid, o)); });
                    lock (gate) running.Add(t);
                    return $"script {sid} detached";
                }
                return await Work(code);
            });
        var poll = NativeTool.OfAsync("Poll", "Wait for detached scripts; returns their output.", Schema(new()),
            async (_, _) =>
            {
                Task[] ts; lock (gate) ts = running.ToArray();
                await Task.WhenAll(ts);
                lock (gate)
                {
                    var s = string.Join("\n", events.Select(e => $"script {e.Item1}: {e.Item2.Trim()}"));
                    events.Clear();
                    return s;
                }
            });
        var add = NativeTool.Of("add", "add two numbers", Schema(new() { ["a"] = Typ("number"), ["b"] = Typ("number") }),
            args => (Convert.ToDouble(Num(args["a"])) + Convert.ToDouble(Num(args["b"]))).ToString(System.Globalization.CultureInfo.InvariantCulture));
        tk = await NewTk(repl, poll, add);
        var js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";
        var (srv, url) = Mock(new Step[] {
            _ => Call("c1", "REPL", new { code = js }),
            _ => Call("c2", "REPL", new { code = js, detach = true }),
            _ => Call("c3", "Poll", new { }),
            _ => Say("done"),
        }, null);
        var seenTools = new SortedSet<string>();
        var c = Client(url, new LlmClient.Options
        {
            MaxTurns = 8,
            Hooks = new LlmClient.Hooks
            {
                BeforeLLM = ev =>
                {
                    var keep = ev.Tools.Where(t => !JsonSerializer.Serialize(t).Contains("\"name\":\"add\"")).ToList();
                    foreach (var t in keep) seenTools.Add(JsonSerializer.Serialize(t).Split("\"name\":\"")[1].Split('"')[0]);
                    return new LlmClient.LLMOverride(Messages: ev.Messages, Tools: keep);
                }
            }
        });
        var res = await c.RunAsync("add things", tk);
        foreach (var m in res.Messages)
            if (m is IDictionary<string, object?> mm && Equals(Role(mm), "tool"))
                Console.WriteLine("tool result: " + mm["content"]?.ToString()?.Trim());
        Console.WriteLine("tools visible to model: " + string.Join(",", seenTools));
        Console.WriteLine($"status {res.Status} turns {res.Turns}");
        srv.Stop();
    }

    static object? Role(IDictionary<string, object?> m) => m.TryGetValue("role", out var r) ? r : null;
    static object? Num(object? o) => o is JsonElement j ? j.GetDouble() : o;
    static IDictionary<string, object?> Norm(Dictionary<string, object?> d)
    {
        var r = new Dictionary<string, object?>();
        foreach (var (k, v) in d) r[k] = v is JsonElement j && j.ValueKind == JsonValueKind.Number ? j.GetDouble() : v;
        return r;
    }

    // spike 3: verify-retry via AfterRound; resume via AskAsync(id).
    static async Task Verify()
    {
        int fails = 2, retries = 0;
        var (srv, url) = Mock(new Step[] { _ => Say("first attempt"), _ => Say("second attempt"), _ => Say("third attempt") }, null);
        var c = Client(url, new LlmClient.Options
        {
            MaxTurns = 10,
            Hooks = new LlmClient.Hooks
            {
                AfterRound = ev =>
                {
                    if (!ev.Final || fails == 0 || retries >= 3) return null;
                    fails--; retries++;
                    return LlmClient.RoundInjection.Of($"verify failed (#{retries}): tests red, fix and finish");
                }
            }
        });
        var res = await c.RunAsync("do it", await NewTk());
        Console.WriteLine($"verify-retry: status {res.Status} turns {res.Turns} retries {retries} text {res.Text}");
        srv.Stop();

        var loop = new List<Step>();
        for (int i = 0; i < 6; i++) { var id = "t" + i; loop.Add(_ => Call(id, "noop", new { })); }
        loop.Add(_ => Say("finished"));
        var (srv2, url2) = Mock(loop.ToArray(), null);
        var noop = NativeTool.Of("noop", "noop", Schema(new()), _ => "ok");
        var c2 = Client(url2, new LlmClient.Options { MaxTurns = 3 });
        var tk = await NewTk(noop);
        var r1 = await c2.AskAsync("long job", tk, "job-1");
        Console.WriteLine($"resume run1: status {r1.Status} limit {r1.Limit} turns {r1.Turns}");
        var stored = await c2.ConversationStore().GetAsync("job-1") ?? new();
        var arr = JsonNode.Parse(JsonSerializer.Serialize(stored))!.AsArray();
        var ids = new HashSet<string>();
        foreach (var m in arr) if (m?["role"]?.GetValue<string>() == "tool") ids.Add(m["tool_call_id"]?.ToString() ?? "");
        int dangling = 0;
        foreach (var m in arr) if (m?["tool_calls"] is JsonArray tcs) foreach (var t in tcs) if (!ids.Contains(t?["id"]?.ToString() ?? "")) dangling++;
        Console.WriteLine($"stored msgs {stored.Count} dangling tool calls {dangling}");
        for (int i = 2; i <= 3; i++)
        {
            try { var r = await c2.AskAsync("continue", tk, "job-1"); Console.WriteLine($"resume run {i}: status {r.Status} turns {r.Turns} text {r.Text}"); }
            catch (Exception e) { Console.WriteLine($"resume run {i}: ERROR {e.Message}"); }
        }
        srv2.Stop();
    }
}

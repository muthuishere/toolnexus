using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Toolnexus.Harness;

/// <summary>
/// OPT-IN client style: the model sees only <c>REPL</c> and <c>Poll</c>. Inside REPL every tool of the wrapped
/// toolkit is <c>tools.&lt;name&gt;(args)</c>, an RPC (stdio JSON lines, <c>@@</c> prefix) to the toolkit's
/// <c>ExecuteAsync</c>. Built only on the public Toolnexus API; core is untouched. Inner calls deliberately skip
/// BeforeTool/AfterTool hooks and permission gating: only the outer REPL call passes them.
/// </summary>
[Obsolete("Use CodemodeHarness with LlmClient.WithHarness: it runs over a long-lived node/bun session (protocol v1) with inner hooks. Kept for one release.")]
public sealed class CodeModeClient
{
    public const string PromptPrefix = "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: ";

    private const string Prelude = """
        const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
        rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
        const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
        const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));
        """;

    public sealed class Options
    {
        /// <summary>The underlying client options. SystemPrompt is set by the style.</summary>
        public LlmClient.Options Client { get; set; } = new();
        /// <summary>The real toolkit exposed inside the REPL (MCP, skills, builtins...).</summary>
        public Toolkit Tools { get; set; } = null!;
        /// <summary>The JS runtime binary, default <c>node</c>.</summary>
        public string Node { get; set; } = "";
        /// <summary>Caps one script, default 120s.</summary>
        public TimeSpan ScriptTimeout { get; set; }
        /// <summary>Silences the one-time trusted-mode warning.</summary>
        public bool AcknowledgeTrusted { get; set; }
    }

    private static int _warned;
    internal static void ResetWarningForTests() => Interlocked.Exchange(ref _warned, 0);

    private readonly LlmClient _client;
    /// <summary>The toolkit the model sees: exactly <c>REPL</c> and <c>Poll</c>.</summary>
    public Toolkit Front { get; }

    private CodeModeClient(LlmClient c, Toolkit front) { _client = c; Front = front; }

    public static async Task<CodeModeClient> CreateAsync(Options o)
    {
        if (!o.AcknowledgeTrusted && Interlocked.Exchange(ref _warned, 1) == 0)
            Console.Error.WriteLine("toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating; only the outer REPL call does. Set AcknowledgeTrusted to silence.");
        var node = string.IsNullOrEmpty(o.Node) ? "node" : o.Node;
        if (LookPath(node) == null)
            throw new InvalidOperationException($"codemode: runtime \"{node}\" not found");
        var limit = o.ScriptTimeout == TimeSpan.Zero ? TimeSpan.FromSeconds(120) : o.ScriptTimeout;
        var gate = new object();
        var events = new List<(int Id, string Out)>();
        var running = new List<Task>();
        var next = 0;

        async Task<string> RunScript(string code)
        {
            var psi = new ProcessStartInfo(node)
            {
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false,
            };
            psi.ArgumentList.Add("-e");
            psi.ArgumentList.Add(Prelude + "\n(async()=>{" + code + "\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})");
            Process p;
            try { p = Process.Start(psi)!; }
            catch (Exception e) { return "error: " + e.Message; }
            using (p)
            using (var cts = new CancellationTokenSource(limit))
            {
                var timedOut = 0;
                using var reg = cts.Token.Register(() =>
                {
                    Interlocked.Exchange(ref timedOut, 1);
                    try { p.Kill(entireProcessTree: true); } catch { }
                });
                var outp = new StringBuilder();
                var wlock = new SemaphoreSlim(1, 1);
                var rpcs = new List<Task>();
                async Task Answer(JsonNode rpc)
                {
                    string txt;
                    try
                    {
                        var args = JsonSerializer.Deserialize<Dictionary<string, object?>>(rpc["args"]?.ToJsonString() ?? "{}") ?? new();
                        txt = (await o.Tools.ExecuteAsync(rpc["name"]!.GetValue<string>(), args).ConfigureAwait(false)).Output;
                    }
                    catch (Exception e) { txt = "error: " + e.Message; }
                    var line = JsonSerializer.Serialize(new Dictionary<string, object?> { ["id"] = rpc["id"]!.GetValue<int>(), ["result"] = txt });
                    await wlock.WaitAsync().ConfigureAwait(false);
                    try { await p.StandardInput.WriteLineAsync(line).ConfigureAwait(false); await p.StandardInput.FlushAsync().ConfigureAwait(false); }
                    catch { /* child already gone */ }
                    finally { wlock.Release(); }
                }
                async Task Pump(StreamReader r, bool rpcAllowed)
                {
                    string? l;
                    while ((l = await r.ReadLineAsync().ConfigureAwait(false)) != null)
                    {
                        if (rpcAllowed && l.StartsWith("@@", StringComparison.Ordinal))
                        {
                            JsonNode? rpc = null;
                            try { rpc = JsonNode.Parse(l[2..]); } catch { }
                            if (rpc != null) { lock (rpcs) rpcs.Add(Task.Run(() => Answer(rpc))); continue; }
                        }
                        lock (outp) outp.Append(l).Append('\n');
                    }
                }
                await Task.WhenAll(Pump(p.StandardOutput, true), Pump(p.StandardError, false)).ConfigureAwait(false);
                await p.WaitForExitAsync().ConfigureAwait(false);
                Task[] pend; lock (rpcs) pend = rpcs.ToArray();
                await Task.WhenAll(pend).ConfigureAwait(false);
                string text; lock (outp) text = outp.ToString();
                if (Volatile.Read(ref timedOut) == 1) text += "error: script timed out\n";
                else if (p.ExitCode != 0 && text.Length == 0) text += "error: exit status " + p.ExitCode + "\n";
                return text.Trim();
            }
        }

        var front = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false }).ConfigureAwait(false);
        front.Register(
            NativeTool.OfAsync("REPL", "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
                Shared.Schema(new() { ["code"] = Shared.Typ("string"), ["detach"] = Shared.Typ("boolean") }, "code"),
                async (a, _) =>
                {
                    var code = a.TryGetValue("code", out var c) ? Shared.Str(c) : "<nil>";
                    if (a.TryGetValue("detach", out var d) && Shared.IsTrue(d))
                    {
                        int id; lock (gate) id = ++next;
                        var t = Task.Run(async () =>
                        {
                            var res = await RunScript(code).ConfigureAwait(false);
                            lock (gate) events.Add((id, res));
                        });
                        lock (gate) running.Add(t);
                        return $"script {id} detached; call Poll";
                    }
                    return await RunScript(code).ConfigureAwait(false);
                }),
            NativeTool.OfAsync("Poll", "Wait for detached scripts to finish and return their output.",
                new Dictionary<string, object?> { ["type"] = "object", ["properties"] = new Dictionary<string, object?>() },
                async (_, _) =>
                {
                    Task[] ts; lock (gate) ts = running.ToArray();
                    await Task.WhenAll(ts).ConfigureAwait(false);
                    lock (gate)
                    {
                        running.RemoveAll(t => t.IsCompleted);
                        if (events.Count == 0) return "(no pending events)";
                        var s = string.Join("\n", events.Select(e => $"script {e.Id}: {e.Out}"));
                        events.Clear();
                        return s;
                    }
                }));
        var names = string.Join(", ", o.Tools.Tools().Select(t => t.Name));
        var co = Shared.Clone(o.Client);
        co.SystemPrompt = PromptPrefix + names;
        return new CodeModeClient(LlmClient.Create(co), front);
    }

    public Task<LlmClient.RunResult> RunAsync(string prompt, CancellationToken cancellationToken = default)
        => _client.RunAsync(prompt, Front, null, cancellationToken);

    /// <summary>Resolves a runtime on PATH (or an explicit path), like Go's exec.LookPath.</summary>
    private static string? LookPath(string name)
    {
        if (name.Contains(Path.DirectorySeparatorChar) || name.Contains(Path.AltDirectorySeparatorChar))
            return File.Exists(name) ? name : null;
        var exts = OperatingSystem.IsWindows() ? new[] { ".exe", ".cmd", ".bat", "" } : new[] { "" };
        foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            foreach (var e in exts)
            {
                var f = Path.Combine(dir, name + e);
                if (File.Exists(f)) return f;
            }
        return null;
    }
}

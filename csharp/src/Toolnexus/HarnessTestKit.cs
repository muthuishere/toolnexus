namespace Toolnexus;

/// <summary>Thrown by <see cref="HarnessTestKit"/> when an adapter breaks one of the three seam properties.</summary>
public sealed class HarnessTestException : Exception
{
    public HarnessTestException(string message) : base(message) { }
}

/// <summary>
/// The reusable conformance kit for <see cref="IHarness"/> adapters (SPEC §8D.1). An adapter's own test calls
/// <see cref="RunAsync"/> with a factory; it passes only when the three seam properties hold: hooks chain
/// without overwriting the host's, cancellation reaches the harness's tools, and Close is idempotent. The kit is
/// framework-neutral: it throws <see cref="HarnessTestException"/> instead of calling a test framework.
/// </summary>
public static class HarnessTestKit
{
    /// <summary>Describes the adapter under test.</summary>
    public sealed class Case
    {
        /// <summary>Builds a fresh harness (called once per property).</summary>
        public Func<IHarness> New { get; set; } = null!;

        /// <summary>Names one of the harness's tools that blocks until its token is cancelled (or for a long time).
        /// Null or empty skips the cancellation property.</summary>
        public string? CancelTool { get; set; }

        /// <summary>The arguments for <see cref="CancelTool"/>.</summary>
        public Dictionary<string, object?>? CancelArgs { get; set; }
    }

    /// <summary>A fake model that asks for one tool (once, when named) and then answers "done"; it keeps every system message.</summary>
    private sealed class FakeModel
    {
        private readonly object _gate = new();
        private readonly string? _tool;
        private readonly Dictionary<string, object?>? _args;
        private int _called;
        public readonly List<string> System = new();

        public FakeModel(string? tool, Dictionary<string, object?>? args) { _tool = tool; _args = args; }

        public InProcess.Response Generate(InProcess.Request req)
        {
            lock (_gate)
            {
                foreach (var m in req.Messages)
                    if (m is global::System.Text.Json.JsonElement je && je.ValueKind == global::System.Text.Json.JsonValueKind.Object
                        && je.TryGetProperty("role", out var rp) && rp.GetString() == "system")
                    {
                        System.Add(je.TryGetProperty("content", out var cp) && cp.ValueKind == global::System.Text.Json.JsonValueKind.String ? cp.GetString() ?? "" : "");
                        break;
                    }
                _called++;
                if (!string.IsNullOrEmpty(_tool) && _called == 1)
                    return InProcess.Response.FromToolCalls(new InProcess.ToolCall { Id = "call_1", Name = _tool!, Arguments = _args ?? new Dictionary<string, object?>() });
                return InProcess.Response.FromContent("done");
            }
        }
    }

    /// <summary>Executes the kit against <paramref name="c"/>; throws <see cref="HarnessTestException"/> on the first failed property.</summary>
    public static async Task RunAsync(Case c)
    {
        await HooksChain(c).ConfigureAwait(false);
        await CancellationReachesTools(c).ConfigureAwait(false);
        CloseIsIdempotent(c);
    }

    private static async Task HooksChain(Case c)
    {
        var h = c.New();
        try
        {
            var model = new FakeModel("host_echo", new Dictionary<string, object?>());
            var events = new List<string>();
            var host = new LlmClient.Hooks
            {
                BeforeLLM = _ => { lock (events) events.Add("host.beforeLLM"); return null; },
                BeforeTool = ev => { lock (events) events.Add("host.beforeTool:" + ev.Name); return null; },
                AfterTool = ev => { lock (events) events.Add("host.afterTool:" + ev.Name); return null; },
            };
            var client = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = model.Generate, SystemPrompt = "HOST-PROMPT", Hooks = host, Harness = h });
            var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false }).ConfigureAwait(false);
            tk.Register(NativeTool.Of("host_echo", "echo", null, _ => "echoed"));
            var res = await client.RunAsync("go", tk).ConfigureAwait(false);
            if (res.Status != "done") throw new HarnessTestException($"hooks chain: run status \"{res.Status}\"");
            string got; lock (events) got = string.Join(",", events);
            foreach (var want in new[] { "host.beforeLLM", "host.beforeTool:host_echo", "host.afterTool:host_echo" })
                if (!got.Contains(want, StringComparison.Ordinal))
                    throw new HarnessTestException($"host hook \"{want}\" was dropped; saw {got}");
            if (model.System.Count == 0 || !model.System[0].Contains("HOST-PROMPT", StringComparison.Ordinal))
                throw new HarnessTestException("host system prompt was overwritten: [" + string.Join("|", model.System) + "]");
        }
        finally { h.Close(); }
    }

    private static async Task CancellationReachesTools(Case c)
    {
        if (string.IsNullOrEmpty(c.CancelTool)) return;
        var h = c.New();
        try
        {
            var model = new FakeModel(c.CancelTool, c.CancelArgs);
            var client = InProcess.CreateClient(new InProcess.Options { Model = "m", Generate = model.Generate, Harness = h });
            using var cts = new CancellationTokenSource();
            cts.CancelAfter(400);
            var run = Task.Run(async () =>
            {
                try { await client.RunAsync("go", null, null, cts.Token).ConfigureAwait(false); }
                catch (OperationCanceledException) { }
            });
            var done = await Task.WhenAny(run, Task.Delay(TimeSpan.FromSeconds(10))).ConfigureAwait(false);
            if (done != run) throw new HarnessTestException("cancelling the turn did not stop the harness tool");
        }
        finally { h.Close(); }
    }

    private static void CloseIsIdempotent(Case c)
    {
        var h = c.New();
        for (var i = 0; i < 3; i++)
        {
            try { h.Close(); }
            catch (Exception e) { throw new HarnessTestException($"Close #{i + 1}: {e.Message}"); }
        }
    }
}

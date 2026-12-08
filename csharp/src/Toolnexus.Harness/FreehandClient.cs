using System.Diagnostics;
using System.Text;

namespace Toolnexus.Harness;

/// <summary>
/// OPT-IN client style modelled on Microsoft's FreeHand: a tiny prompt, one shell tool (<c>bash</c>) and a
/// <c>history</c> tool that lets the model prune its own history. Built only on the public Toolnexus API;
/// core is untouched. There is no compaction and no stop-recovery: the model manages its own context.
/// </summary>
[Obsolete("Use FreehandHarness with LlmClient.WithHarness: it runs over the host's own client, toolkit, hooks and prompt. Kept for one release.")]
public sealed class FreehandClient
{
    /// <summary>Describes only how the runtime works.</summary>
    public const string Prompt = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly.";

    public const string PrunedStub = "[pruned by model]";

    public sealed class Options
    {
        /// <summary>The underlying client options (model, base URL, key...). SystemPrompt and Hooks are set by the style.</summary>
        public LlmClient.Options Client { get; set; } = new();
        /// <summary>The interpreter, default <c>bash -lc</c>.</summary>
        public IReadOnlyList<string>? Shell { get; set; }
        /// <summary>Working directory for commands.</summary>
        public string? Dir { get; set; }
        /// <summary>Silences the one-time trusted-mode warning.</summary>
        public bool AcknowledgeTrusted { get; set; }
    }

    private static int _warned;
    internal static void ResetWarningForTests() => Interlocked.Exchange(ref _warned, 0);

    private readonly LlmClient _client;
    /// <summary>The toolkit the model sees: exactly <c>bash</c> and <c>history</c>.</summary>
    public Toolkit Toolkit { get; }

    private FreehandClient(LlmClient c, Toolkit tk) { _client = c; Toolkit = tk; }

    public static async Task<FreehandClient> CreateAsync(Options o)
    {
        if (!o.AcknowledgeTrusted && Interlocked.Exchange(ref _warned, 1) == 0)
            Console.Error.WriteLine("toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set AcknowledgeTrusted to silence.");
        var shell = o.Shell is { Count: > 0 } ? o.Shell.ToArray() : new[] { "bash", "-lc" };
        var gate = new object();
        var pruned = false;
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false }).ConfigureAwait(false);
        tk.Register(
            NativeTool.OfAsync("bash", "Run a shell command; returns combined stdout/stderr.",
                Shared.Schema(new() { ["command"] = Shared.Typ("string"), ["timeout_seconds"] = Shared.Typ("number") }, "command"),
                async (a, _) =>
                {
                    var secs = 120.0;
                    if (a.TryGetValue("timeout_seconds", out var t) && Shared.Number(t) is { } v && v > 0) secs = v;
                    return await RunShell(shell, o.Dir, a.TryGetValue("command", out var c) ? Shared.Str(c) : "<nil>", secs).ConfigureAwait(false);
                }),
            NativeTool.Of("history", "Prune stale tool output from your own context (prune=true).",
                new Dictionary<string, object?> { ["type"] = "object", ["properties"] = new Dictionary<string, object?> { ["prune"] = Shared.Typ("boolean") } },
                _ =>
                {
                    lock (gate) pruned = true;
                    return "ok: older tool output will be stubbed";
                }));
        var co = Shared.Clone(o.Client);
        co.SystemPrompt = Prompt;
        co.Hooks = new LlmClient.Hooks
        {
            BeforeLLM = ev =>
            {
                lock (gate)
                {
                    if (!pruned) return null;
                    var outp = new List<object?>(ev.Messages.Count);
                    for (var i = 0; i < ev.Messages.Count; i++)
                    {
                        if (ev.Messages[i] is IDictionary<string, object?> mm && Equals(mm.TryGetValue("role", out var r) ? r : null, "tool") && i < ev.Messages.Count - 2)
                            outp.Add(new Dictionary<string, object?>(mm) { ["content"] = PrunedStub });
                        else outp.Add(ev.Messages[i]);
                    }
                    return new LlmClient.LLMOverride(Messages: outp);
                }
            },
        };
        return new FreehandClient(LlmClient.Create(co), tk);
    }

    public Task<LlmClient.RunResult> RunAsync(string prompt, CancellationToken cancellationToken = default)
        => _client.RunAsync(prompt, Toolkit, null, cancellationToken);

    private static async Task<object?> RunShell(string[] shell, string? dir, string command, double secs)
    {
        var psi = new ProcessStartInfo(shell[0])
        {
            RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = true, UseShellExecute = false,
        };
        foreach (var s in shell.Skip(1)) psi.ArgumentList.Add(s);
        psi.ArgumentList.Add(command);
        if (!string.IsNullOrEmpty(dir)) psi.WorkingDirectory = dir;
        Process p;
        try { p = Process.Start(psi)!; }
        catch (Exception e) { return "\n[exit: " + e.Message + "]"; }
        using (p)
        {
            p.StandardInput.Close();
            var sb = new StringBuilder();
            async Task Pump(StreamReader r)
            {
                var buf = new char[4096];
                int n;
                while ((n = await r.ReadAsync(buf, 0, buf.Length).ConfigureAwait(false)) > 0) lock (sb) sb.Append(buf, 0, n);
            }
            var pumps = Task.WhenAll(Pump(p.StandardOutput), Pump(p.StandardError));
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(secs));
            var timedOut = false;
            try { await p.WaitForExitAsync(cts.Token).ConfigureAwait(false); }
            catch (OperationCanceledException)
            {
                timedOut = true;
                try { p.Kill(entireProcessTree: true); } catch { }
                await p.WaitForExitAsync().ConfigureAwait(false);
            }
            await Task.WhenAny(pumps, Task.Delay(2000)).ConfigureAwait(false);
            string text; lock (sb) text = sb.ToString();
            if (timedOut) return text + "\n[exit: signal: killed]";
            if (p.ExitCode != 0) return text + "\n[exit: exit status " + p.ExitCode + "]";
            return text;
        }
    }
}

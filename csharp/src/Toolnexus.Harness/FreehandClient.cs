namespace Toolnexus.Harness;

/// <summary>
/// The 0.31 stand-alone freehand client, rebuilt over <see cref="FreehandHarness"/>: it is now a plain host client with the
/// freehand adapter layered on (history tool on, pruning applied on the next call). It keeps its old entry points for one release.
/// </summary>
[Obsolete("Use FreehandHarness with LlmClient.WithHarness: it runs over the host's own client, toolkit, hooks and prompt. Kept for one release.")]
public sealed class FreehandClient
{
    /// <summary>The system prompt of the history-enabled freehand surface.</summary>
    public const string Prompt = FreehandHarness.SystemPromptWithHistory;

    public sealed class Options
    {
        public LlmClient.Options Client { get; set; } = new();
        public IReadOnlyList<string>? Shell { get; set; }
        public string? Dir { get; set; }
        public bool AcknowledgeTrusted { get; set; }
    }

    internal static void ResetWarningForTests() => FreehandHarness.ResetWarningForTests();

    private readonly LlmClient _client;
    private readonly FreehandHarness _harness;
    public Toolkit Toolkit { get; }

    private FreehandClient(LlmClient c, FreehandHarness h, Toolkit tk) { _client = c; _harness = h; Toolkit = tk; }

    public static async Task<FreehandClient> CreateAsync(Options o)
    {
        var ho = new FreehandHarness.Options
        {
            Shell = o.Shell,
            Dir = o.Dir,
            AcknowledgeTrusted = o.AcknowledgeTrusted,
            PruneEveryTurns = 1,    // the old prune took effect on the next call
            KeepHistoryTool = true, // the old client offered history
        };
        var h = new FreehandHarness(ho);
        var tk = await Toolkit.CreateAsync(new Toolkit.Options { Builtins = false }).ConfigureAwait(false);
        return new FreehandClient(LlmClient.Create(o.Client).WithHarness(h), h, tk);
    }

    public Task<LlmClient.RunResult> RunAsync(string prompt, CancellationToken cancellationToken = default)
        => _client.RunAsync(prompt, Toolkit, null, cancellationToken);

    /// <summary>Stops the bridge and removes the run's private state directory.</summary>
    public void Close() => _harness.Close();
}

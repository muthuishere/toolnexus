namespace Toolnexus.Harness;

/// <summary>A harness-owned tool: source "custom", with optional hints so a host permission gate keyed on the
/// name (and on a replaced builtin's hints) keeps working.</summary>
internal sealed class CustomTool : ITool
{
    private readonly Func<IDictionary<string, object?>, ToolContext?, Task<ToolResult>> _fn;

    public CustomTool(string name, string description, IDictionary<string, object?> schema, ToolHints? hints,
        Func<IDictionary<string, object?>, ToolContext?, Task<ToolResult>> fn)
    {
        Name = name;
        Description = description;
        InputSchema = schema;
        Hints = hints;
        _fn = fn;
    }

    public string Name { get; }
    public string Description { get; }
    public IDictionary<string, object?> InputSchema { get; }
    public string Source => "custom";
    public ToolHints? Hints { get; }

    public async Task<ToolResult> ExecuteAsync(IDictionary<string, object?> args, ToolContext? ctx = null)
    {
        try { return await _fn(args ?? new Dictionary<string, object?>(), ctx).ConfigureAwait(false); }
        catch (OperationCanceledException) { return ToolResult.Error("[cancelled]"); }
        catch (Exception e) { return ToolResult.Error((e.InnerException ?? e).Message); }
    }
}

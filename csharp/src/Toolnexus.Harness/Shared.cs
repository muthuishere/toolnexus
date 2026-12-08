using System.Text.Json;

namespace Toolnexus.Harness;

internal static class Shared
{
    /// <summary>Copies every public settable property of a client Options (Go copies the struct), so the
    /// caller's instance is never mutated by the style.</summary>
    internal static LlmClient.Options Clone(LlmClient.Options src)
    {
        var dst = new LlmClient.Options();
        foreach (var p in typeof(LlmClient.Options).GetProperties())
            if (p.CanRead && p.CanWrite) p.SetValue(dst, p.GetValue(src));
        return dst;
    }

    internal static Dictionary<string, object?> Schema(Dictionary<string, object?> props, params string[] required)
    {
        var s = new Dictionary<string, object?> { ["type"] = "object", ["properties"] = props };
        if (required.Length > 0) s["required"] = required.ToList<object?>();
        return s;
    }

    internal static Dictionary<string, object?> Typ(string t) => new() { ["type"] = t };

    internal static object? Get(IDictionary<string, object?> d, string key) => d.TryGetValue(key, out var v) ? v : null;

    internal static string Str(object? v) => v switch
    {
        null => "<nil>",
        JsonElement { ValueKind: JsonValueKind.String } je => je.GetString() ?? "",
        _ => v.ToString() ?? "",
    };

    internal static double? Number(object? v) => v switch
    {
        double d => d,
        int i => i,
        long l => l,
        float f => f,
        decimal m => (double)m,
        JsonElement { ValueKind: JsonValueKind.Number } je => je.GetDouble(),
        _ => null,
    };

    internal static bool IsTrue(object? v) => v switch
    {
        bool b => b,
        JsonElement { ValueKind: JsonValueKind.True } => true,
        _ => false,
    };
}

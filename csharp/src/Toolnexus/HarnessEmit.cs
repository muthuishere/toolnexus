using System.Text.Json;

namespace Toolnexus;

/// <summary>
/// Turns the messages a harness hands the client (SPEC §8D.1) into wire messages: §1B parts in a message's
/// <c>content</c> (or a <c>parts</c> list on a tool result) become the style's blocks. The Go client does the same for
/// every message; here it only runs when a harness is layered on, so a plain client never reaches it.
/// </summary>
internal static class HarnessEmit
{
    internal static List<object?> Messages(List<object?> messages, string? style, Func<IReadOnlyList<ContentPart>, bool, List<object?>> blocks)
    {
        if (!AnyParts(messages)) return messages;
        return ContentEmit.StyleOf(style) == "anthropic" ? Anthropic(messages, blocks) : OpenAI(messages, blocks);
    }

    private static string? S(object? v) => v switch
    {
        string s => s,
        JsonElement { ValueKind: JsonValueKind.String } je => je.GetString(),
        _ => null,
    };

    /// <summary>A list of §1B parts (ContentPart objects, or dictionaries of the part's JSON form), else null.</summary>
    internal static List<ContentPart>? PartsOf(object? v)
    {
        switch (v)
        {
            case IReadOnlyList<ContentPart> rl: return rl as List<ContentPart> ?? rl.ToList();
            case System.Collections.IList list when list.Count > 0:
                var outp = new List<ContentPart>(list.Count);
                foreach (var e in list)
                {
                    if (e is ContentPart cp) { outp.Add(cp); continue; }
                    if (e is not IDictionary<string, object?> m) return null;
                    var kind = S(m.Get("type"));
                    if (kind is not ("text" or "image" or "file" or "audio")) return null;
                    // a wire block of a provider ({"type":"image","source":...}) is not a §1B part: those carry mimeType
                    if (kind != "text" && S(m.Get("mimeType")) == null) return null;
                    outp.Add(new ContentPart { Type = kind, Text = S(m.Get("text")), MimeType = S(m.Get("mimeType")), Data = S(m.Get("data")), Url = S(m.Get("url")), Name = S(m.Get("name")) });
                }
                return outp;
        }
        return null;
    }

    private static bool AnyParts(List<object?> messages)
    {
        foreach (var raw in messages)
        {
            if (raw is not IDictionary<string, object?> m) continue;
            if (m.ContainsKey("parts")) return true;
            if (PartsOf(m.Get("content")) != null) return true;
            if (m.Get("content") is System.Collections.IList blocks)
                foreach (var b in blocks)
                    if (b is IDictionary<string, object?> bm && bm.ContainsKey("parts")) return true;
        }
        return false;
    }

    private static ContentPart Text(string s) => new() { Type = "text", Text = s };

    private static List<object?> OpenAI(List<object?> messages, Func<IReadOnlyList<ContentPart>, bool, List<object?>> blocks)
    {
        var outp = new List<object?>(messages.Count + 1);
        List<object?>? relocated = null; // pending synthetic-user blocks for the current tool run
        void Flush()
        {
            if (relocated is { Count: > 0 }) outp.Add(new Dictionary<string, object?> { ["role"] = "user", ["content"] = relocated });
            relocated = null;
        }
        foreach (var raw in messages)
        {
            if (raw is not IDictionary<string, object?> m)
            {
                Flush();
                outp.Add(raw);
                continue;
            }
            var role = S(m.Get("role"));
            if (role != "tool") Flush();
            var parts = PartsOf(m.Get("content"));
            if (role == "tool")
            {
                var msg = new Dictionary<string, object?>(m);
                msg.Remove("parts");
                msg.Remove("name"); // the label carrier, not a wire field
                var tparts = PartsOf(m.Get("parts")) ?? new List<ContentPart>();
                var text = tparts.Where(p => p.Type == "text").ToList();
                var other = tparts.Where(p => p.Type != "text").ToList();
                if (text.Count > 0)
                    msg["content"] = blocks(new[] { Text(S(m.Get("content")) ?? "") }.Concat(text).ToList(), false);
                outp.Add(msg);
                if (other.Count > 0)
                {
                    relocated ??= new List<object?>();
                    relocated.Add(new Dictionary<string, object?>
                    {
                        ["type"] = "text",
                        ["text"] = $"Output of tool {S(m.Get("name")) ?? ""} ({S(m.Get("tool_call_id")) ?? ""}):",
                    });
                    relocated.AddRange(blocks(other, false));
                }
            }
            else if (parts != null)
            {
                var msg = new Dictionary<string, object?>(m) { ["content"] = blocks(parts, true) };
                outp.Add(msg);
            }
            else outp.Add(raw);
        }
        Flush();
        return outp;
    }

    private static List<object?> Anthropic(List<object?> messages, Func<IReadOnlyList<ContentPart>, bool, List<object?>> blocks)
    {
        var outp = new List<object?>(messages.Count);
        foreach (var raw in messages)
        {
            if (raw is not IDictionary<string, object?> m) { outp.Add(raw); continue; }
            var parts = PartsOf(m.Get("content"));
            if (parts != null)
            {
                outp.Add(new Dictionary<string, object?>(m) { ["content"] = blocks(parts, true) });
                continue;
            }
            if (m.Get("content") is not System.Collections.IList inner) { outp.Add(raw); continue; }
            var changed = false;
            var newInner = new List<object?>(inner.Count);
            foreach (var b in inner)
            {
                if (b is not IDictionary<string, object?> bm) { newInner.Add(b); continue; }
                var tparts = PartsOf(bm.Get("parts"));
                if (tparts == null || tparts.Count == 0)
                {
                    if (bm.ContainsKey("parts"))
                    {
                        var nb0 = new Dictionary<string, object?>(bm);
                        nb0.Remove("parts");
                        nb0.Remove("name");
                        newInner.Add(nb0);
                        changed = true;
                        continue;
                    }
                    newInner.Add(b);
                    continue;
                }
                changed = true;
                var nb = new Dictionary<string, object?>(bm);
                nb.Remove("parts");
                nb.Remove("name"); // the relocation label carrier; anthropic emits natively
                var lead = new List<ContentPart>();
                if (S(bm.Get("content")) is { Length: > 0 } s) lead.Add(Text(s));
                nb["content"] = blocks(lead.Concat(tparts).ToList(), false);
                newInner.Add(nb);
            }
            if (!changed) { outp.Add(raw); continue; }
            outp.Add(new Dictionary<string, object?>(m) { ["content"] = newInner });
        }
        return outp;
    }
}

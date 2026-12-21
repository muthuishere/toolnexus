using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Toolnexus.Harness;

/// <summary>One part of a transcript item: text, or a stored attachment (a blob under the state directory), or a remote URL.</summary>
internal sealed class TPart
{
    public string Type = "";
    public string Text = "";
    public string MimeType = "";
    public string Name = "";
    public string Blob = "";
    public long Bytes;
    public string Url = "";
}

internal sealed class TCall
{
    public string Id = "";
    public string Name = "";
    public Dictionary<string, object?>? Args;
}

/// <summary>One item of transcript.json: user | assistant | tool | note.</summary>
internal sealed class TItem
{
    public string Id = "";
    public string Role = "";
    public List<TPart>? Parts;
    public List<TCall>? Calls;
    public string Call = "";
    public string Text = "";
}

internal sealed class StateMeta
{
    public int HostSeen;
    public int NextId;
    public int Calls;
    public long In;
    public long Cached;
    public long Out;
    public double Cost;
    public bool CostKnown = true;
}

internal readonly record struct CtxInfo(List<string> Skills, int Bridged, List<string> Servers)
{
    internal static CtxInfo Empty => new(new List<string>(), 0, new List<string>());
}

public sealed partial class FreehandHarness
{
    internal const string NoteRefused = "[harness] transcript.json was edited but could not be loaded ({0}); the previous transcript is used.";
    internal const string NoteRollback = "[harness] the provider rejected your edited transcript.json; restored the last accepted version.";

    /// <summary>The clock (the fixtures set it).</summary>
    internal static Func<DateTime> Now = () => DateTime.Now;

    // ---------------------------------------------------------------- the run state

    /// <summary>What the harness keeps for one run: the transcript, the meter totals and the bookkeeping that tells a model
    /// edit of transcript.json from the harness's own writes.</summary>
    internal sealed partial class RunState
    {
        internal readonly FreehandHarness A;
        internal readonly object Mu = new();
        internal string Dir = "";
        internal string Style = "openai";
        internal DateTime Start;
        internal List<TItem> Items = new();
        internal StateMeta Meta = new();
        internal bool Fresh;                 // attached by this run: the next sync applies the resume rule
        internal string Sha = "";            // SHA-256 of the transcript.json the harness last wrote or adopted
        internal int Size;
        internal string Refused = "";        // SHA-256 of a refused file, not reported twice
        internal IDictionary<string, object?>? Sys; // the leading system message of the last request (openai)
        internal MeterUsage? Pending;
        internal int BashTurn, BashK;
        internal CtxInfo Info = CtxInfo.Empty;
        internal List<TItem> LastSent = new(), LastAccepted = new(), Since = new();
        internal bool Accepted, EditInFlight, Dirty;

        internal RunState(FreehandHarness a) { A = a; }

        internal string TranscriptPath => Path.Combine(Dir, "transcript.json");
        internal string MetaPath => Path.Combine(Dir, "freehand.json");

        /// <summary>Loads what an earlier run of this state directory left (meter totals and transcript).</summary>
        internal void Load()
        {
            try
            {
                using var d = JsonDocument.Parse(File.ReadAllBytes(MetaPath));
                var r = d.RootElement;
                if (r.ValueKind == JsonValueKind.Object)
                {
                    var m = new StateMeta { CostKnown = false };
                    foreach (var p in r.EnumerateObject())
                    {
                        switch (p.Name.ToLowerInvariant())
                        {
                            case "hostseen": m.HostSeen = p.Value.GetInt32(); break;
                            case "nextid": m.NextId = p.Value.GetInt32(); break;
                            case "calls": m.Calls = p.Value.GetInt32(); break;
                            case "in": m.In = p.Value.GetInt64(); break;
                            case "cached": m.Cached = p.Value.GetInt64(); break;
                            case "out": m.Out = p.Value.GetInt64(); break;
                            case "cost": m.Cost = p.Value.GetDouble(); break;
                            case "costknown": m.CostKnown = p.Value.GetBoolean(); break;
                        }
                    }
                    Meta = m;
                }
            }
            catch { /* none, or unreadable: start the totals again */ }
            byte[] b;
            try { b = File.ReadAllBytes(TranscriptPath); }
            catch { return; }
            var (items, _, reason) = ParseTranscript(b);
            if (reason != "" || items == null) return;
            Items = items;
            Sha = Sha256Hex(b);
            Size = b.Length;
        }

        internal void Save()
        {
            var b = EncodeTranscript(Items);
            try
            {
                WriteAtomic(TranscriptPath, b);
                Sha = Sha256Hex(b);
                Size = b.Length;
            }
            catch { /* the next save tries again */ }
            try
            {
                var sb = new StringBuilder("{");
                sb.Append("\"hostSeen\":").Append(Meta.HostSeen).Append(",\"nextId\":").Append(Meta.NextId).Append(",\"calls\":").Append(Meta.Calls)
                  .Append(",\"in\":").Append(Meta.In).Append(",\"cached\":").Append(Meta.Cached).Append(",\"out\":").Append(Meta.Out)
                  .Append(",\"cost\":").Append(FreehandUtil.Number(Meta.Cost)).Append(",\"costKnown\":").Append(Meta.CostKnown ? "true" : "false").Append('}');
                WriteAtomic(MetaPath, Encoding.UTF8.GetBytes(sb.ToString()));
            }
            catch { /* best effort */ }
            Dirty = false;
        }

        internal void AppendItem(TItem it)
        {
            if (it.Id == "") { Meta.NextId++; it.Id = "i" + Meta.NextId; }
            Items.Add(it);
            if (Accepted) Since.Add(it);
            Dirty = true;
        }

        internal void Note(string text) => AppendItem(new TItem { Role = "note", Text = text });

        /// <summary>Folds the loop's working messages into the transcript (and the model's edits of the file), appends the pending
        /// meter note, and writes the file when anything changed.</summary>
        internal void Sync(List<object?> msgs, string when)
        {
            var adopt = CheckEdit(when);
            var before = Items.Count;
            var fresh = NewMessages(msgs);
            var (newItems, attached) = FromWire(fresh);
            if (Items.Count == 0 && adopt == null)
            {
                var block = ContextBlock(attached);
                if (block != "")
                {
                    Items.Add(new TItem { Id = "c0", Role = "user", Parts = new List<TPart> { new() { Type = "text", Text = block } } });
                    Dirty = true;
                }
            }
            foreach (var it in newItems) AppendItem(it);
            if (adopt != null)
            {
                var t = Items.Count - before;
                var msg = $"[harness] loaded your edited transcript.json ({adopt.ItemsBefore} -> {adopt.ItemsAfter} items";
                if (t > 0) msg += $"; the {t} items of the current turn were appended after them";
                Note(msg + ").");
            }
            if (Pending != null)
            {
                if (!A._o.NoMeter && Pending.Line != "") Note(Pending.Line);
                Pending = null;
            }
            if (Dirty) Save();
            if (adopt != null && A._o.OnTranscriptEdit != null) A._o.OnTranscriptEdit(adopt with { Turn = Meta.Calls });
        }

        /// <summary>The part of <paramref name="msgs"/> not yet folded in; see SPEC §8D "Host adoption" for the resume rules.</summary>
        private List<object?> NewMessages(List<object?> msgs)
        {
            List<object?> outp;
            if (Fresh && Items.Count > 0 && msgs.Count <= Meta.HostSeen)
            {
                Items = KeepContextBlock(Items);
                outp = msgs;
            }
            else if (Fresh && Items.Count > 0)
            {
                if (Meta.HostSeen > 0 && msgs.Count > Meta.HostSeen && !IsSystem(msgs[Meta.HostSeen])) outp = msgs.GetRange(Meta.HostSeen, msgs.Count - Meta.HostSeen);
                else outp = TrailingTurn(msgs);
            }
            else if (msgs.Count >= Meta.HostSeen) outp = msgs.GetRange(Meta.HostSeen, msgs.Count - Meta.HostSeen);
            else
            {
                Items = KeepContextBlock(Items);
                outp = msgs;
            }
            Fresh = false;
            Meta.HostSeen = msgs.Count;
            return outp;
        }

        /// <summary>Notices a model edit of transcript.json (the file's hash differs from the one this harness wrote): adopts it,
        /// or refuses it with a note. Returns the adopted edit, null otherwise.</summary>
        private TranscriptEdit? CheckEdit(string when)
        {
            byte[] b;
            try { b = File.ReadAllBytes(TranscriptPath); }
            catch { return null; }
            if (Sha == "") return null; // never written yet: the harness writes it
            var sum = Sha256Hex(b);
            if (sum == Sha || sum == Refused) return null;
            var ev = new TranscriptEdit(0, when, Items.Count, 0, Size, b.Length, "");
            var (items, count, reason) = ParseTranscript(b);
            if (reason != "" || items == null)
            {
                Refused = sum;
                Note(string.Format(NoteRefused, reason));
                var e = ev with { Result = "refused", Reason = reason, ItemsAfter = count, Turn = Meta.Calls };
                A._o.OnTranscriptEdit?.Invoke(e);
                return null;
            }
            LoadInputParts(items);
            foreach (var it in items)
                if (it.Id == "") { Meta.NextId++; it.Id = "i" + Meta.NextId; }
            Items = items;
            Sha = sum;
            Size = b.Length;
            EditInFlight = true;
            Dirty = true;
            return ev with { Result = "adopted", ItemsAfter = items.Count };
        }

        /// <summary>Records the call's usage for the meter and, with the next sync, its note.</summary>
        internal void Observe(LlmClient.AfterLLMEvent ev)
        {
            lock (Mu)
            {
                Meta.Calls++;
                LastAccepted = LastSent;
                Since = new List<TItem>();
                Accepted = true;
                EditInFlight = false;
                Dirty = true;
                var u = ev.Usage;
                if (u == null || u.PromptTokens + u.CompletionTokens + u.CacheReadTokens + u.CacheWriteTokens == 0) return; // no usage reported: no meter line
                var ctxTokens = u.PromptTokens + u.CacheWriteTokens;
                if (Style == "anthropic") ctxTokens += u.CacheReadTokens; // anthropic's input_tokens excludes the cache
                var mu = new MeterUsage(ev.Model, ctxTokens, u.PromptTokens, u.CompletionTokens, u.CacheReadTokens, u.CacheWriteTokens,
                    ctxTokens > 0 ? (double)u.CacheReadTokens / ctxTokens : 0, Meta.Calls);
                Meta.In += ctxTokens;
                Meta.Cached += u.CacheReadTokens;
                Meta.Out += u.CompletionTokens;
                var cost = A._o.Cost ?? A._o.Meter?.Cost;
                if (cost == null) Meta.CostKnown = false;
                else if (cost(mu) is { } usd && Meta.CostKnown) Meta.Cost += usd;
                else Meta.CostKnown = false;
                if (!A._o.NoMeter) mu = mu with { Line = MeterLine(ctxTokens) };
                Pending = mu;
                A._o.OnMeter?.Invoke(mu);
            }
        }

        private string MeterLine(long ctxTokens)
        {
            var sb = new StringBuilder();
            sb.Append($"[harness] turn {Meta.Calls} | context {FreehandUtil.Thousands(ctxTokens)}");
            if (A._o.ContextWindow > 0) sb.Append(" / ").Append(FreehandUtil.Thousands(A._o.ContextWindow));
            sb.Append($" tokens | total in {FreehandUtil.Thousands(Meta.In)} (cached {FreehandUtil.Thousands(Meta.Cached)}) out {FreehandUtil.Thousands(Meta.Out)}");
            if (Meta.CostKnown) sb.Append(" | $").Append(FreehandUtil.Fixed(Meta.Cost, 2));
            sb.Append($" | {FreehandUtil.Fixed(FreehandUtil.Minutes((Now() - Start).Ticks * 100), 1)} min elapsed");
            return sb.ToString();
        }

        /// <summary>Writes a bash call's full output to outputs/t&lt;TTT&gt;_c&lt;K&gt;.txt (turn = model calls so far; K = call index
        /// in the turn from 1) and returns the path, or "" when it cannot be written.</summary>
        internal string SaveOutput(string output)
        {
            int turn, k;
            lock (Mu)
            {
                turn = Meta.Calls;
                if (BashTurn != turn) { BashTurn = turn; BashK = 0; }
                BashK++;
                k = BashK;
            }
            try
            {
                var dir = Path.Combine(Dir, "outputs");
                Directory.CreateDirectory(dir);
                MakePrivate(dir, true);
                var p = Path.Combine(dir, $"t{turn:D3}_c{k}.txt");
                File.WriteAllText(p, output, new UTF8Encoding(false));
                MakePrivate(p, false);
                return p;
            }
            catch { return ""; }
        }
    }

    // ---------------------------------------------------------------- files

    internal static string Sha256Hex(byte[] b) => Convert.ToHexString(SHA256.HashData(b)).ToLowerInvariant();

    /// <summary>Owner-only: 0700 for a directory, 0600 for a file (the state directory may be one the host chose).</summary>
    internal static void MakePrivate(string path, bool dir)
    {
        if (OperatingSystem.IsWindows()) return;
        try { File.SetUnixFileMode(path, dir ? UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute : UnixFileMode.UserRead | UnixFileMode.UserWrite); }
        catch { /* best effort */ }
    }

    internal static void WriteAtomic(string path, byte[] data)
    {
        var tmp = Path.Combine(Path.GetDirectoryName(path)!, ".tmp-" + Path.GetFileName(path) + "-" + Guid.NewGuid().ToString("N")[..12]);
        try
        {
            File.WriteAllBytes(tmp, data);
            MakePrivate(tmp, false);
            File.Move(tmp, path, true);
        }
        catch
        {
            try { File.Delete(tmp); } catch { /* gone */ }
            throw;
        }
    }

    /// <summary>The bytes Go's encoder writes for the transcript file: two-space indent, no HTML escaping, a final newline.</summary>
    internal static byte[] EncodeTranscript(List<TItem>? items)
    {
        var sb = new StringBuilder("{\"items\":[");
        var firstItem = true;
        foreach (var it in items ?? new List<TItem>())
        {
            if (!firstItem) sb.Append(',');
            firstItem = false;
            sb.Append("{\"id\":");
            FreehandUtil.WriteString(sb, it.Id, false);
            sb.Append(",\"role\":");
            FreehandUtil.WriteString(sb, it.Role, false);
            if (it.Parts is { Count: > 0 })
            {
                sb.Append(",\"parts\":[");
                for (var i = 0; i < it.Parts.Count; i++)
                {
                    var p = it.Parts[i];
                    if (i > 0) sb.Append(',');
                    sb.Append("{\"type\":");
                    FreehandUtil.WriteString(sb, p.Type, false);
                    void Field(string k, string v)
                    {
                        if (v == "") return;
                        sb.Append(",\"").Append(k).Append("\":");
                        FreehandUtil.WriteString(sb, v, false);
                    }
                    Field("text", p.Text);
                    Field("mimeType", p.MimeType);
                    Field("name", p.Name);
                    Field("blob", p.Blob);
                    if (p.Bytes != 0) sb.Append(",\"bytes\":").Append(p.Bytes.ToString(System.Globalization.CultureInfo.InvariantCulture));
                    Field("url", p.Url);
                    sb.Append('}');
                }
                sb.Append(']');
            }
            if (it.Calls is { Count: > 0 })
            {
                sb.Append(",\"calls\":[");
                for (var i = 0; i < it.Calls.Count; i++)
                {
                    var c = it.Calls[i];
                    if (i > 0) sb.Append(',');
                    sb.Append("{\"id\":");
                    FreehandUtil.WriteString(sb, c.Id, false);
                    sb.Append(",\"name\":");
                    FreehandUtil.WriteString(sb, c.Name, false);
                    sb.Append(",\"args\":").Append(c.Args == null ? "null" : FreehandUtil.Marshal(c.Args, false)).Append('}');
                }
                sb.Append(']');
            }
            if (it.Call != "") { sb.Append(",\"call\":"); FreehandUtil.WriteString(sb, it.Call, false); }
            if (it.Text != "") { sb.Append(",\"text\":"); FreehandUtil.WriteString(sb, it.Text, false); }
            sb.Append('}');
        }
        sb.Append("]}");
        return new UTF8Encoding(false).GetBytes(FreehandUtil.Indent(sb.ToString()) + "\n");
    }

    internal static string Detail(string s) => Regex.Replace(s, @"[\r\n()]+", " ").Trim();

    /// <summary>Parses transcript.json. Returns the items and "" when it can be used, else the reason it cannot (and how many
    /// items were seen).</summary>
    internal static (List<TItem>? Items, int Count, string Reason) ParseTranscript(byte[] b)
    {
        JsonDocument doc;
        try { doc = JsonDocument.Parse(b); }
        catch (JsonException e) { return (null, 0, "not valid JSON: " + Detail(e.Message)); }
        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
                return (null, 0, "not valid JSON: cannot unmarshal " + root.ValueKind.ToString().ToLowerInvariant() + " into an object");
            JsonElement? arr = null;
            foreach (var p in root.EnumerateObject())
                if (p.Name == "items") arr = p.Value;
            if (arr is not { ValueKind: JsonValueKind.Array }) return (null, 0, "no items array");
            var items = new List<TItem>();
            string? bad = null;
            foreach (var el in arr.Value.EnumerateArray())
            {
                var it = ParseItem(el, out var why);
                if (it == null) { bad ??= why; it = new TItem(); }
                items.Add(it);
            }
            if (bad != null) return (null, items.Count, "an item is not a valid object: " + Detail(bad));
            var v = ValidateItems(items);
            return v != "" ? (null, items.Count, v) : (items, items.Count, "");
        }
    }

    private static string? ReadString(JsonElement v, string field, ref string? why)
    {
        if (v.ValueKind == JsonValueKind.String) return v.GetString();
        if (v.ValueKind != JsonValueKind.Null) why ??= $"cannot unmarshal {Kind(v)} into field {field} of type string";
        return null;
    }

    private static string Kind(JsonElement v) => v.ValueKind switch
    {
        JsonValueKind.Object => "object", JsonValueKind.Array => "array", JsonValueKind.String => "string",
        JsonValueKind.Number => "number", JsonValueKind.True or JsonValueKind.False => "bool", _ => "null",
    };

    /// <summary>Decodes one item like Go's struct decoder: keys match case-insensitively, unknown ones are dropped, the last
    /// duplicate wins.</summary>
    private static TItem? ParseItem(JsonElement el, out string? why)
    {
        why = null;
        if (el.ValueKind != JsonValueKind.Object)
        {
            why = $"cannot unmarshal {Kind(el)} into an item of type object";
            return null;
        }
        var it = new TItem();
        foreach (var p in el.EnumerateObject())
        {
            switch (p.Name.ToLowerInvariant())
            {
                case "id": it.Id = ReadString(p.Value, "id", ref why) ?? ""; break;
                case "role": it.Role = ReadString(p.Value, "role", ref why) ?? ""; break;
                case "call": it.Call = ReadString(p.Value, "call", ref why) ?? ""; break;
                case "text": it.Text = ReadString(p.Value, "text", ref why) ?? ""; break;
                case "parts":
                    if (p.Value.ValueKind == JsonValueKind.Null) { it.Parts = null; break; }
                    if (p.Value.ValueKind != JsonValueKind.Array) { why ??= $"cannot unmarshal {Kind(p.Value)} into field parts of type array"; break; }
                    it.Parts = new List<TPart>();
                    foreach (var pe in p.Value.EnumerateArray()) it.Parts.Add(ParsePart(pe, ref why));
                    break;
                case "calls":
                    if (p.Value.ValueKind == JsonValueKind.Null) { it.Calls = null; break; }
                    if (p.Value.ValueKind != JsonValueKind.Array) { why ??= $"cannot unmarshal {Kind(p.Value)} into field calls of type array"; break; }
                    it.Calls = new List<TCall>();
                    foreach (var ce in p.Value.EnumerateArray()) it.Calls.Add(ParseCall(ce, ref why));
                    break;
            }
        }
        return why != null ? null : it;
    }

    private static TPart ParsePart(JsonElement el, ref string? why)
    {
        var part = new TPart();
        if (el.ValueKind != JsonValueKind.Object) { why ??= $"cannot unmarshal {Kind(el)} into a part of type object"; return part; }
        foreach (var p in el.EnumerateObject())
        {
            switch (p.Name.ToLowerInvariant())
            {
                case "type": part.Type = ReadString(p.Value, "type", ref why) ?? ""; break;
                case "text": part.Text = ReadString(p.Value, "text", ref why) ?? ""; break;
                case "mimetype": part.MimeType = ReadString(p.Value, "mimeType", ref why) ?? ""; break;
                case "name": part.Name = ReadString(p.Value, "name", ref why) ?? ""; break;
                case "blob": part.Blob = ReadString(p.Value, "blob", ref why) ?? ""; break;
                case "url": part.Url = ReadString(p.Value, "url", ref why) ?? ""; break;
                case "bytes":
                    if (p.Value.ValueKind == JsonValueKind.Number && p.Value.TryGetInt64(out var n)) part.Bytes = n;
                    else if (p.Value.ValueKind != JsonValueKind.Null) why ??= $"cannot unmarshal {Kind(p.Value)} into field bytes of type int64";
                    break;
            }
        }
        return part;
    }

    private static TCall ParseCall(JsonElement el, ref string? why)
    {
        var call = new TCall();
        if (el.ValueKind != JsonValueKind.Object) { why ??= $"cannot unmarshal {Kind(el)} into a call of type object"; return call; }
        foreach (var p in el.EnumerateObject())
        {
            switch (p.Name.ToLowerInvariant())
            {
                case "id": call.Id = ReadString(p.Value, "id", ref why) ?? ""; break;
                case "name": call.Name = ReadString(p.Value, "name", ref why) ?? ""; break;
                case "args":
                    if (p.Value.ValueKind == JsonValueKind.Object) call.Args = Json.FromElement(p.Value) as Dictionary<string, object?> ?? new Dictionary<string, object?>();
                    else if (p.Value.ValueKind == JsonValueKind.Null) call.Args = null;
                    else why ??= $"cannot unmarshal {Kind(p.Value)} into field args of type object";
                    break;
            }
        }
        return call;
    }

    private static string Quote(string s) => "\"" + s.Replace("\\", "\\\\").Replace("\"", "\\\"") + "\"";

    /// <summary>The reason transcript items cannot be used ("" when they can): a first user item, and every call answered by
    /// exactly one tool item after the assistant item that made it.</summary>
    internal static string ValidateItems(List<TItem> items)
    {
        if (items.Count == 0) return "no items";
        if (items[0].Role != "user") return "the first item is not a user item";
        var open = new HashSet<string>(StringComparer.Ordinal); // calls of the latest assistant item still waiting for a result
        var seen = new HashSet<string>(StringComparer.Ordinal);
        string FirstKey() => open.OrderBy(k => k, FreehandUtil.CodePointComparer.Instance).First();
        for (var i = 0; i < items.Count; i++)
        {
            var it = items[i];
            var label = it.Id == "" ? "#" + (i + 1) : it.Id;
            switch (it.Role)
            {
                case "user":
                case "note":
                    break;
                case "assistant":
                    if (open.Count > 0) return $"call {FirstKey()} has no tool result";
                    foreach (var c in it.Calls ?? new List<TCall>())
                    {
                        if (c.Id == "" || c.Name == "") return $"item {label} has a call without an id or name";
                        if (seen.Contains(c.Id)) return $"call id {c.Id} is used twice";
                        seen.Add(c.Id);
                        open.Add(c.Id);
                    }
                    break;
                case "tool":
                    if (!open.Contains(it.Call))
                    {
                        if (seen.Contains(it.Call)) return $"call {it.Call} has more than one tool result, or its result does not follow the assistant item that made it";
                        return $"tool result {label} answers no call";
                    }
                    open.Remove(it.Call);
                    break;
                default:
                    return $"item {label} has unknown role {Quote(it.Role)}";
            }
        }
        if (open.Count > 0) return $"call {FirstKey()} has no tool result";
        return "";
    }

    private static List<TItem> KeepContextBlock(List<TItem> items) => items.Where(i => i.Id == "c0").ToList();

    private static bool IsSystem(object? m) => m is IDictionary<string, object?> d && FreehandUtil.Str(d, "role") == "system";

    private static List<object?> TrailingTurn(List<object?> msgs)
    {
        for (var i = msgs.Count - 1; i >= 0; i--)
        {
            if (msgs[i] is not IDictionary<string, object?> m) continue;
            if (FreehandUtil.Str(m, "role") is "assistant" or "tool" or "model") return msgs.GetRange(i + 1, msgs.Count - i - 1);
            if (HasToolResult(m)) return msgs.GetRange(i + 1, msgs.Count - i - 1);
        }
        return msgs;
    }

    /// <summary>The system message with the core text's transcript path re-rendered to this run's file, so a system message stored
    /// by an earlier run never points the model at a directory that is gone.</summary>
    private IDictionary<string, object?> CurrentSystem(RunState st, IDictionary<string, object?> sys)
    {
        if (FreehandUtil.Get(sys, "content") is not string text) return sys;
        var path = _o.TranscriptPathInShell ?? "";
        if (path == "") path = st.TranscriptPath;
        var fixedText = RerenderPath(text, CoreText(), path);
        if (fixedText == text) return sys;
        return new Dictionary<string, object?>(sys) { ["content"] = fixedText };
    }

    internal static string RerenderPath(string system, string core, string path)
    {
        if (path == "" || !core.Contains(TranscriptPlaceholder, StringComparison.Ordinal)) return system;
        var parts = core.Split(TranscriptPlaceholder);
        var b = new StringBuilder();
        for (var i = 0; i < parts.Length; i++)
        {
            if (i > 0) b.Append(parts[i] == "" && i == parts.Length - 1 ? "[^\\n]*" : "[^\\n]*?");
            b.Append(Regex.Escape(parts[i]));
        }
        var repl = core.Replace(TranscriptPlaceholder, path, StringComparison.Ordinal);
        try { return Regex.Replace(system, b.ToString(), _ => repl); }
        catch (ArgumentException) { return system; }
    }

    // ---------------------------------------------------------------- the hooks

    private LlmClient.Hooks TranscriptHooks() => new()
    {
        BeforeLLM = ev =>
        {
            var st = RunFor(RunInfo.Current);
            if (st == null) return null;
            lock (st.Mu)
            {
                st.Sys = ev.Messages.Count > 0 && IsSystem(ev.Messages[0]) ? CurrentSystem(st, (IDictionary<string, object?>)ev.Messages[0]!) : null;
                st.Sync(ev.Messages, "before-call");
                var send = st.Render();
                st.LastSent = new List<TItem>(st.Items);
                if (_o.KeepHistoryTool && _history.Hook().BeforeLLM!(new LlmClient.BeforeLLMEvent(send, new List<Dictionary<string, object?>>(), "", ev.Turn)) is { Messages: not null } ov)
                    send = ov.Messages;
                return new LlmClient.LLMOverride(Send: send);
            }
        },
        AfterLLM = ev => RunFor(RunInfo.Current)?.Observe(ev),
        AfterRound = ev =>
        {
            var st = RunFor(RunInfo.Current);
            if (st != null) lock (st.Mu) st.Sync(ev.Messages, "after-round");
            return null;
        },
    };

    /// <summary>Provider rejection of a request carrying a model edit of transcript.json: restore the last accepted transcript
    /// (keeping what was appended since), note it, and retry the call once.</summary>
    internal LlmClient.LLMOverride? OnRejected(RejectedEvent ev)
    {
        var st = RunFor(RunInfo.Current);
        if (st == null) return null;
        lock (st.Mu)
        {
            if (!st.EditInFlight || !st.Accepted) return null;
            if (ev.Status != 400 && !(ev.Status == 422 && MentionsMessages(ev.Body))) return null;
            int before = st.Items.Count, bytesBefore = st.Size;
            var restored = new List<TItem>(st.LastAccepted);
            restored.AddRange(st.Since);
            st.Items = restored;
            st.Since = new List<TItem>(st.Since);
            st.EditInFlight = false;
            st.Note(NoteRollback);
            st.Save();
            _o.OnTranscriptEdit?.Invoke(new TranscriptEdit(st.Meta.Calls, "rejected", before, st.Items.Count, bytesBefore, st.Size, "rolled back"));
            var send = st.Render();
            st.LastSent = new List<TItem>(st.Items);
            return new LlmClient.LLMOverride(Send: send);
        }
    }

    private static bool MentionsMessages(string body)
    {
        var b = body.ToLowerInvariant();
        return b.Contains("message", StringComparison.Ordinal) || b.Contains("input", StringComparison.Ordinal);
    }

    // ---------------------------------------------------------------- run state lifecycle

    private static readonly Regex UnsafeName = new("[^A-Za-z0-9._-]", RegexOptions.Compiled);

    internal static string SafeDirName(string id)
    {
        var s = UnsafeName.Replace(id, "_");
        if (s != id || s == "." || s == ".." || s.Length > 80)
        {
            var sum = SHA256.HashData(Encoding.UTF8.GetBytes(id));
            if (s.Length > 60) s = s[..60];
            s = s + "-" + Convert.ToHexString(sum, 0, 4).ToLowerInvariant();
        }
        return s;
    }

    private RunState? AttachRun(Toolkit? baseToolkit, ToolSet? set, bool fellBack)
    {
        var ri = RunInfo.Current;
        var key = ri?.Id ?? "";
        string dir;
        RunState st;
        lock (_mu)
        {
            if (_runs.TryGetValue(key, out var existing)) return existing;
            try { dir = StateDirLocked(ri); }
            catch (Exception e)
            {
                if (Interlocked.Exchange(ref _stateWarned, 1) == 0)
                    Warn.WriteLine($"toolnexus/freehand: cannot create the state directory ({e.Message}); this run has no transcript.json");
                return null;
            }
            st = new RunState(this) { Dir = dir, Style = ri?.Style ?? "openai", Start = Now(), Fresh = true };
            st.Meta.CostKnown = true;
            _runs[key] = st;
            _busy[dir] = _busy.GetValueOrDefault(dir) + 1;
        }
        st.Load();
        st.Info = ContextInfo(baseToolkit, set, fellBack);
        return st;
    }

    private string StateDirLocked(RunInfo? ri)
    {
        var baseDir = _o.StateDir ?? "";
        var priv = false;
        if (baseDir == "")
        {
            if (_tempRoot == "")
            {
                var root = Path.Combine(Path.GetTempPath(), "toolnexus-freehand-state-" + Guid.NewGuid().ToString("N")[..10]);
                Directory.CreateDirectory(root);
                _tempRoot = Path.GetFullPath(root);
            }
            baseDir = _tempRoot;
            priv = true;
        }
        string dir;
        if (!string.IsNullOrEmpty(ri?.ConversationId)) dir = Path.Combine(baseDir, SafeDirName(ri!.ConversationId));
        else if (priv || _busy.GetValueOrDefault(baseDir) > 0)
        {
            var id = string.IsNullOrEmpty(ri?.Id) ? "run-" + DateTime.UtcNow.Ticks : ri!.Id;
            dir = Path.Combine(baseDir, SafeDirName(id));
        }
        else dir = baseDir;
        Directory.CreateDirectory(dir);
        if (!OperatingSystem.IsWindows()) File.SetUnixFileMode(dir, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
        return dir;
    }

    /// <summary>The run ended: writes what is not on disk yet and frees the state directory for the next run.</summary>
    public void EndRun(RunInfo run)
    {
        RunState? st;
        lock (_mu) _runs.TryGetValue(run.Id, out st);
        if (st != null) EndRunState(run.Id, st);
    }

    private void EndRunState(string id, RunState st)
    {
        lock (st.Mu)
            if (st.Dirty) st.Save();
        lock (_mu)
        {
            if (_runs.TryGetValue(id, out var cur) && ReferenceEquals(cur, st))
            {
                _runs.Remove(id);
                var n = _busy.GetValueOrDefault(st.Dir) - 1;
                if (n <= 0) _busy.Remove(st.Dir); else _busy[st.Dir] = n;
            }
        }
    }

    internal RunState? RunFor(RunInfo? ri)
    {
        lock (_mu) return _runs.GetValueOrDefault(ri?.Id ?? "");
    }

    // ---------------------------------------------------------------- test seams

    /// <summary>For tests: attaches a run state for <paramref name="ri"/> without a toolkit.</summary>
    internal RunState? AttachRunForTest(RunInfo ri, CtxInfo info)
    {
        var old = RunInfo.Set(ri);
        try
        {
            var st = AttachRun(null, null, false);
            if (st != null) lock (st.Mu) { st.Info = info; st.Start = Now(); }
            return st;
        }
        finally { RunInfo.Set(old); }
    }

    internal void EndRunForTest(RunInfo ri, RunState st) => EndRunState(ri.Id, st);
}

using System.Text;
using System.Text.Json;

namespace Toolnexus.Harness;

public sealed partial class FreehandHarness
{
    private static List<IDictionary<string, object?>> ToMaps(object? v)
    {
        var outp = new List<IDictionary<string, object?>>();
        if (v is string or null || v is not System.Collections.IEnumerable en) return outp;
        foreach (var e in en)
            if (e is IDictionary<string, object?> m) outp.Add(m);
        return outp;
    }

    private static string? N(string s) => s == "" ? null : s;

    /// <summary>The message content as §1B parts, when every element is one (or a text/image/file/audio block).</summary>
    private static List<ContentPart>? ContentParts(object? v)
    {
        if (v is string or null || v is not System.Collections.IEnumerable en) return null;
        var outp = new List<ContentPart>();
        foreach (var e in en)
        {
            switch (e)
            {
                case ContentPart cp: outp.Add(cp); break;
                case IDictionary<string, object?> m:
                    var p = PartFromMap(m);
                    if (p == null) return null;
                    outp.Add(p);
                    break;
                default: return null;
            }
        }
        return outp.Count > 0 ? outp : null;
    }

    private static ContentPart? PartFromMap(IDictionary<string, object?> m)
    {
        string S(string k) => FreehandUtil.Str(m, k);
        var t = S("type");
        switch (t)
        {
            case "text": return new ContentPart { Type = t, Text = S("text") };
            case "image" or "file" or "audio":
                var data = S("data");
                var mime = S("mimeType");
                if (FreehandUtil.Get(m, "source") is IDictionary<string, object?> src)
                {
                    data = FreehandUtil.Str(src, "data");
                    mime = FreehandUtil.Str(src, "media_type");
                }
                return new ContentPart { Type = t, MimeType = N(mime), Data = N(data), Url = N(S("url")), Name = N(S("name")) };
        }
        return null;
    }

    internal static bool HasToolResult(IDictionary<string, object?> m)
    {
        foreach (var b in ToMaps(FreehandUtil.Get(m, "content")))
            if (FreehandUtil.Str(b, "type") == "tool_result") return true;
        return false;
    }

    private static string JoinText(List<TPart>? parts)
        => string.Join("\n", (parts ?? new List<TPart>()).Where(p => p.Type == "text").Select(p => p.Text));

    internal static bool IsRemoteUrl(string u)
        => u.StartsWith("http://", StringComparison.OrdinalIgnoreCase) || u.StartsWith("https://", StringComparison.OrdinalIgnoreCase);

    internal static string BlobExt(string mime) => mime.ToLowerInvariant() switch
    {
        "image/png" => "png",
        "image/jpeg" or "image/jpg" => "jpg",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "application/pdf" => "pdf",
        "audio/wav" or "audio/x-wav" or "audio/wave" => "wav",
        "audio/mpeg" or "audio/mp3" => "mp3",
        "text/plain" => "txt",
        _ => "bin",
    };

    internal static string ImageMime(byte[] h)
    {
        bool Starts(params byte[] p) => h.Length >= p.Length && h.AsSpan(0, p.Length).SequenceEqual(p);
        if (Starts(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) return "image/png";
        if (Starts(0xFF, 0xD8, 0xFF)) return "image/jpeg";
        if (Starts((byte)'G', (byte)'I', (byte)'F', (byte)'8', (byte)'7', (byte)'a') || Starts((byte)'G', (byte)'I', (byte)'F', (byte)'8', (byte)'9', (byte)'a')) return "image/gif";
        if (h.Length >= 12 && h.AsSpan(0, 4).SequenceEqual("RIFF"u8) && h.AsSpan(8, 4).SequenceEqual("WEBP"u8)) return "image/webp";
        return "";
    }

    internal sealed partial class RunState
    {
        // ---------------------------------------------------------------- wire messages -> items

        internal (List<TItem> Items, List<TPart> Attached) FromWire(List<object?> msgs)
        {
            var items = new List<TItem>();
            var attached = new List<TPart>();
            foreach (var raw in msgs)
            {
                if (raw is not IDictionary<string, object?> m) continue;
                switch (FreehandUtil.Str(m, "role"))
                {
                    case "system": break;
                    case "user":
                        if (HasToolResult(m))
                        {
                            var text = new List<TPart>();
                            foreach (var b in ToMaps(FreehandUtil.Get(m, "content")))
                            {
                                switch (FreehandUtil.Str(b, "type"))
                                {
                                    case "tool_result":
                                        items.Add(new TItem { Role = "tool", Call = FreehandUtil.Str(b, "tool_use_id"), Parts = ResultParts(FreehandUtil.Get(b, "content"), FreehandUtil.Get(b, "parts")) });
                                        break;
                                    case "text":
                                        text.Add(new TPart { Type = "text", Text = FreehandUtil.Str(b, "text") });
                                        break;
                                }
                            }
                            if (text.Count > 0) items.Add(new TItem { Role = "user", Parts = text });
                            continue;
                        }
                        var parts = UserParts(FreehandUtil.Get(m, "content"));
                        foreach (var p in parts) if (p.Blob != "") attached.Add(p);
                        items.Add(new TItem { Role = "user", Parts = parts });
                        break;
                    case "assistant" or "model":
                        items.Add(AssistantItem(m));
                        break;
                    case "tool":
                        items.Add(new TItem { Role = "tool", Call = FreehandUtil.Str(m, "tool_call_id"), Parts = ResultParts(FreehandUtil.Get(m, "content"), FreehandUtil.Get(m, "parts")) });
                        break;
                }
            }
            return (items, attached);
        }

        private List<TPart> UserParts(object? content)
        {
            if (content is string s) return new List<TPart> { new() { Type = "text", Text = s } };
            if (ContentParts(content) is { } cps) return cps.Select(StorePart).ToList();
            var outp = new List<TPart>();
            foreach (var b in ToMaps(content))
                if (FreehandUtil.Get(b, "text") is string t) outp.Add(new TPart { Type = "text", Text = t });
            if (outp.Count == 0) outp.Add(new TPart { Type = "text", Text = content is null ? "<nil>" : content.ToString() ?? "" });
            return outp;
        }

        private List<TPart> ResultParts(object? content, object? parts)
        {
            var outp = new List<TPart>();
            if (content is string s) outp.Add(new TPart { Type = "text", Text = s });
            else if (ContentParts(content) is { } cps) outp.AddRange(cps.Select(StorePart));
            else
                foreach (var b in ToMaps(content))
                    if (FreehandUtil.Get(b, "text") is string t) outp.Add(new TPart { Type = "text", Text = t });
            if (ContentParts(parts) is { } more) outp.AddRange(more.Select(StorePart));
            if (outp.Count == 0) outp.Add(new TPart { Type = "text", Text = "" });
            return outp;
        }

        private static TItem AssistantItem(IDictionary<string, object?> m)
        {
            var it = new TItem { Role = "assistant" };
            var content = FreehandUtil.Get(m, "content");
            if (content is string c)
            {
                if (c != "") (it.Parts ??= new()).Add(new TPart { Type = "text", Text = c });
            }
            else
            {
                foreach (var b in ToMaps(content))
                {
                    switch (FreehandUtil.Str(b, "type"))
                    {
                        case "text":
                            if (FreehandUtil.Get(b, "text") is string t && t != "") (it.Parts ??= new()).Add(new TPart { Type = "text", Text = t });
                            break;
                        case "tool_use":
                            var args = FreehandUtil.Get(b, "input") as Dictionary<string, object?> ?? (FreehandUtil.Get(b, "input") is IDictionary<string, object?> d ? new Dictionary<string, object?>(d) : new Dictionary<string, object?>());
                            (it.Calls ??= new()).Add(new TCall { Id = FreehandUtil.Str(b, "id"), Name = FreehandUtil.Str(b, "name"), Args = args });
                            break;
                    }
                }
            }
            foreach (var tc in ToMaps(FreehandUtil.Get(m, "tool_calls")))
            {
                var fn = FreehandUtil.Get(tc, "function") as IDictionary<string, object?>;
                var args = new Dictionary<string, object?>();
                switch (FreehandUtil.Get(fn, "arguments"))
                {
                    case string a:
                        if (a.Trim() != "")
                        {
                            try
                            {
                                using var doc = JsonDocument.Parse(a);
                                if (doc.RootElement.ValueKind == JsonValueKind.Object) args = (Dictionary<string, object?>)Json.FromElement(doc.RootElement)!;
                                else if (doc.RootElement.ValueKind != JsonValueKind.Null) args = new Dictionary<string, object?> { ["_raw"] = a };
                            }
                            catch (JsonException) { args = new Dictionary<string, object?> { ["_raw"] = a }; }
                        }
                        break;
                    case IDictionary<string, object?> d: args = new Dictionary<string, object?>(d); break;
                }
                (it.Calls ??= new()).Add(new TCall { Id = FreehandUtil.Str(tc, "id"), Name = FreehandUtil.Str(fn, "name"), Args = args });
            }
            return it;
        }

        // ---------------------------------------------------------------- items -> wire messages

        /// <summary>The model-visible messages for the transcript: every item in order, notes folded into user messages, a run of
        /// tool items answering one assistant turn merged into one user message on anthropic. User content with attachments and
        /// tool results with media carry §1B <see cref="ContentPart"/> lists; the client's emitter turns them into the wire.</summary>
        internal List<object?> Render()
        {
            var outp = new List<object?>(Items.Count + 1);
            if (Sys != null && Style != "anthropic") outp.Add(Sys);
            var names = new Dictionary<string, string>();
            var anthropic = Style == "anthropic";
            for (var i = 0; i < Items.Count; i++)
            {
                var it = Items[i];
                switch (it.Role)
                {
                    case "user":
                        outp.Add(new Dictionary<string, object?> { ["role"] = "user", ["content"] = UserContent(it.Parts ?? new()) });
                        break;
                    case "note":
                        var lines = new List<string> { it.Text };
                        while (i + 1 < Items.Count && Items[i + 1].Role == "note") { i++; lines.Add(Items[i].Text); }
                        outp.Add(new Dictionary<string, object?> { ["role"] = "user", ["content"] = string.Join("\n", lines) });
                        break;
                    case "assistant":
                        foreach (var c in it.Calls ?? new()) names[c.Id] = c.Name;
                        if (anthropic)
                        {
                            var blocks = new List<object?>();
                            var tx = JoinText(it.Parts);
                            if (tx != "") blocks.Add(new Dictionary<string, object?> { ["type"] = "text", ["text"] = tx });
                            foreach (var c in it.Calls ?? new())
                                blocks.Add(new Dictionary<string, object?> { ["type"] = "tool_use", ["id"] = c.Id, ["name"] = c.Name, ["input"] = c.Args ?? new Dictionary<string, object?>() });
                            if (blocks.Count == 0) continue;
                            outp.Add(new Dictionary<string, object?> { ["role"] = "assistant", ["content"] = blocks });
                            continue;
                        }
                        var msg = new Dictionary<string, object?> { ["role"] = "assistant", ["content"] = JoinText(it.Parts) };
                        if (it.Calls is { Count: > 0 })
                        {
                            var calls = new List<object?>();
                            foreach (var c in it.Calls)
                                calls.Add(new Dictionary<string, object?>
                                {
                                    ["id"] = c.Id, ["type"] = "function",
                                    ["function"] = new Dictionary<string, object?> { ["name"] = c.Name, ["arguments"] = FreehandUtil.Marshal(c.Args ?? new Dictionary<string, object?>(), true) },
                                });
                            msg["tool_calls"] = calls;
                        }
                        outp.Add(msg);
                        break;
                    case "tool":
                        if (anthropic)
                        {
                            var blocks = new List<object?>();
                            while (true)
                            {
                                var t = Items[i];
                                var (text, atts) = ResultContent(t.Parts ?? new());
                                var b = new Dictionary<string, object?> { ["type"] = "tool_result", ["tool_use_id"] = t.Call, ["content"] = text };
                                if (atts.Count > 0) b["parts"] = atts;
                                blocks.Add(b);
                                if (i + 1 < Items.Count && Items[i + 1].Role == "tool") { i++; continue; }
                                break;
                            }
                            outp.Add(new Dictionary<string, object?> { ["role"] = "user", ["content"] = blocks });
                            continue;
                        }
                        var (txt, attsO) = ResultContent(it.Parts ?? new());
                        var tm = new Dictionary<string, object?> { ["role"] = "tool", ["tool_call_id"] = it.Call, ["content"] = txt };
                        if (attsO.Count > 0)
                        {
                            tm["parts"] = attsO;
                            tm["name"] = names.GetValueOrDefault(it.Call, "");
                        }
                        outp.Add(tm);
                        break;
                }
            }
            return outp;
        }

        private object UserContent(List<TPart> parts)
        {
            if (parts.Count == 1 && parts[0].Type == "text") return parts[0].Text;
            var outp = parts.Select(RenderPart).ToList();
            return outp.Count == 0 ? "" : outp;
        }

        private (string Text, List<ContentPart> Atts) ResultContent(List<TPart> parts)
        {
            var texts = new List<string>();
            var atts = new List<ContentPart>();
            foreach (var p in parts)
            {
                var cp = RenderPart(p);
                if (cp.Type == "text") { texts.Add(cp.Text ?? ""); continue; }
                atts.Add(cp);
            }
            return (string.Join("\n", texts), atts);
        }

        private ContentPart RenderPart(TPart p)
        {
            if (p.Type == "text") return ContentPart.FromText(p.Text);
            if (p.Blob != "")
            {
                byte[] data;
                try { data = ReadBlob(Dir, p.Blob); }
                catch { return ContentPart.FromText($"[{p.Type} missing: blobs/{p.Blob}]"); }
                var cp = new ContentPart { Type = p.Type, MimeType = N(p.MimeType), Data = Convert.ToBase64String(data), Name = N(p.Name) };
                if (!LlmClient.PartSupported(Style, cp))
                    return ContentPart.FromText($"[{p.Type} attached: blobs/{p.Blob} {p.MimeType} {p.Bytes} bytes; open it from bash]");
                return cp;
            }
            if (IsRemoteUrl(p.Url))
            {
                var cp = new ContentPart { Type = p.Type, MimeType = N(p.MimeType), Url = p.Url, Name = N(p.Name) };
                if (!LlmClient.PartSupported(Style, cp)) return ContentPart.FromText($"[{p.Type} attached: {p.Url}]");
                return cp;
            }
            if (p.Url != "") return ContentPart.FromText("[image not attached: not loaded]");
            return ContentPart.FromText("");
        }

        // ---------------------------------------------------------------- attachments

        internal static byte[] ReadBlob(string dir, string blob)
        {
            if (blob != Path.GetFileName(blob) || blob.StartsWith('.')) throw new IOException("bad blob name");
            return File.ReadAllBytes(Path.Combine(dir, "blobs", blob));
        }

        private TPart SaveBlob(string kind, string mime, string name, byte[] data)
        {
            var blob = FreehandUtil.Hex(System.Security.Cryptography.SHA256.HashData(data)) + "." + BlobExt(mime);
            var dir = Path.Combine(Dir, "blobs");
            Directory.CreateDirectory(dir);
            if (!OperatingSystem.IsWindows()) File.SetUnixFileMode(dir, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            var p = Path.Combine(dir, blob);
            if (!File.Exists(p)) WriteAtomic(p, data);
            return new TPart { Type = kind, MimeType = mime, Name = name, Blob = blob, Bytes = data.Length };
        }

        /// <summary>A §1B part as a transcript part: bytes go to blobs/ (named by their SHA-256), a remote URL stays a URL.</summary>
        internal TPart StorePart(ContentPart cp)
        {
            if (cp.Type == "text" || cp.Type == "") return new TPart { Type = "text", Text = cp.Text ?? "" };
            byte[] data;
            var mime = cp.MimeType ?? "";
            if (!string.IsNullOrEmpty(cp.Data))
            {
                try { data = Convert.FromBase64String(cp.Data); }
                catch (FormatException) { return new TPart { Type = "text", Text = $"[{cp.Type} not stored: bad base64]" }; }
            }
            else if ((cp.Url ?? "").StartsWith("data:", StringComparison.Ordinal))
            {
                var rest = cp.Url![5..];
                var comma = rest.IndexOf(',');
                var meta = comma >= 0 ? rest[..comma] : rest;
                var payload = comma >= 0 ? rest[(comma + 1)..] : "";
                var semi = meta.IndexOf(';');
                var m = semi >= 0 ? meta[..semi] : meta;
                if (m != "" && mime == "") mime = m;
                try { data = Convert.FromBase64String(payload); }
                catch (FormatException) { return new TPart { Type = "text", Text = $"[{cp.Type} not stored: bad data URL]" }; }
            }
            else return new TPart { Type = cp.Type, MimeType = mime, Name = cp.Name ?? "", Url = cp.Url ?? "" };
            try { return SaveBlob(cp.Type, mime, cp.Name ?? "", data); }
            catch (Exception e) { return new TPart { Type = "text", Text = $"[{cp.Type} not stored: {e.Message}]" }; }
        }

        /// <summary>Stores the media a bridged tool returned and describes where it is, one line per part.</summary>
        internal List<string> SaveToolParts(IReadOnlyList<ContentPart> parts)
        {
            lock (Mu)
            {
                var lines = new List<string>();
                foreach (var cp in parts)
                {
                    if (cp.Type == "text" || cp.Type == "") continue;
                    var p = StorePart(cp);
                    if (p.Blob == "")
                    {
                        lines.Add(p.Url != "" ? $"[{cp.Type} at {p.Url} {cp.MimeType ?? ""}]" : p.Text);
                        continue;
                    }
                    lines.Add($"[{p.Type} saved: {Path.Combine(Dir, "blobs", p.Blob)} {p.MimeType} {p.Bytes} bytes; add it to transcript.json to view it]");
                }
                return lines;
            }
        }

        private List<string> AllowedRoots()
        {
            var outp = new List<string>();
            foreach (var r in new[] { A.WorkDir(), Dir, Path.GetTempPath(), "/tmp" })
            {
                if (r == "") continue;
                var rr = Real(r);
                if (rr != null) outp.Add(rr);
            }
            return outp;
        }

        /// <summary>The path with every symlink resolved, or null when it does not exist.</summary>
        private static string? Real(string p)
        {
            try
            {
                var full = Path.GetFullPath(p);
                if (!File.Exists(full) && !Directory.Exists(full)) return null;
                var fi = new FileInfo(full);
                var target = fi.ResolveLinkTarget(true);
                var res = target?.FullName ?? full;
                // resolve links in parent directories too
                var dir = Path.GetDirectoryName(res);
                if (dir != null && Path.GetFileName(res) is { Length: > 0 } leaf)
                {
                    var rd = Real(dir);
                    if (rd != null) return Path.Combine(rd, leaf);
                }
                return res;
            }
            catch { return null; }
        }

        private static bool Within(string p, string root)
        {
            var rel = Path.GetRelativePath(root, p);
            return rel != ".." && !rel.StartsWith(".." + Path.DirectorySeparatorChar, StringComparison.Ordinal) && !Path.IsPathRooted(rel);
        }

        private (TPart Part, string Why) LoadImage(string url)
        {
            var p = url.StartsWith("file://", StringComparison.Ordinal) ? url[7..] : url;
            if (!Path.IsPathRooted(p)) p = Path.Combine(A.WorkDir(), p);
            var real = Real(p);
            if (real == null) return (new TPart(), "not found");
            FileInfo fi;
            try { fi = new FileInfo(real); } catch { return (new TPart(), "not found"); }
            if (Directory.Exists(real) || !fi.Exists) return (new TPart(), Directory.Exists(real) ? "not a regular file" : "not found");
            var ok = AllowedRoots().Any(r => Within(real, r));
            if (!ok) return (new TPart(), "outside allowed folders");
            var max = A._o.ImageMaxBytes <= 0 ? DefaultImageMaxBytes : A._o.ImageMaxBytes;
            if (fi.Length > max) return (new TPart(), "too large");
            byte[] data;
            try
            {
                using var f = File.OpenRead(real);
                var buf = new byte[Math.Min(max + 1, fi.Length + 1)];
                var n = 0;
                int r;
                while (n < buf.Length && (r = f.Read(buf, n, buf.Length - n)) > 0) n += r;
                data = buf.AsSpan(0, n).ToArray();
            }
            catch { return (new TPart(), "not found"); }
            var mime = ImageMime(data);
            if (mime == "") return (new TPart(), "not an image");
            try { return (SaveBlob("image", mime, Path.GetFileName(real), data), ""); }
            catch { return (new TPart(), "not found"); }
        }

        /// <summary>The model added a part by path: a local image is read, checked and stored; anything else becomes a text line.</summary>
        internal void LoadInputParts(List<TItem> items)
        {
            foreach (var it in items)
            {
                if (it.Parts == null) continue;
                for (var j = 0; j < it.Parts.Count; j++)
                {
                    var p = it.Parts[j];
                    if (p.Blob != "" || p.Url == "" || IsRemoteUrl(p.Url) || p.Url.StartsWith("data:", StringComparison.Ordinal)) continue;
                    if (p.Type != "image")
                    {
                        it.Parts[j] = new TPart { Type = "text", Text = $"[{p.Type} not attached: only images can be added by path]" };
                        continue;
                    }
                    var (part, why) = LoadImage(p.Url);
                    it.Parts[j] = why != "" ? new TPart { Type = "text", Text = "[image not attached: " + why + "]" } : part;
                }
            }
        }

        // ---------------------------------------------------------------- the first-message context block

        internal string ContextBlock(List<TPart> attached)
        {
            var lines = new List<string>();
            var env = A.EnvironmentLine();
            if (env != "") lines.Add(env);
            if (Info.Skills.Count > 0)
            {
                lines.Add(SkillsHeader);
                lines.AddRange(Info.Skills);
            }
            if (Info.Bridged > 0) lines.Add(ToolsLine(Info.Bridged, Info.Servers));
            if (attached.Count > 0)
            {
                lines.Add(AttachmentsHeader);
                foreach (var p in attached)
                    lines.Add($"- {Path.Combine(Dir, "blobs", p.Blob)}  {p.MimeType}  {p.Name}  {p.Bytes} bytes");
            }
            return string.Join("\n", lines);
        }
    }

    /// <summary>The tools line of the context block.</summary>
    public static string ToolsLine(int n, IReadOnlyList<string>? servers)
    {
        var s = servers is { Count: > 0 } ? " (" + string.Join(", ", servers) + ")" : "";
        return $"{n} more tools are reachable from bash{s}: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one.";
    }

    /// <summary>The OS name as Go spells it (the fixtures set it).</summary>
    internal static Func<string> OsName = () => OperatingSystem.IsMacOS() ? "darwin" : OperatingSystem.IsWindows() ? "windows" : OperatingSystem.IsFreeBSD() ? "freebsd" : "linux";

    /// <summary>The git root of a directory ("" when none); the fixtures replace it.</summary>
    internal static Func<string, string> GitRoot = dir =>
    {
        try
        {
            var psi = new System.Diagnostics.ProcessStartInfo("git") { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
            foreach (var a in new[] { "-C", dir, "rev-parse", "--show-toplevel" }) psi.ArgumentList.Add(a);
            using var p = System.Diagnostics.Process.Start(psi)!;
            var outp = p.StandardOutput.ReadToEndAsync();
            if (!p.WaitForExit(2000)) { try { p.Kill(true); } catch { /* gone */ } return ""; }
            return p.ExitCode == 0 ? outp.GetAwaiter().GetResult().Trim() : "";
        }
        catch { return ""; }
    };

    internal string EnvironmentLine()
    {
        var cwd = WorkDir();
        var line = $"Environment: cwd {cwd} | OS {OsName()} | shell {Path.GetFileName(_shell[0])} | date {Now().ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture)}";
        var root = GitRoot(cwd);
        if (root != "") line += " | git root " + root;
        return line;
    }

    private CtxInfo ContextInfo(Toolkit? baseToolkit, ToolSet? set, bool fellBack)
    {
        var ci = CtxInfo.Empty;
        if (set == null || fellBack || baseToolkit == null) return ci;
        var servers = baseToolkit.McpStatus().Keys.OrderBy(k => k, FreehandUtil.CodePointComparer.Instance).ToList();
        var skills = new List<string>();
        if (set.ByKey.TryGetValue("skill", out var t) && t.Source == "skill") skills = SkillLines(baseToolkit.Skills());
        return new CtxInfo(skills, set.Names.Count, servers);
    }

    internal static List<string> SkillLines(IEnumerable<SkillSource.SkillInfo> skills)
    {
        var outp = new List<string>();
        foreach (var s in skills.OrderBy(s => s.Name, FreehandUtil.CodePointComparer.Instance))
        {
            if (string.IsNullOrEmpty(s.Description)) continue;
            var where = s.Location;
            if (s.Origin == "logical" || string.IsNullOrEmpty(where)) where = "tn-tool call skill '{\"name\":\"" + s.Name + "\"}'";
            outp.Add("- " + s.Name + ": " + s.Description + " (" + where + ")");
        }
        return outp;
    }
}

using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Toolnexus.Harness;
using Xunit;

namespace Toolnexus.Tests;

/// <summary>
/// The freehand conformance fixtures (conformance/freehand/*.json, SPEC §8D, OpenSpec freehand-minimal-default task 3.8).
/// Every file is loaded by relative path and every case must match byte for byte.
/// </summary>
public class FreehandConformanceTests
{
    private static string FixtureDir()
    {
        var d = new DirectoryInfo(AppContext.BaseDirectory);
        while (d != null)
        {
            var p = Path.Combine(d.FullName, "conformance", "freehand");
            if (Directory.Exists(p)) return p;
            d = d.Parent;
        }
        throw new DirectoryNotFoundException("conformance/freehand not found above " + AppContext.BaseDirectory);
    }

    private static JsonObject Load(string file, out int count)
    {
        var doc = JsonNode.Parse(File.ReadAllText(Path.Combine(FixtureDir(), file)))!.AsObject();
        count = doc["cases"]!.AsArray().Count;
        return doc;
    }

    private static void Run(string file, int expectedCases, Func<string, Dictionary<string, object?>, object?> run)
    {
        var doc = Load(file, out var n);
        Assert.Equal(expectedCases, n);
        var failed = new List<string>();
        foreach (var c in doc["cases"]!.AsArray())
        {
            var name = c!["name"]!.GetValue<string>();
            var op = c["op"]?.GetValue<string>() ?? "";
            var input = Json.FromElement(JsonSerializer.SerializeToElement(c["input"])) as Dictionary<string, object?> ?? new();
            JsonNode? got;
            try { got = JsonSerializer.SerializeToNode(Wire(run(op, input))); }
            catch (Exception e) { failed.Add(name + ": threw " + e); continue; }
            if (!JsonNode.DeepEquals(got, c["expected"]))
                failed.Add($"{name}\n--- golden\n{c["expected"]?.ToJsonString(new JsonSerializerOptions { WriteIndented = true, Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping })}\n--- csharp\n{got?.ToJsonString(new JsonSerializerOptions { WriteIndented = true, Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping })}");
        }
        Assert.True(failed.Count == 0, $"{file}: {n - failed.Count}/{n} passed; failures:\n" + string.Join("\n\n", failed.Take(8)));
    }

    // ---------------------------------------------------------------- helpers over the fixture input

    private static string S(Dictionary<string, object?>? m, string k) => m != null && m.TryGetValue(k, out var v) && v is string s ? s : "";
    private static bool B(Dictionary<string, object?>? m, string k) => m != null && m.TryGetValue(k, out var v) && v is true;
    private static int I(Dictionary<string, object?>? m, string k) => m != null && m.TryGetValue(k, out var v) ? v switch { long l => (int)l, double d => (int)d, _ => 0 } : 0;
    private static Dictionary<string, object?>? M(Dictionary<string, object?>? m, string k) => m != null && m.TryGetValue(k, out var v) ? v as Dictionary<string, object?> : null;
    private static List<object?> L(Dictionary<string, object?>? m, string k) => m != null && m.TryGetValue(k, out var v) && v is List<object?> l ? l : new();
    private static List<string> Strs(Dictionary<string, object?>? m, string k) => L(m, k).Select(x => x as string ?? "").ToList();

    private static FreehandHarness.Options ConfOptions(Dictionary<string, object?>? m) => new()
    {
        KeepTools = B(m, "keepTools"),
        HideOtherBuiltins = B(m, "hideOtherBuiltins"),
        KeepHistoryTool = B(m, "keepHistoryTool"),
        Prompt = S(m, "prompt"),
        PromptMode = ParseMode(S(m, "promptMode")),
    };

    private static PromptMode ParseMode(string s) => s switch { "prepend" => PromptMode.Prepend, "replace" => PromptMode.Replace, _ => PromptMode.Append };

    private static FreehandHarness Adapter(FreehandHarness.Options o, params string[] shell) => new(o, shell.Length == 0 ? new[] { "bash", "-lc" } : shell);

    private static readonly object Pin = new();

    private static IDisposable PinWorld(string os, string date, string gitRoot)
    {
        Monitor.Enter(Pin);
        var oldNow = FreehandHarness.Now;
        var oldOs = FreehandHarness.OsName;
        var oldGit = FreehandHarness.GitRoot;
        var day = DateTime.ParseExact(string.IsNullOrEmpty(date) ? "2026-01-02" : date, "yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.AssumeUniversal | System.Globalization.DateTimeStyles.AdjustToUniversal).AddHours(12);
        FreehandHarness.Now = () => day;
        FreehandHarness.OsName = () => os;
        FreehandHarness.GitRoot = _ => gitRoot;
        return new Restore(() => { FreehandHarness.Now = oldNow; FreehandHarness.OsName = oldOs; FreehandHarness.GitRoot = oldGit; Monitor.Exit(Pin); });
    }

    private sealed class Restore(Action a) : IDisposable { public void Dispose() => a(); }

    private static readonly Regex DetailRe = new("(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*", RegexOptions.CultureInvariant);

    private static object? Norm(object? v)
    {
        switch (v)
        {
            case string s:
                return DetailRe.Replace(s, m => m.Value.EndsWith("not a JSON object", StringComparison.Ordinal) ? m.Value : m.Value[..(m.Value.IndexOf(": ", StringComparison.Ordinal) + 2)] + "<DETAIL>");
            case List<object?> l:
                for (var i = 0; i < l.Count; i++) l[i] = Norm(l[i]);
                return l;
            case Dictionary<string, object?> d:
                foreach (var k in d.Keys.ToList()) d[k] = Norm(d[k]);
                return d;
        }
        return v;
    }

    /// <summary>The value as plain JSON data: a §1B part is its wire fields only (the record carries more).</summary>
    private static object? Wire(object? v) => v switch
    {
        ContentPart p => new Dictionary<string, object?>(new[]
        {
            new KeyValuePair<string, object?>("type", p.Type), new("text", p.Text), new("mimeType", p.MimeType), new("data", p.Data), new("url", p.Url), new("name", p.Name),
        }.Where(kv => kv.Value != null)),
        string or null => v,
        System.Collections.IDictionary d => d.Keys.Cast<object>().ToDictionary(k => (string)k, k => Wire(d[k])),
        System.Collections.IEnumerable e => e.Cast<object?>().Select(Wire).ToList(),
        _ => v,
    };

    private static object? Plain(object? v) => Json.FromElement(JsonSerializer.SerializeToElement(Wire(v)));

    private static List<string> SkillLinesOf(List<object?> l)
        => FreehandHarness.SkillLines(l.Select(x => x as Dictionary<string, object?>).Select(m => new SkillSource.SkillInfo(S(m, "name"), S(m, "description"), S(m, "location"), "", S(m, "origin"))).ToList());

    private static CtxInfo InfoOf(Dictionary<string, object?>? c)
        => new(SkillLinesOf(L(c, "skills")), I(c, "bridgedTools"), Strs(c, "servers"));

    // ---------------------------------------------------------------- prompts.json

    [Fact]
    public void Prompts() => Run("prompts.json", 54, (op, input) =>
    {
        switch (op)
        {
            case "const":
                var consts = new Dictionary<string, string>
                {
                    ["SystemPrompt"] = FreehandHarness.SystemPrompt, ["SystemPromptWithHistory"] = FreehandHarness.SystemPromptWithHistory,
                    ["HistorySentence"] = FreehandHarness.HistorySentence, ["KeepToolsPrompt"] = FreehandHarness.OnlyBashPrompt,
                    ["KeepToolsAdapterPrompt"] = FreehandHarness.AdapterPrompt, ["BashDescription"] = FreehandHarness.BashDescription,
                    ["SkillsHeader"] = FreehandHarness.SkillsHeader, ["AttachmentsHeader"] = FreehandHarness.AttachmentsHeader,
                    ["TranscriptPlaceholder"] = FreehandHarness.TranscriptPlaceholder, ["HooksNotice"] = FreehandHarness.HooksNotice,
                    ["BashLegacyDescription"] = FreehandHarness.BashLegacyDescription,
                };
                return consts[S(input, "name")];
            case "tools_line": return FreehandHarness.ToolsLine(I(input, "n"), Strs(input, "servers"));
            case "core_text": return Adapter(ConfOptions(input)).CoreText();
            case "compose":
                var o = ConfOptions(M(input, "options"));
                var system = Adapter(o).Prompt(S(input, "base"));
                if (S(input, "transcriptPath") != "" && !o.KeepTools) system = system.Replace(FreehandHarness.TranscriptPlaceholder, S(input, "transcriptPath"), StringComparison.Ordinal);
                return system;
            case "swap_core": return FreehandHarness.SwapCore(S(input, "system"), S(input, "core"), S(input, "repl"), ParseMode(S(input, "mode")));
            case "tool_definition":
                ITool t = S(input, "name") switch
                {
                    "bash" => Adapter(new FreehandHarness.Options()).BashTool(null, null, null),
                    "history" => new History(4).Tool(),
                    "bash_keeptools" => FreehandHarness.LegacyBashTool("", new[] { "bash", "-lc" }, null),
                    var n => throw new InvalidOperationException("unknown tool " + n),
                };
                return new Dictionary<string, object?>
                {
                    ["name"] = t.Name, ["description"] = t.Description, ["inputSchema"] = Plain(t.InputSchema),
                    ["openai"] = Plain(Adapters.ToOpenAI(new[] { t })[0]), ["anthropic"] = Plain(Adapters.ToAnthropic(new[] { t })[0]),
                };
            case "history_tool":
                var res = new History(4).Tool().ExecuteAsync(M(input, "args") ?? new(), null).GetAwaiter().GetResult();
                return new Dictionary<string, object?> { ["output"] = res.Output, ["isError"] = res.IsError, ["metadata"] = Plain(res.Metadata) };
            case "history_stub": return History.StubText(S(input, "id"));
        }
        throw new InvalidOperationException("unknown op " + op);
    });

    // ---------------------------------------------------------------- context_block.json

    [Fact]
    public void ContextBlock() => Run("context_block.json", 13, (_, input) =>
    {
        using var _pin = PinWorld(S(input, "os"), S(input, "date"), S(input, "gitRoot"));
        var a = Adapter(new FreehandHarness.Options { Dir = S(input, "cwd") }, S(input, "shell"));
        var st = new FreehandHarness.RunState(a) { Dir = S(input, "stateDir"), Info = InfoOf(input) };
        var att = L(input, "attachments").Select(x => x as Dictionary<string, object?>)
            .Select(m => new TPart { Type = S(m, "type"), Blob = S(m, "blob"), MimeType = S(m, "mimeType"), Name = S(m, "name"), Bytes = I(m, "bytes") }).ToList();
        return st.ContextBlock(att);
    });

    // ---------------------------------------------------------------- bash_result.json

    private static readonly Regex Elapsed = new(@"\[exit (-?\d+), \d+\.\ds\]$", RegexOptions.CultureInvariant);

    [Fact]
    public void BashResult() => Run("bash_result.json", 46, (op, input) =>
    {
        switch (op)
        {
            case "result":
                var a = Adapter(new FreehandHarness.Options { ToolOutputMaxChars = I(input, "toolOutputMaxChars") });
                var elapsedNs = (long)I(input, "elapsedMs") * 1_000_000L;
                var output = S(input, "output");
                if (M(input, "outputRepeat") is { } r) output = string.Concat(Enumerable.Repeat(S(r, "text"), I(r, "count"))) + S(r, "suffix");
                return FreehandHarness.BashResult(output, a.MaxChars(), S(input, "outputFile"), B(input, "timedOut"), I(input, "timeoutSeconds"), I(input, "exitCode"), elapsedNs);
            case "output_file":
                var dir = Directory.CreateTempSubdirectory("fh-conf-out-").FullName;
                try
                {
                    var st = new FreehandHarness.RunState(Adapter(new FreehandHarness.Options())) { Dir = dir };
                    var outp = new List<object?>();
                    foreach (var v in L(input, "turns"))
                    {
                        st.Meta.Calls = v switch { long l => (int)l, double d => (int)d, _ => 0 };
                        outp.Add(Path.GetRelativePath(dir, st.SaveOutput("x")).Replace('\\', '/'));
                    }
                    return outp;
                }
                finally { Directory.Delete(dir, true); }
            case "run":
                var b = Adapter(new FreehandHarness.Options { ToolOutputMaxChars = I(input, "toolOutputMaxChars"), DefaultTimeoutS = I(input, "defaultTimeoutS") }, "sh", "-c");
                var res = b.BashTool(null, null, null).ExecuteAsync(M(input, "args") ?? new(), null).GetAwaiter().GetResult();
                return new Dictionary<string, object?> { ["output"] = Elapsed.Replace(res.Output, "[exit $1, <S>s]"), ["isError"] = res.IsError };
        }
        throw new InvalidOperationException("unknown op " + op);
    });

    // ---------------------------------------------------------------- tn_tool.json

    private sealed class ConfTool(Dictionary<string, object?> m) : ITool
    {
        public string Name => S(m, "name");
        public string Description => S(m, "description");
        public IDictionary<string, object?> InputSchema => M(m, "inputSchema") ?? new Dictionary<string, object?>();
        public string Source => S(m, "source") is { Length: > 0 } s ? s : "custom";

        public Task<ToolResult> ExecuteAsync(IDictionary<string, object?> args, ToolContext? ctx = null)
        {
            var res = M(m, "result");
            if (B(res, "panic")) throw new InvalidOperationException("boom");
            if (B(res, "pending")) return Task.FromResult(ToolResult.Pending(new Request { Id = "req-1", Kind = "approval", Prompt = "Need approval" }));
            var outp = S(res, "output");
            if (B(res, "echoArgs")) outp = Bridge.CompactJson(args);
            if (B(res, "echoCallId")) outp = ctx?.CallId ?? "";
            var parts = L(res, "parts").Select(x => x as Dictionary<string, object?>)
                .Select(p => new ContentPart { Type = S(p, "type"), MimeType = S(p, "mimeType"), Data = S(p, "dataBase64"), Name = S(p, "name") }).ToList();
            return Task.FromResult(new ToolResult(outp, B(res, "isError"), null, parts.Count > 0 ? parts : null));
        }
    }

    private static Func<RunInfo?, LlmClient.Hooks?> ConfHooks(Dictionary<string, object?>? h)
    {
        if (h == null) return _ => null;
        var hooks = new LlmClient.Hooks();
        if (M(h, "beforeTool") is { } bt)
            hooks.BeforeTool = ev =>
            {
                if (S(bt, "error") is { Length: > 0 } e) throw new InvalidOperationException(e);
                if (B(bt, "describe"))
                    return LlmClient.ToolOverride.WithResult(ToolResult.Ok($"BeforeTool name={ev.Name} id={ev.Id} parent={ev.ParentId} args={Bridge.CompactJson(ev.Args)}"));
                if (M(bt, "result") is { } r) return LlmClient.ToolOverride.WithResult(new ToolResult(S(r, "output"), B(r, "isError")));
                if (M(bt, "args") is { } a) return LlmClient.ToolOverride.WithArgs(a);
                return null;
            };
        if (M(h, "afterTool") is { } at)
            hooks.AfterTool = ev =>
            {
                if (S(at, "error") is { Length: > 0 } e) throw new InvalidOperationException(e);
                if (S(at, "output") is { Length: > 0 } o) return LlmClient.ToolOverride.WithResult(ToolResult.Ok(o));
                return null;
            };
        return _ => hooks;
    }

    private const string RunToken = "abcdef01";

    private static object? Dispatch(Dictionary<string, object?> input)
    {
        var tools = L(input, "tools").Select(x => (ITool)new ConfTool((Dictionary<string, object?>)x!)).ToList();
        var tk = Toolkit.CreateAsync(new Toolkit.Options { Builtins = false }).GetAwaiter().GetResult();
        tk.Register(tools.ToArray());
        var state = Path.GetFullPath(Directory.CreateTempSubdirectory("fh-conf-state-").FullName);
        try
        {
            var st = new FreehandHarness.RunState(Adapter(new FreehandHarness.Options())) { Dir = state };
            long seq = 0;
            var b = Bridge.ForDispatchTest(state, () => ++seq, ConfHooks(M(input, "hooks")), B(input, "bridgeClosed"));
            b.RegisterForTest(RunToken, new ToolSet(tk, tools), S(input, "parent"), st.SaveToolParts);
            var body = S(input, "bodyRaw");
            if (body == "")
            {
                var req = M(input, "request");
                var run = S(req, "run") == "" ? RunToken : S(req, "run");
                body = "{\"op\":\"" + S(req, "op") + "\",\"parent\":\"" + S(input, "parent") + "\",\"run\":\"" + run + "\"";
                body += ",\"name\":\"" + S(req, "name") + "\"";
                if (req != null && req.TryGetValue("args", out var av) && av is string a) body += ",\"args\":" + a;
                body += "}";
            }
            var (_, status, outp) = b.Dispatch(Encoding.UTF8.GetBytes(body)).GetAwaiter().GetResult();
            var code = 0;
            var stream = "stdout";
            if (status == "err") code = 1;
            else if (status.StartsWith("exit ", StringComparison.Ordinal)) { code = int.Parse(status[5..]); stream = "stderr"; }
            return Norm(new Dictionary<string, object?> { ["status"] = status, ["exitCode"] = (long)code, ["stream"] = stream, ["output"] = outp.Replace(state, "{STATE}") });
        }
        finally { Directory.Delete(state, true); }
    }

    private static object? ScriptRun(Dictionary<string, object?> input)
    {
        var dir = Directory.CreateTempSubdirectory("fh-conf-sh-").FullName;
        try
        {
            var script = Path.Combine(dir, "tn-tool");
            File.WriteAllText(script, TnToolScript.Text, new UTF8Encoding(false));
            File.SetUnixFileMode(script, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            var bridgeDir = Path.Combine(dir, "bridge");
            Directory.CreateDirectory(bridgeDir);
            var psi = new ProcessStartInfo("sh") { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
            psi.Environment.Clear();
            psi.Environment["PATH"] = Environment.GetEnvironmentVariable("PATH") ?? "";
            switch (S(input, "bridge"))
            {
                case "fifo":
                    var mk = Process.Start(new ProcessStartInfo("mkfifo", Path.Combine(bridgeDir, "req")) { UseShellExecute = false })!;
                    mk.WaitForExit();
                    psi.Environment["TOOLNEXUS_BRIDGE"] = bridgeDir;
                    break;
                case "nofifo": psi.Environment["TOOLNEXUS_BRIDGE"] = bridgeDir; break;
            }
            psi.ArgumentList.Add(script);
            foreach (var a in Strs(input, "args")) psi.ArgumentList.Add(a);
            using var p = Process.Start(psi)!;
            var so = p.StandardOutput.ReadToEndAsync();
            var se = p.StandardError.ReadToEndAsync();
            p.WaitForExit();
            return new Dictionary<string, object?> { ["exitCode"] = (long)p.ExitCode, ["stdout"] = so.GetAwaiter().GetResult(), ["stderr"] = se.GetAwaiter().GetResult() };
        }
        finally { Directory.Delete(dir, true); }
    }

    [Fact]
    public void TnTool() => Run("tn_tool.json", 64, (op, input) => op switch
    {
        "script" => TnToolScript.Text,
        "usage" => Bridge.UsageLine,
        "list_desc" => Bridge.ListDesc(S(input, "description")),
        "dispatch" => Dispatch(input),
        "script_run" => ScriptRun(input),
        _ => throw new InvalidOperationException("unknown op " + op),
    });

    // ---------------------------------------------------------------- transcript.json and meter.json

    private static object? Session(Dictionary<string, object?> input)
    {
        var ctxIn = M(input, "context");
        using var _pin = PinWorld(S(ctxIn, "os"), S(ctxIn, "date"), S(ctxIn, "gitRoot"));
        var cwd = Path.GetFullPath(Directory.CreateTempSubdirectory("fh-conf-cwd-").FullName);
        var state = Path.GetFullPath(Directory.CreateTempSubdirectory("fh-conf-state-").FullName);
        var oldRun = RunInfo.Set(null);
        try
        {
            string Subst(string s) => s.Replace("{CWD}", cwd, StringComparison.Ordinal).Replace("{STATE}", state, StringComparison.Ordinal);
            object? SubstTree(object? v) => v switch
            {
                string s => Subst(s),
                List<object?> l => l.Select(SubstTree).ToList(),
                Dictionary<string, object?> d => d.ToDictionary(kv => Subst(kv.Key), kv => SubstTree(kv.Value)),
                _ => v,
            };
            input = (Dictionary<string, object?>)SubstTree(input)!;
            ctxIn = M(input, "context");
            foreach (var (name, v) in M(input, "files") ?? new())
                File.WriteAllBytes(Path.Combine(cwd, name), Convert.FromBase64String(S((Dictionary<string, object?>)v!, "base64")));
            var style = S(input, "style") == "" ? "openai" : S(input, "style");
            var ov = M(input, "options");
            double? curCost = null;
            var edits = new List<object?>();
            var o = new FreehandHarness.Options
            {
                StateDir = state, Dir = cwd, NoMeter = B(ov, "noMeter"), ContextWindow = I(ov, "contextWindow"), ImageMaxBytes = I(ov, "imageMaxBytes"),
                KeepHistoryTool = B(ov, "keepHistoryTool"),
                OnTranscriptEdit = e => edits.Add(new Dictionary<string, object?>
                {
                    ["turn"] = (long)e.Turn, ["when"] = e.When, ["itemsBefore"] = (long)e.ItemsBefore, ["itemsAfter"] = (long)e.ItemsAfter, ["result"] = e.Result, ["reason"] = e.Reason,
                }),
            };
            if (B(ov, "cost")) o.Cost = _ => curCost;
            var shell = S(ctxIn, "shell") == "" ? "bash" : S(ctxIn, "shell");
            var a = Adapter(o, shell, "-lc");
            var hooks = a.Hooks()!;
            var t0 = FreehandHarness.Now();
            var n = 0;
            RunInfo ri = null!;
            FreehandHarness.RunState st = null!;
            void Attach()
            {
                ri = new RunInfo("conf-run-" + (++n), "", style, null);
                st = a.AttachRunForTest(ri, InfoOf(ctxIn))!;
                lock (st.Mu) st.Start = t0;
                RunInfo.Set(ri);
            }
            Attach();
            var results = new List<object?>();
            var lines = new List<object?>();
            foreach (var sv in L(input, "steps"))
            {
                var step = (Dictionary<string, object?>)sv!;
                edits.Clear();
                var res = new Dictionary<string, object?>();
                var at = t0.AddMilliseconds(I(step, "elapsedMs"));
                FreehandHarness.Now = () => at;
                switch (S(step, "do"))
                {
                    case "sync":
                        var msgs = L(step, "messages");
                        if (S(step, "when") == "after-round") hooks.AfterRound!(new LlmClient.AfterRoundEvent(I(step, "turn"), false, "", msgs));
                        else if (hooks.BeforeLLM!(new LlmClient.BeforeLLMEvent(msgs, new(), "", I(step, "turn"))) is { } lo) res["send"] = Plain(lo.Send);
                        break;
                    case "usage":
                        var u = M(step, "usage");
                        curCost = step.TryGetValue("cost", out var cv) && cv is double or long ? Convert.ToDouble(cv) : null;
                        hooks.AfterLLM!(new LlmClient.AfterLLMEvent(new(), "m", 0, new LlmClient.Usage { PromptTokens = I(u, "prompt"), CompletionTokens = I(u, "completion"), CacheReadTokens = I(u, "cacheRead"), CacheWriteTokens = I(u, "cacheWrite") }));
                        string line;
                        lock (st.Mu) line = st.Pending?.Line ?? "";
                        res["line"] = line;
                        lines.Add(line);
                        break;
                    case "edit":
                        var raw = step.TryGetValue("file", out var fv) && fv is string fs ? fs : Json.Pretty(fv);
                        File.WriteAllText(Path.Combine(state, "transcript.json"), raw);
                        break;
                    case "rejected":
                        var rj = a.OnRejected(new RejectedEvent(0, I(step, "status"), S(step, "body"), new()));
                        res["retried"] = rj != null;
                        if (rj != null) res["send"] = Plain(rj.Send);
                        break;
                    case "newrun":
                        a.EndRunForTest(ri, st);
                        Attach();
                        break;
                    default: throw new InvalidOperationException("unknown step " + S(step, "do"));
                }
                var tp = Path.Combine(state, "transcript.json");
                if (File.Exists(tp))
                {
                    try { res["items"] = Json.FromElement(JsonDocument.Parse(File.ReadAllText(tp)).RootElement) is Dictionary<string, object?> tf && tf.TryGetValue("items", out var its) ? its : null; }
                    catch (JsonException) { res["items"] = "<not JSON>"; }
                }
                var blobDir = Path.Combine(state, "blobs");
                if (Directory.Exists(blobDir))
                {
                    var blobs = new DirectoryInfo(blobDir).GetFiles().OrderBy(f => f.Name, StringComparer.Ordinal).Select(f => (object?)new Dictionary<string, object?> { ["name"] = f.Name, ["bytes"] = f.Length }).ToList();
                    if (blobs.Count > 0) res["blobs"] = blobs;
                }
                if (edits.Count > 0) res["edits"] = edits.ToList();
                var json = JsonSerializer.Serialize(Norm(Plain(res)));
                json = json.Replace(JsonSerializer.Serialize(cwd)[1..^1], "{CWD}", StringComparison.Ordinal).Replace(JsonSerializer.Serialize(state)[1..^1], "{STATE}", StringComparison.Ordinal);
                results.Add(Json.FromElement(JsonDocument.Parse(json).RootElement));
            }
            a.EndRunForTest(ri, st);
            return S(input, "project") == "lines" ? lines : results;
        }
        finally
        {
            RunInfo.Set(oldRun);
            try { Directory.Delete(cwd, true); } catch { /* best effort */ }
            try { Directory.Delete(state, true); } catch { /* best effort */ }
        }
    }

    [Fact]
    public void Transcript() => Run("transcript.json", 61, (_, input) => Session(input));

    [Fact]
    public void Meter() => Run("meter.json", 29, (op, input) =>
    {
        if (op == "session_lines") return Session(input);
        var cost = input.TryGetValue("cost", out var c) && c is double or long ? (double?)Convert.ToDouble(c) : null;
        var ev = M(input, "event");
        var me = ev == null ? null : new MetricEvent
        {
            Event = "llm", Status = "ok", PromptTokens = I(ev, "prompt"), CompletionTokens = I(ev, "completion"), CacheReadTokens = I(ev, "cacheRead"),
            CacheWriteTokens = I(ev, "cacheWrite"), CacheHitShare = ev != null && ev.TryGetValue("cacheHitShare", out var sh) && sh is double or long ? Convert.ToDouble(sh) : 0,
        };
        return FreehandHarness.KeepMeterLine(cost, B(input, "costUnknown"), me);
    });
}

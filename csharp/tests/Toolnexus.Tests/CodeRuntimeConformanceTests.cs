using System.Diagnostics;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Toolnexus.CodeRuntime;

namespace Toolnexus.Tests;

/// <summary>Replays conformance/code-runtime/cases (protocol v1, SPEC §8D.2) against the driver this port embeds, through
/// the same EngineChannel the host uses, on every engine installed here. The cases are language-neutral JSON; this is
/// the C# twin of conformance/code-runtime/run.mjs.</summary>
public class CodeRuntimeConformanceTests
{
    public static IEnumerable<object[]> Rows()
    {
        var root = HX.RepoRoot();
        var files = root == null ? Array.Empty<string>() : Directory.GetFiles(Path.Combine(root, "conformance", "code-runtime", "cases"), "*.json").OrderBy(f => f, StringComparer.Ordinal).ToArray();
        var any = false;
        foreach (var eng in new[] { "node", "bun" })
        {
            if (!HX.Have(eng)) continue;
            foreach (var f in files) { any = true; yield return new object[] { eng, Path.GetFileNameWithoutExtension(f) }; }
        }
        if (!any) yield return new object[] { "none", "none" };
    }

    [Fact]
    public void Driver_IsByteIdenticalToTheCanonicalFile()
    {
        var root = HX.RepoRoot();
        if (root == null) return;
        var canon = File.ReadAllBytes(Path.Combine(root, "conformance", "code-runtime", "driver.mjs"));
        var sha = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(canon)).ToLowerInvariant();
        Assert.Equal(sha, Driver.Sha256());
        Assert.True(canon.AsSpan().SequenceEqual(Driver.Source()));
    }

    [Fact]
    public void Driver_Ensure_WritesByHashAndReusesIt()
    {
        var dir = HX.TempDir();
        try
        {
            var p = Driver.Ensure(dir);
            Assert.Contains(Driver.Sha256(), Path.GetFileName(p));
            Assert.True(File.ReadAllBytes(p).AsSpan().SequenceEqual(Driver.Source()));
            Assert.Equal(p, Driver.Ensure(dir));
        }
        finally { Directory.Delete(dir, true); }
    }

    [Theory]
    [MemberData(nameof(Rows))]
    public async Task Case(string engine, string name)
    {
        if (engine == "none") return; // neither node nor bun installed: nothing to replay
        var root = HX.RepoRoot()!;
        var kase = JsonNode.Parse(File.ReadAllText(Path.Combine(root, "conformance", "code-runtime", "cases", name + ".json")))!.AsObject();
        var dir = HX.TempDir();
        try
        {
            var err = kase["kind"]?.GetValue<string>() == "orphan" ? await Orphan(engine, dir) : await Play(engine, Driver.Ensure(dir), kase);
            Assert.True(err == null, name + " on " + engine + ": " + err);
        }
        finally { try { Directory.Delete(dir, true); } catch { /* engine may still hold it */ } }
    }

    // child exits when its host is SIGKILLed: the host here is the real C# fixture, which opens a real session.
    private static async Task<string?> Orphan(string engine, string dir)
    {
        var dll = Path.Combine(AppContext.BaseDirectory, "FakeCodeHost.dll");
        var psi = new ProcessStartInfo("dotnet") { RedirectStandardOutput = true, UseShellExecute = false };
        psi.ArgumentList.Add(dll); psi.ArgumentList.Add(engine); psi.ArgumentList.Add(dir);
        using var host = Process.Start(psi)!;
        var pid = int.Parse((await host.StandardOutput.ReadLineAsync())!.Trim());
        await Task.Delay(300);
        host.Kill(true);
        host.WaitForExit();
        if (HX.WaitDead(pid, TimeSpan.FromSeconds(3))) return null;
        Native.ForceKill(pid);
        return "driver child " + pid + " survived its host being killed";
    }

    private static string? Match(JsonNode? exp, JsonNode? act, string path = "$")
    {
        if (exp is JsonObject eo)
        {
            if (eo.ContainsKey("$any")) return act == null ? path + ": expected a value" : null;
            if (eo.ContainsKey("$absent")) return act == null ? null : path + ": expected absent, got " + act.ToJsonString();
            if (eo["$re"] is JsonNode re) return act is JsonValue av && av.TryGetValue(out string? s) && Regex.IsMatch(s ?? "", re.GetValue<string>()) ? null : path + ": " + act?.ToJsonString() + " !~ /" + re + "/";
            if (eo["$type"] is JsonNode ty)
            {
                var want = ty.GetValue<string>();
                var got = act switch { null => "undefined", JsonObject => "object", JsonArray => "object", JsonValue v when v.TryGetValue(out string? _) => "string", JsonValue v when v.TryGetValue(out bool _) => "boolean", _ => "number" };
                return got == want ? null : path + ": type " + got + " != " + want;
            }
            if (act is not JsonObject ao) return path + ": expected object, got " + act?.ToJsonString();
            foreach (var kv in eo) { var e = Match(kv.Value, ao[kv.Key], path + "." + kv.Key); if (e != null) return e; }
            return null;
        }
        if (exp is JsonArray ea)
        {
            if (act is not JsonArray aa || aa.Count != ea.Count) return path + ": expected array of " + ea.Count + ", got " + act?.ToJsonString();
            for (var i = 0; i < ea.Count; i++) { var e = Match(ea[i], aa[i], path + "[" + i + "]"); if (e != null) return e; }
            return null;
        }
        return Norm(exp) == Norm(act) ? null : path + ": expected " + exp?.ToJsonString() + ", got " + act?.ToJsonString();
    }

    private static string Norm(JsonNode? n) => n == null ? "undefined" : n.ToJsonString();

    private sealed class Harness
    {
        public EngineChannel Ch = null!;
        public readonly List<JsonNode> Calls = new();
        public readonly List<string> Logs = new();
        public JsonObject Stubs = new();
        public bool Exited => Ch.Exited.IsCompleted;
    }

    private static async Task<string?> Play(string engine, string driver, JsonObject kase)
    {
        var h = new Harness { Stubs = kase["stubs"] as JsonObject ?? new JsonObject() };
        h.Ch = EngineChannel.Start(engine, new[] { driver });
        h.Ch.OnLog = (_, t) => { lock (h.Logs) h.Logs.Add(t); };
        h.Ch.OnCall = c =>
        {
            lock (h.Calls) h.Calls.Add(c.DeepClone());
            var name = c["name"]!.GetValue<string>();
            var st = h.Stubs[name] as JsonObject ?? new JsonObject { ["echo"] = true };
            var args = c["args"];
            void Reply()
            {
                if (h.Exited) return;
                var msg = new JsonObject { ["id"] = c["id"]!.DeepClone() };
                if (st["error"] != null) { msg["ok"] = false; msg["error"] = st["error"]!.DeepClone(); }
                else if (st["echo"] != null && st["echo"]!.GetValue<bool>()) { msg["ok"] = true; msg["result"] = args?.DeepClone(); }
                else if (st["format"] != null)
                {
                    var f = st["format"]!.GetValue<string>();
                    msg["ok"] = true;
                    msg["result"] = Regex.Replace(f, @"\{(\w+)\}", m => (args as JsonObject)?[m.Groups[1].Value]?.ToString() ?? "undefined");
                }
                else { msg["ok"] = true; msg["result"] = st["result"]?.DeepClone(); }
                try { h.Ch.Write(new JsonObject { ["callResult"] = msg }); } catch { /* gone */ }
            }
            if (st["delay_ms"] is JsonNode d) _ = Task.Delay(d.GetValue<int>()).ContinueWith(_ => Reply());
            else Reply();
        };
        var bg = new Dictionary<string, Task<JsonObject?>>();
        async Task<JsonObject?> Send(string method, JsonNode? p, int ms = 4000)
        {
            var (reply, id) = h.Ch.Send(method, p?.DeepClone() as JsonObject);
            var done = await Task.WhenAny(reply, Task.Delay(ms));
            if (done != reply) { h.Ch.DropWait(id); return null; }
            return await reply;
        }
        try
        {
            if (kase["setup"] == null || kase["setup"]!.GetValue<bool>())
            {
                await Send("create", new JsonObject { ["operations"] = kase["ops"]?.DeepClone() ?? new JsonArray(), ["limits"] = kase["limits"]?.DeepClone() });
                foreach (var s in (kase["sessions"] as JsonArray)?.Select(x => x!.GetValue<string>()) ?? new[] { "s1" })
                    await Send("session.open", new JsonObject { ["session"] = s });
            }
            var steps = kase["steps"]!.AsArray();
            for (var n = 0; n < steps.Count; n++)
            {
                var st = steps[n]!.AsObject();
                var at = "step " + (n + 1) + (st["label"] != null ? " (" + st["label"] + ")" : "") + ": ";
                if (st["req"] is JsonObject req)
                {
                    var ms = st["timeout_ms"]?.GetValue<int>() ?? 4000;
                    var t = Send(req["method"]!.GetValue<string>(), req["params"], ms);
                    if (st["async"] != null) { bg[st["async"]!.GetValue<string>()] = t; continue; }
                    var r = await t;
                    if (st["expect_no_reply"] != null) { if (r != null) return at + "expected no reply, got " + r.ToJsonString(); continue; }
                    if (r == null) return at + "no reply within " + ms + "ms";
                    var e = Match(st["expect"], r); if (e != null) return at + e + "  reply=" + r.ToJsonString();
                }
                else if (st["await"] != null)
                {
                    var r = await bg[st["await"]!.GetValue<string>()];
                    if (r == null) return at + "no reply";
                    var e = Match(st["expect"], r); if (e != null) return at + e + "  reply=" + r.ToJsonString();
                }
                else if (st["sleep_ms"] != null) await Task.Delay(st["sleep_ms"]!.GetValue<int>());
                else if (st["expect_calls_include"] is JsonArray inc)
                {
                    foreach (var c in inc) { bool ok; lock (h.Calls) ok = h.Calls.Any(x => Match(c, x) == null); if (!ok) return at + "no call matches " + c!.ToJsonString(); }
                }
                else if (st["expect_calls_exclude"] is JsonArray exc)
                {
                    foreach (var c in exc) { bool bad; lock (h.Calls) bad = h.Calls.Any(x => Match(c, x) == null); if (bad) return at + "unexpected call " + c!.ToJsonString(); }
                }
                else if (st["expect_calls"] != null) { JsonArray a; lock (h.Calls) a = new JsonArray(h.Calls.Select(x => x.DeepClone()).ToArray()); var e = Match(st["expect_calls"], a); if (e != null) return at + e; }
                else if (st["expect_logs"] != null) { JsonArray a; lock (h.Logs) a = new JsonArray(h.Logs.Select(x => (JsonNode)JsonValue.Create(x)!).ToArray()); var e = Match(st["expect_logs"], a); if (e != null) return at + e; }
                else if (st["expect_logs_include"] is JsonArray li) { foreach (var l in li) { bool ok; lock (h.Logs) ok = h.Logs.Contains(l!.GetValue<string>()); if (!ok) return at + "log " + l.ToJsonString() + " missing"; } }
                else if (st["expect_logs_exclude"] is JsonArray lx) { foreach (var l in lx) { bool bad; lock (h.Logs) bad = h.Logs.Contains(l!.GetValue<string>()); if (bad) return at + "unexpected log " + l.ToJsonString(); } }
                else if (st["stdin_close"] != null)
                {
                    h.Ch.CloseStdin();
                    await Task.WhenAny(h.Ch.Exited, Task.Delay(st["exit_within_ms"]?.GetValue<int>() ?? 1500));
                    if (!h.Exited) return at + "driver still running after stdin closed";
                }
                else return at + "unknown step";
            }
            return null;
        }
        finally { h.Ch.Kill(); }
    }
}

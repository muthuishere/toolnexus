using System.Diagnostics;
using System.Text;
using System.Text.RegularExpressions;

namespace Toolnexus.Harness;

public sealed partial class FreehandHarness
{
    private static Dictionary<string, object?> BashSchema() => new()
    {
        ["type"] = "object",
        ["required"] = new List<object?> { "command" },
        ["properties"] = new Dictionary<string, object?>
        {
            ["command"] = new Dictionary<string, object?> { ["type"] = "string", ["description"] = "the command line, run by bash -lc" },
            ["timeout_s"] = new Dictionary<string, object?> { ["type"] = "integer", ["description"] = "seconds before the command is killed (default 120)" },
        },
    };

    /// <summary>The bash tool of the default surface: output, then one newline, then <c>[exit RC, S.Ss]</c>; the middle cut at
    /// the output cap; the full output in <c>outputs/</c>; tn-tool reachable through the bridge.</summary>
    internal ITool BashTool(Bridge? br, ToolSet? set, ToolHints? hints)
        => new CustomTool("bash", BashDescription, BashSchema(), hints, async (args, tc) =>
        {
            var secs = _o.DefaultTimeoutS <= 0 ? DefaultTimeoutS : _o.DefaultTimeoutS;
            if (NumberArg(args, "timeout_s") is { } v && v > 0) secs = (int)v;
            else if (NumberArg(args, "timeout_seconds") is { } v2 && v2 > 0) secs = (int)v2;
            var parent = tc?.CancellationToken ?? default;
            var run = RunInfo.Current;
            var st = RunFor(run);
            var command = args.TryGetValue("command", out var cv) ? Shared.Str(cv) : "<nil>";
            var env = new Dictionary<string, string>();
            foreach (System.Collections.DictionaryEntry kv in Environment.GetEnvironmentVariables())
                env[(string)kv.Key] = (string?)kv.Value ?? "";
            FilterEnv(env, _o.ExcludeEnv);
            IDisposable? leave = null;
            if (br != null && set != null)
            {
                var callId = tc?.CallId is { Length: > 0 } id ? id : "bash";
                var token = br.Enter(parent, set, callId, run, st != null ? st.SaveToolParts : null, out leave);
                env["TOOLNEXUS_BRIDGE"] = br.Dir;
                env["TOOLNEXUS_CALL_ID"] = callId;
                env["TOOLNEXUS_RUN"] = token;
                env["PATH"] = br.Dir + Path.PathSeparator + (Environment.GetEnvironmentVariable("PATH") ?? "");
                if (PosixShell(_shell[0])) command = "PATH=\"$TOOLNEXUS_BRIDGE:$PATH\"; export PATH; " + command;
            }
            try
            {
                var sw = Stopwatch.StartNew();
                var r = await RunMerged(_shell, _o.Dir, command, env, secs, parent).ConfigureAwait(false);
                var elapsedNs = (long)(sw.Elapsed.TotalMilliseconds * 1_000_000);
                var outFile = st != null ? st.SaveOutput(r.Output) : "";
                if (r.Cancelled) return ToolResult.Error(r.Output + "\n[cancelled]");
                return ToolResult.Ok(BashResult(r.Output, MaxChars(), outFile, r.TimedOut, secs, r.ExitCode, elapsedNs));
            }
            finally { leave?.Dispose(); }
        });

    internal int MaxChars() => _o.ToolOutputMaxChars < 0 ? 0 : _o.ToolOutputMaxChars == 0 ? DefaultToolOutputMaxChars : _o.ToolOutputMaxChars;

    /// <summary>The tool result text: the output cut by <paramref name="limit"/> (0 = no cap), one newline when that body is
    /// not empty, then <c>[exit RC, S.Ss]</c> or, when timed out, <c>[killed after Ts timeout]</c>.</summary>
    internal static string BashResult(string output, int limit, string outFile, bool timedOut, int secs, int code, long elapsedNs)
    {
        var tail = timedOut ? $"[killed after {secs}s timeout]" : $"[exit {code}, {FreehandUtil.Fixed(FreehandUtil.Seconds(elapsedNs), 1)}s]";
        var body = CapOutput(output, limit, outFile);
        if (body != "") body += "\n";
        return body + tail;
    }

    /// <summary>Cuts the middle of <paramref name="output"/> when it is over <paramref name="limit"/> code points: the first
    /// limit/2 and the last limit - limit/2 around a marker naming the file with the full text.</summary>
    internal static string CapOutput(string output, int limit, string file)
    {
        if (limit <= 0) return output;
        var cps = new List<Rune>(output.Length);
        foreach (var r in output.EnumerateRunes()) cps.Add(r);
        var n = cps.Count;
        if (n <= limit) return output;
        var head = limit / 2;
        var tail = limit - limit / 2;
        if (file == "") file = "(not saved)";
        var sb = new StringBuilder();
        for (var i = 0; i < head; i++) sb.Append(cps[i].ToString());
        sb.Append("\n…[").Append(n - limit).Append(" chars truncated; full output: ").Append(file).Append("]…\n");
        for (var i = n - tail; i < n; i++) sb.Append(cps[i].ToString());
        return sb.ToString();
    }

    private static double? NumberArg(IDictionary<string, object?> args, string key)
    {
        if (!args.TryGetValue(key, out var v)) return null;
        if (v is string s) return double.TryParse(s.Trim(), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var d) ? d : null;
        return Shared.Number(v);
    }

    /// <summary>Removes the variables whose name matches one of the glob patterns (path.Match semantics: * ? [..] \).</summary>
    internal static void FilterEnv(Dictionary<string, string> env, IReadOnlyList<string>? patterns)
    {
        if (patterns == null || patterns.Count == 0) return;
        var res = patterns.Select(GlobToRegex).ToList();
        foreach (var k in env.Keys.ToList())
            if (res.Any(re => re.IsMatch(k))) env.Remove(k);
    }

    private static Regex GlobToRegex(string pat)
    {
        var sb = new StringBuilder("^");
        for (var i = 0; i < pat.Length; i++)
        {
            var c = pat[i];
            switch (c)
            {
                case '*': sb.Append("[^/]*"); break;
                case '?': sb.Append("[^/]"); break;
                case '[':
                    var j = pat.IndexOf(']', i + 2 <= pat.Length ? i + 1 : i);
                    if (j < 0) { sb.Append("\\["); break; }
                    var cls = pat[(i + 1)..j];
                    if (cls.StartsWith('^')) cls = "^" + cls[1..];
                    sb.Append('[').Append(cls.Replace("\\", "\\\\")).Append(']');
                    i = j;
                    break;
                case '\\':
                    if (i + 1 < pat.Length) { sb.Append(Regex.Escape(pat[i + 1].ToString())); i++; }
                    break;
                default: sb.Append(Regex.Escape(c.ToString())); break;
            }
        }
        return new Regex(sb.Append('$').ToString(), RegexOptions.CultureInvariant);
    }

    internal sealed record RunOutcome(string Output, int ExitCode, bool TimedOut, bool Cancelled);

    /// <summary>Runs <paramref name="command"/> under the shell with stdout and stderr merged into ONE stream (as a single
    /// pipe does), killing the whole process tree at the timeout or when <paramref name="parent"/> is cancelled.</summary>
    internal static async Task<RunOutcome> RunMerged(string[] shell, string? dir, string command, Dictionary<string, string> env, int secs, CancellationToken parent)
    {
        var merge = !OperatingSystem.IsWindows();
        var psi = new ProcessStartInfo(merge ? "sh" : shell[0])
        {
            RedirectStandardOutput = true, RedirectStandardError = !merge, RedirectStandardInput = true, UseShellExecute = false,
            StandardOutputEncoding = null,
        };
        if (merge)
        {
            psi.ArgumentList.Add("-c");
            psi.ArgumentList.Add("exec \"$@\" 2>&1");
            psi.ArgumentList.Add("sh");
            psi.ArgumentList.Add(shell[0]);
        }
        foreach (var s in shell.Skip(1)) psi.ArgumentList.Add(s);
        psi.ArgumentList.Add(command);
        if (!string.IsNullOrEmpty(dir)) psi.WorkingDirectory = dir;
        psi.Environment.Clear();
        foreach (var (k, v) in env) psi.Environment[k] = v;
        Process p;
        try { p = Process.Start(psi)!; }
        catch { return new RunOutcome("", -1, false, false); }
        using (p)
        {
            try { p.StandardInput.Close(); } catch { /* closed */ }
            var ms = new MemoryStream();
            async Task Pump(Stream s)
            {
                var buf = new byte[8192];
                int n;
                while ((n = await s.ReadAsync(buf, 0, buf.Length).ConfigureAwait(false)) > 0) lock (ms) ms.Write(buf, 0, n);
            }
            var pumps = merge ? Pump(p.StandardOutput.BaseStream) : Task.WhenAll(Pump(p.StandardOutput.BaseStream), Pump(p.StandardError.BaseStream));
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(secs));
            using var both = CancellationTokenSource.CreateLinkedTokenSource(parent, timeout.Token);
            var stopped = false;
            try { await p.WaitForExitAsync(both.Token).ConfigureAwait(false); }
            catch (OperationCanceledException)
            {
                stopped = true;
                try { p.Kill(entireProcessTree: true); } catch { /* gone */ }
                await p.WaitForExitAsync().ConfigureAwait(false);
            }
            await Task.WhenAny(pumps, Task.Delay(2000)).ConfigureAwait(false); // WaitDelay: a leaked background child may hold the pipe
            string text;
            lock (ms) text = Encoding.UTF8.GetString(ms.ToArray());
            var cancelled = stopped && parent.IsCancellationRequested;
            var timedOut = stopped && !parent.IsCancellationRequested && timeout.IsCancellationRequested;
            return new RunOutcome(text, stopped ? -1 : p.ExitCode, timedOut, cancelled);
        }
    }

    // ---------------------------------------------------------------- the 0.32 bash (KeepTools)

    internal static ITool LegacyBashTool(string? dir, string[] shell, ToolHints? hints)
        => new CustomTool("bash", BashLegacyDescription,
            Shared.Schema(new() { ["command"] = Shared.Typ("string"), ["timeout_seconds"] = Shared.Typ("number") }, "command"), hints,
            async (a, tc) =>
            {
                var secs = 120.0;
                if (a.TryGetValue("timeout_seconds", out var t) && Shared.Number(t) is { } v && v > 0) secs = v;
                var parent = tc?.CancellationToken ?? default;
                return await RunShell(shell, dir, a.TryGetValue("command", out var c) ? Shared.Str(c) : "<nil>", secs, parent).ConfigureAwait(false);
            });

    private static async Task<ToolResult> RunShell(string[] shell, string? dir, string command, double secs, CancellationToken parent)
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
        catch (Exception e) { return ToolResult.Ok("\n[exit: " + e.Message + "]"); }
        using (p)
        {
            try { p.StandardInput.Close(); } catch { /* closed */ }
            var sb = new StringBuilder();
            async Task Pump(StreamReader r)
            {
                var buf = new char[4096];
                int n;
                while ((n = await r.ReadAsync(buf, 0, buf.Length).ConfigureAwait(false)) > 0) lock (sb) sb.Append(buf, 0, n);
            }
            var pumps = Task.WhenAll(Pump(p.StandardOutput), Pump(p.StandardError));
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(parent);
            cts.CancelAfter(TimeSpan.FromSeconds(secs));
            var stopped = false;
            try { await p.WaitForExitAsync(cts.Token).ConfigureAwait(false); }
            catch (OperationCanceledException)
            {
                stopped = true;
                // the whole tree: a plain kill of the shell would leave sleep holding the pipes
                try { p.Kill(entireProcessTree: true); } catch { /* gone */ }
                await p.WaitForExitAsync().ConfigureAwait(false);
            }
            await Task.WhenAny(pumps, Task.Delay(2000)).ConfigureAwait(false);
            string text; lock (sb) text = sb.ToString();
            if (stopped) return parent.IsCancellationRequested ? ToolResult.Error(text + "\n[cancelled]") : ToolResult.Ok(text + "\n[exit: signal: killed]");
            if (p.ExitCode != 0) return ToolResult.Ok(text + "\n[exit: exit status " + p.ExitCode + "]");
            return ToolResult.Ok(text);
        }
    }

    private string WorkDir()
    {
        var d = string.IsNullOrEmpty(_o.Dir) ? Directory.GetCurrentDirectory() : _o.Dir!;
        try { return Path.GetFullPath(d); } catch { return d; }
    }
}

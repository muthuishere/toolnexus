package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.RunInfo;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.harness.FnTool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** The freehand bash tool (SPEC 8D): one shell tool, a tail line, the output cap and the saved full output. */
final class Bash {
    private Bash() {}

    static final String DESCRIPTION = "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later.";

    static final int DEFAULT_TIMEOUT_S = 120;
    static final int DEFAULT_TOOL_OUTPUT_MAX_CHARS = 40000;

    /** The tool. {@code br}/{@code set} may be null (no bridge); {@code st} may be null (no state directory). */
    static Tool tool(FreehandHarness a, Bridge br, Bridge.ToolSet set, RunState st, io.github.muthuishere.toolnexus.ToolHints hints, RunInfo ri) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("command", Map.of("type", "string", "description", "the command line, run by bash -lc"));
        props.put("timeout_s", Map.of("type", "integer", "description", "seconds before the command is killed (default 120)"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("command"));
        schema.put("properties", props);
        return new FnTool("bash", DESCRIPTION, schema, hints, (args, ctx) -> run(a, br, set, st, ri, args, ctx));
    }

    private static ToolResult run(FreehandHarness a, Bridge br, Bridge.ToolSet set, RunState st, RunInfo ri, Map<String, Object> args, ToolContext tc) {
        int secs = a.options().defaultTimeoutS > 0 ? a.options().defaultTimeoutS : DEFAULT_TIMEOUT_S;
        Double v = number(args, "timeout_s");
        if (v != null && v > 0) {
            secs = (int) (double) v;
        } else if ((v = number(args, "timeout_seconds")) != null && v > 0) {
            secs = (int) (double) v;
        }
        Object c = args.get("command");
        String command = c instanceof String s ? s : String.valueOf(c);
        List<String> shell = a.shell();
        ProcessBuilder pb = new ProcessBuilder();
        Map<String, String> env = pb.environment();
        env.clear();
        for (Map.Entry<String, String> e : System.getenv().entrySet()) {
            if (!excluded(e.getKey(), a.options().excludeEnv)) env.put(e.getKey(), e.getValue());
        }
        final Bridge.Entry entry;
        if (br != null && set != null) {
            String callId = tc != null && !tc.callId().isEmpty() ? tc.callId() : "bash";
            entry = br.enter(set, callId, st == null ? null : st::saveToolParts, ri);
            env.put("TOOLNEXUS_BRIDGE", br.dir());
            env.put("TOOLNEXUS_CALL_ID", callId);
            env.put("TOOLNEXUS_RUN", entry.token());
            String path = System.getenv("PATH");
            env.put("PATH", br.dir() + File.pathSeparator + (path == null ? "" : path));
            if (posixShell(shell.get(0))) command = "PATH=\"$TOOLNEXUS_BRIDGE:$PATH\"; export PATH; " + command;
        } else {
            entry = null;
        }
        try {
            List<String> cmd = new ArrayList<>(shell);
            cmd.add(command);
            pb.command(cmd).redirectErrorStream(true);
            String dir = a.options().dir;
            if (dir != null && !dir.isEmpty()) pb.directory(new File(dir));
            long t0 = System.nanoTime();
            Process p;
            try {
                p = pb.start();
            } catch (IOException e) {
                return ToolResult.ok(bashResult("", a.maxChars(), "", false, secs, -1, 0));
            }
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
                // nothing to feed it
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] b = new byte[8192];
                try (var in = p.getInputStream()) {
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (buf) {
                            buf.write(b, 0, n);
                        }
                    }
                } catch (IOException ignored) {
                    // the pipe closed under us
                }
            }, "freehand-bash-out");
            reader.setDaemon(true);
            reader.start();
            long deadline = t0 + secs * 1_000_000_000L;
            boolean cancelled = false, timedOut = false, interrupted = false;
            while (true) {
                try {
                    if (p.waitFor(25, TimeUnit.MILLISECONDS)) break;
                } catch (InterruptedException e) {
                    cancelled = interrupted = true;
                    killTree(p);
                    break;
                }
                if ((tc != null && tc.isCancelled()) || (ri != null && ri.ended())) {
                    cancelled = true;
                    killTree(p);
                    break;
                }
                if (System.nanoTime() >= deadline) {
                    timedOut = true;
                    killTree(p);
                    break;
                }
            }
            try {
                reader.join(2000);
                if (!p.waitFor(2, TimeUnit.SECONDS)) killTree(p);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (interrupted) Thread.currentThread().interrupt();
            long elapsedNanos = System.nanoTime() - t0;
            byte[] raw;
            synchronized (buf) {
                raw = buf.toByteArray();
            }
            String out = new String(raw, StandardCharsets.UTF_8);
            String outFile = st == null ? "" : st.saveOutput(raw);
            if (cancelled) return ToolResult.error(out + "\n[cancelled]");
            int code = p.isAlive() ? -1 : p.exitValue();
            return ToolResult.ok(bashResult(out, a.maxChars(), outFile, timedOut, secs, code, elapsedNanos / 1_000_000L));
        } finally {
            if (entry != null) entry.leave();
        }
    }

    /** Kills the shell and every process it started (Java cannot set a process group, so the descendants are walked). */
    static void killTree(Process p) {
        List<ProcessHandle> kids = p.descendants().toList();
        for (ProcessHandle h : kids) h.destroyForcibly();
        p.destroyForcibly();
    }

    /**
     * The bash tool's result text: the output cut by the cap, exactly one newline after a non-empty body (so
     * everything before the last "\n" is the output byte for byte), then the tail line.
     */
    static String bashResult(String out, int limit, String outFile, boolean timedOut, int secs, int code, long elapsedMs) {
        String tail = "[exit " + code + ", " + GoJson.fixed(seconds(elapsedMs), 1) + "s]";
        if (timedOut) tail = "[killed after " + secs + "s timeout]";
        String body = capOutput(out, limit, outFile);
        if (!body.isEmpty()) body += "\n";
        return body + tail;
    }

    /** Go's {@code Duration.Seconds()} of whole milliseconds. */
    private static double seconds(long ms) {
        long nanos = ms * 1_000_000L;
        return (double) (nanos / 1_000_000_000L) + (double) (nanos % 1_000_000_000L) / 1e9;
    }

    /** limit 0 = no cap (the caller maps the option). */
    static String capOutput(String out, int limit, String file) {
        if (limit <= 0) return out;
        int n = out.codePointCount(0, out.length());
        if (n <= limit) return out;
        int head = limit / 2, tail = limit - limit / 2;
        if (file == null || file.isEmpty()) file = "(not saved)";
        int headEnd = out.offsetByCodePoints(0, head);
        int tailStart = out.offsetByCodePoints(0, n - tail);
        return out.substring(0, headEnd) + "\n…[" + (n - limit) + " chars truncated; full output: " + file + "]…\n" + out.substring(tailStart);
    }

    static Double number(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    static boolean posixShell(String prog) {
        String base = new File(prog).getName();
        return switch (base) {
            case "bash", "sh", "dash", "zsh", "ksh", "ash", "busybox" -> true;
            default -> false;
        };
    }

    /** True when the name matches one of the glob patterns (path.Match rules: * ? [class]). */
    static boolean excluded(String name, List<String> patterns) {
        if (patterns == null) return false;
        for (String p : patterns) {
            if (glob(p, name)) return true;
        }
        return false;
    }

    private static boolean glob(String pattern, String name) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            switch (c) {
                case '*' -> re.append("[^/]*");
                case '?' -> re.append("[^/]");
                case '[' -> {
                    int j = pattern.indexOf(']', i + 1);
                    if (j < 0) return false;
                    String cls = pattern.substring(i + 1, j);
                    if (cls.startsWith("^")) cls = "^" + cls.substring(1);
                    re.append('[').append(cls.replace("\\", "\\\\")).append(']');
                    i = j;
                }
                case '\\' -> {
                    if (i + 1 < pattern.length()) re.append(Pattern.quote(String.valueOf(pattern.charAt(++i))));
                }
                default -> re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        try {
            return Pattern.matches(re.toString(), name);
        } catch (RuntimeException e) {
            return false;
        }
    }
}

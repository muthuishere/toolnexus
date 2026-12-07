package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.Hooks;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.NativeTool;
import io.github.muthuishere.toolnexus.Toolkit;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An OPT-IN client style modelled on Microsoft's FreeHand: a tiny prompt, one shell tool, and a
 * {@code history} tool that lets the model prune its own history. Built only on the public
 * toolnexus API; the core is untouched and nothing here is loaded unless you use it.
 *
 * <p>Trusted mode: automatic compaction and stop-recovery are off; the model manages its own
 * context. A one-time warning is printed to stderr unless {@link Options#acknowledgeTrusted}.
 */
public final class FreehandClient {
    /** Describes only how the runtime works. */
    public static final String PROMPT = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly.";

    static final String WARNING = "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set acknowledgeTrusted to silence.";

    /** Style options. */
    public static final class Options {
        /** Options of the underlying client. systemPrompt and hooks are set by this style. */
        public LlmClient.Options client = new LlmClient.Options();
        /** Interpreter argv prefix, default {@code ["bash", "-lc"]}. */
        public List<String> shell = List.of("bash", "-lc");
        /** Working directory for commands (null = current). */
        public String dir;
        /** Silences the one-time trusted-mode warning. */
        public boolean acknowledgeTrusted;

        public Options client(LlmClient.Options v) { this.client = v; return this; }
        public Options shell(List<String> v) { this.shell = v; return this; }
        public Options dir(String v) { this.dir = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    /** Test seam: re-arm the once-per-process warning. */
    static void resetWarnedForTest() { WARNED.set(false); }

    private final LlmClient client;
    private final Toolkit toolkit;

    private FreehandClient(LlmClient client, Toolkit toolkit) {
        this.client = client;
        this.toolkit = toolkit;
    }

    public static FreehandClient create(Options o) {
        if (!o.acknowledgeTrusted && WARNED.compareAndSet(false, true)) {
            System.err.println(WARNING);
        }
        List<String> shell = o.shell == null || o.shell.isEmpty() ? List.of("bash", "-lc") : o.shell;
        AtomicBoolean pruned = new AtomicBoolean();
        Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false));

        Map<String, Object> bashProps = new LinkedHashMap<>();
        bashProps.put("command", Map.of("type", "string"));
        bashProps.put("timeout_seconds", Map.of("type", "number"));
        Map<String, Object> bashSchema = new LinkedHashMap<>();
        bashSchema.put("type", "object");
        bashSchema.put("required", List.of("command"));
        bashSchema.put("properties", bashProps);

        Map<String, Object> histSchema = new LinkedHashMap<>();
        histSchema.put("type", "object");
        histSchema.put("properties", Map.of("prune", Map.of("type", "boolean")));

        tk.register(
            NativeTool.of("bash", "Run a shell command; returns combined stdout/stderr.", bashSchema,
                a -> runShell(shell, o.dir, a)),
            NativeTool.of("history", "Prune stale tool output from your own context (prune=true).", histSchema,
                a -> {
                    pruned.set(true);
                    return "ok: older tool output will be stubbed";
                }));

        LlmClient.Options co = o.client;
        co.systemPrompt(PROMPT);
        co.hooks(new Hooks().beforeLLM(ev -> {
            if (!pruned.get()) return null;
            List<Object> msgs = ev.messages();
            List<Object> out = new ArrayList<>(msgs.size());
            for (int i = 0; i < msgs.size(); i++) {
                Object m = msgs.get(i);
                if (m instanceof Map<?, ?> mm && "tool".equals(mm.get("role")) && i < msgs.size() - 2) {
                    Map<String, Object> cp = new LinkedHashMap<>();
                    mm.forEach((k, v) -> cp.put(String.valueOf(k), v));
                    cp.put("content", "[pruned by model]");
                    out.add(cp);
                } else {
                    out.add(m);
                }
            }
            return new LlmClient.LLMOverride(out, null);
        }));
        return new FreehandClient(LlmClient.create(co), tk);
    }

    public RunResult run(String prompt) {
        return client.run(prompt, toolkit);
    }

    /** The underlying toolkit (bash + history). */
    public Toolkit toolkit() { return toolkit; }

    private static String runShell(List<String> shell, String dir, Map<String, Object> a) {
        double secs = 120;
        if (a.get("timeout_seconds") instanceof Number n && n.doubleValue() > 0) secs = n.doubleValue();
        List<String> argv = new ArrayList<>(shell);
        argv.add(String.valueOf(a.get("command")));
        ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
        if (dir != null && !dir.isEmpty()) pb.directory(new File(dir));
        try {
            Process p = pb.start();
            p.getOutputStream().close();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    in.transferTo(buf);
                } catch (Exception ignored) { }
            });
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor((long) (secs * 1000), TimeUnit.MILLISECONDS);
            if (!done) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor();
            }
            reader.join(2000);
            String out = buf.toString(StandardCharsets.UTF_8);
            if (!done) return out + "\n[exit: signal: killed]";
            int code = p.exitValue();
            return code == 0 ? out : out + "\n[exit: exit status " + code + "]";
        } catch (Exception e) {
            return "\n[exit: " + e.getMessage() + "]";
        }
    }
}

package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.ClientOverrides;
import io.github.muthuishere.toolnexus.Harness;
import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.coderuntime.Which;
import io.github.muthuishere.toolnexus.harness.FnTool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * An OPT-IN harness style modelled on Microsoft's FreeHand: a short prompt, a shell tool, and a
 * tool that lets the model prune its own history. It is a {@link Harness} adapter: it runs over the
 * HOST's client (HTTP or in-process) and the HOST's toolkit, appends to the host's system prompt,
 * chains after the host's hooks, and registers {@code bash} as a normal toolkit tool so permission
 * rules, beforeTool/afterTool and turn cancellation apply to it.
 *
 * <pre>
 * FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true));
 * client = client.withHarness(h);          // host client, hooks and prompt intact
 * client.run("...", hostToolkit);          // MCP tools and skills stay callable
 * </pre>
 */
public final class FreehandHarness implements Harness {
    /** The text used when {@link Options#hideOtherBuiltins} makes bash the model's only built-in tool (true FreeHand). */
    public static final String PROMPT = "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly.";

    /** The default text: it adds bash and history to whatever else the host provides, so it does not claim bash is the only tool. */
    public static final String ADAPTER_PROMPT = "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly.";

    /** How the freehand prompt joins the host's system prompt. */
    public enum PromptMode {
        /** Puts the freehand prompt after the host's (default). */
        APPEND,
        /** Puts it before the host's. */
        PREPEND,
        /** Discards the host's prompt. Only on explicit opt-in. */
        REPLACE
    }

    /** One model call's usage as the meter sees it. */
    public record MeterUsage(String model, long contextTokens, long promptTokens, long completionTokens,
                             long cacheReadTokens, long cacheWriteTokens, double cacheHitShare) {}

    /** Turns on the per-turn meter line. */
    public static final class MeterOptions {
        /** Prices one call. Return empty when the price is unknown; the line then says "cost n/a" (never 0). */
        public Function<MeterUsage, OptionalDouble> cost;

        public MeterOptions cost(Function<MeterUsage, OptionalDouble> v) { this.cost = v; return this; }
    }

    /** Configures the adapter. */
    public static final class Options {
        /** The working directory of bash ("" = the process's). */
        public String dir = "";
        /** The command prefix the bash tool runs; default {@code ["bash","-lc"]}. Windows is unverified: set e.g. {@code ["cmd","/C"]} yourself. */
        public List<String> shell = List.of();
        /** Silences the one-time trusted-mode warning. It does NOT bypass any gate: bash is a normal tool and every host rule still applies. */
        public boolean acknowledgeTrusted;
        /** Overrides the freehand prompt text; {@link #promptMode} places it (default append). */
        public String prompt = "";
        public PromptMode promptMode = PromptMode.APPEND;
        /** Drops the toolkit's other built-in tools (true FreeHand: one tool). MCP tools, skills and custom tools are kept. */
        public boolean hideOtherBuiltins;
        /** Batches history drops: they are applied at most once per this many model calls (0 = 4; 1 = next call). */
        public int pruneEveryTurns;
        /** Told which ids were actually stubbed when a batch applies. */
        public Consumer<History.PruneEvent> onPrune;
        /** When set, adds one line per turn (context used, cache-hit share, cost) built from the previous call's llm metric event. */
        public MeterOptions meter;
        /** Leaves the host's compaction and stop recovery on (by default freehand turns them off: the model manages its own context). */
        public boolean keepHostCompaction;
        /** Suggested when the host set none; a host maxTurns always wins. */
        public int maxTurns;
        /** The PATH used to find the shell (null = the process's PATH). */
        public String path;

        public Options dir(String v) { this.dir = v; return this; }
        public Options shell(List<String> v) { this.shell = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
        public Options prompt(String v) { this.prompt = v; return this; }
        public Options promptMode(PromptMode v) { this.promptMode = v; return this; }
        public Options hideOtherBuiltins(boolean v) { this.hideOtherBuiltins = v; return this; }
        public Options pruneEveryTurns(int v) { this.pruneEveryTurns = v; return this; }
        public Options onPrune(Consumer<History.PruneEvent> v) { this.onPrune = v; return this; }
        public Options meter(MeterOptions v) { this.meter = v; return this; }
        public Options keepHostCompaction(boolean v) { this.keepHostCompaction = v; return this; }
        public Options maxTurns(int v) { this.maxTurns = v; return this; }
        public Options path(String v) { this.path = v; return this; }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    private final Options o;
    private final List<String> shell;
    private final History history;
    private final LlmClient.Hooks hooks;
    private final Meter meter;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Builds the adapter. Throws {@link ShellMissingException} when the shell is absent. */
    public FreehandHarness(Options o) {
        this.o = o == null ? new Options() : o;
        this.shell = this.o.shell == null || this.o.shell.isEmpty() ? List.of("bash", "-lc") : List.copyOf(this.o.shell);
        if (Which.find(shell.get(0), this.o.path) == null) throw new ShellMissingException(shell.get(0));
        if (!this.o.acknowledgeTrusted && WARNED.compareAndSet(false, true)) {
            System.err.println("toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledgeTrusted to silence.");
        }
        int every = this.o.pruneEveryTurns == 0 ? 4 : this.o.pruneEveryTurns;
        this.history = new History(every, this.o.onPrune);
        List<LlmClient.Hooks> hs = new ArrayList<>();
        hs.add(history.hook());
        if (this.o.meter != null) {
            this.meter = new Meter(this.o.meter.cost);
            hs.add(meter.hook());
        } else {
            this.meter = null;
        }
        this.hooks = Harnesses.chainHooks(hs.toArray(new LlmClient.Hooks[0]));
    }

    /** Registers the {@code freehand} harness in the registry (idempotent). Built-in names also register on first lookup. */
    public static void register() {
        Harnesses.register("freehand", Harness.API, cfg -> {
            if (cfg == null) return new FreehandHarness(new Options());
            if (cfg instanceof Options v) return new FreehandHarness(v);
            throw new IllegalArgumentException("toolnexus/freehand: config must be FreehandHarness.Options, got " + cfg.getClass().getName());
        });
    }

    /** Builds the adapter and layers it on {@code c}: the host's client, hooks and prompt intact. */
    public static LlmClient attach(LlmClient c, Options o) {
        return c.withHarness(new FreehandHarness(o));
    }

    /** The building blocks without an adapter: the bash tool for {@code o} and the history tool of {@code h} (which may be shared with {@code h.hook()}). */
    public static List<Tool> tools(Options o, History h) {
        List<String> sh = o.shell == null || o.shell.isEmpty() ? List.of("bash", "-lc") : o.shell;
        return List.of(bashTool(o.dir, sh), h.tool());
    }

    /** The exported prune hook over {@code h}, for hosts that compose their own harness. */
    public static LlmClient.Hooks historyHook(History h) {
        return h.hook();
    }

    static Tool bashTool(String dir, List<String> shell) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("command", Map.of("type", "string"));
        props.put("timeout_seconds", Map.of("type", "number"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("command"));
        schema.put("properties", props);
        return new FnTool("bash", "Run a shell command; returns combined stdout/stderr.", schema, null,
                (a, ctx) -> runBash(dir, shell, a, ctx));
    }

    /** Runs one command; kills the shell and everything it started when the turn is cancelled, the thread interrupted or the timeout hit. */
    static ToolResult runBash(String dir, List<String> shell, Map<String, Object> a, ToolContext ctx) {
        double secs = 120.0;
        if (a.get("timeout_seconds") instanceof Number n && n.doubleValue() > 0) secs = n.doubleValue();
        List<String> cmd = new ArrayList<>(shell);
        cmd.add(String.valueOf(a.get("command")));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        if (dir != null && !dir.isEmpty()) pb.directory(new File(dir));
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            return ToolResult.ok("\n[exit: " + e.getMessage() + "]");
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            // nothing to feed it
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try {
                p.getInputStream().transferTo(buf);
            } catch (IOException ignored) {
                // the pipe closed under us
            }
        }, "freehand-bash-out");
        reader.setDaemon(true);
        reader.start();
        long deadline = System.nanoTime() + (long) (secs * 1e9);
        boolean cancelled = false;
        boolean timedOut = false;
        boolean interrupted = false;
        while (true) {
            try {
                if (p.waitFor(25, TimeUnit.MILLISECONDS)) break;
            } catch (InterruptedException e) {
                cancelled = true;
                interrupted = true;
                killTree(p);
                break;
            }
            if (ctx != null && ctx.isCancelled()) {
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
            // a surviving grandchild may still hold the pipe: wait a bounded time, then take what we have
            reader.join(2000);
            if (!p.waitFor(2, TimeUnit.SECONDS)) killTree(p);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) Thread.currentThread().interrupt();
        String out;
        synchronized (buf) {
            out = buf.toString(java.nio.charset.StandardCharsets.UTF_8);
        }
        if (cancelled) return ToolResult.error(out + "\n[cancelled]");
        if (timedOut) return ToolResult.ok(out + "\n[exit: timed out after " + (secs == Math.rint(secs) ? String.valueOf((long) secs) : String.valueOf(secs)) + "s]");
        int exit = p.exitValue();
        if (exit != 0) return ToolResult.ok(out + "\n[exit: exit status " + exit + "]");
        return ToolResult.ok(out);
    }

    /** Kills the shell and every process it started (Java cannot set a process group, so the descendants are walked). */
    static void killTree(Process p) {
        List<ProcessHandle> kids = p.descendants().toList();
        for (ProcessHandle h : kids) h.destroyForcibly();
        p.destroyForcibly();
    }

    /**
     * {@code base} (may be null) with bash replacing the builtin bash in place (keeping its hints, so
     * rules keyed on the name still apply) or added when absent, plus history. {@code base} is not modified.
     */
    @Override
    public Toolkit tools(Toolkit base) {
        List<Tool> mine = tools(o, history);
        Tool bash = mine.get(0);
        boolean[] replaced = {false};
        Toolkit out = Toolkit.mapTools(base, t -> {
            if ("bash".equals(t.name())) {
                replaced[0] = true;
                return Tool.withHints(bash, t.hints());
            }
            if (o.hideOtherBuiltins && "builtin".equals(t.source())) return null;
            return t;
        });
        if (!replaced[0]) out.register(bash);
        out.register(mine.get(1));
        return out;
    }

    @Override
    public String prompt(String base) {
        String p = o.prompt;
        if (p == null || p.isEmpty()) p = o.hideOtherBuiltins ? PROMPT : ADAPTER_PROMPT;
        PromptMode mode = o.promptMode == null ? PromptMode.APPEND : o.promptMode;
        if (mode == PromptMode.REPLACE || base == null || base.isEmpty()) return p;
        if (mode == PromptMode.PREPEND) return p + "\n\n" + base;
        return base + "\n\n" + p;
    }

    /** The prune hook, then the meter. */
    @Override
    public LlmClient.Hooks hooks() {
        return hooks;
    }

    @Override
    public ClientOverrides clientOverrides() {
        ClientOverrides ov = new ClientOverrides().disableCompaction(!o.keepHostCompaction)
                .disableStopRecovery(!o.keepHostCompaction).maxTurns(o.maxTurns);
        if (meter != null) ov.onMetric(meter::observe);
        return ov;
    }

    /** Idempotent; holds nothing to release. */
    @Override
    public void close() {
        closed.set(true);
    }

    /** Keeps the previous llm call's usage and renders the one-line meter. */
    static final class Meter {
        private final Function<MeterUsage, OptionalDouble> cost;
        private MeterUsage last;

        Meter(Function<MeterUsage, OptionalDouble> cost) { this.cost = cost; }

        synchronized void observe(LlmClient.MetricEvent ev) {
            if (!(ev instanceof LlmClient.MetricEvent.Llm l) || "error".equals(l.status())) return;
            long ctx;
            if (l.cacheHitShare() > 0 && l.cacheReadTokens() > 0) {
                ctx = Math.round(l.cacheReadTokens() / l.cacheHitShare());
            } else {
                ctx = l.promptTokens() + l.cacheWriteTokens();
            }
            last = new MeterUsage(l.model(), ctx, l.promptTokens(), l.completionTokens(), l.cacheReadTokens(),
                    l.cacheWriteTokens(), l.cacheHitShare());
        }

        synchronized String line() {
            MeterUsage u = last;
            if (u == null) return "";
            String cache = "n/a";
            if (u.cacheReadTokens() + u.cacheWriteTokens() > 0) cache = String.format(java.util.Locale.ROOT, "%.0f%%", u.cacheHitShare() * 100);
            String c = "n/a";
            if (cost != null) {
                OptionalDouble usd = cost.apply(u);
                if (usd != null && usd.isPresent()) c = String.format(java.util.Locale.ROOT, "$%.4f", usd.getAsDouble());
            }
            return "[meter] context " + humanTokens(u.contextTokens()) + " tokens | cache hit " + cache + " | cost " + c;
        }

        static String humanTokens(long n) {
            if (n >= 1000) {
                String s = String.format(java.util.Locale.ROOT, "%.1f", n / 1000.0);
                if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
                return s + "k";
            }
            return String.valueOf(n);
        }

        /** Appends the meter line as a trailing user message of the outgoing request only (never stored), so the cached prefix is untouched. */
        LlmClient.Hooks hook() {
            return new LlmClient.Hooks().beforeLLM(ev -> {
                String line = line();
                if (line.isEmpty()) return null;
                List<Object> out = new ArrayList<>(ev.messages());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("role", "user");
                m.put("content", line);
                out.add(m);
                return new LlmClient.LLMOverride(out, null);
            });
        }
    }
}
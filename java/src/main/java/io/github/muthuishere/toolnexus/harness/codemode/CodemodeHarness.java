package io.github.muthuishere.toolnexus.harness.codemode;

import io.github.muthuishere.toolnexus.ClientOverrides;
import io.github.muthuishere.toolnexus.Harness;
import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.Json;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.coderuntime.CodeRuntime;
import io.github.muthuishere.toolnexus.coderuntime.CodeRuntimes;
import io.github.muthuishere.toolnexus.coderuntime.Config;
import io.github.muthuishere.toolnexus.coderuntime.Operation;
import io.github.muthuishere.toolnexus.coderuntime.ProcessLedger;
import io.github.muthuishere.toolnexus.coderuntime.RunOptions;
import io.github.muthuishere.toolnexus.coderuntime.RunResult;
import io.github.muthuishere.toolnexus.coderuntime.Session;
import io.github.muthuishere.toolnexus.coderuntime.SessionLostException;
import io.github.muthuishere.toolnexus.coderuntime.SessionOptions;
import io.github.muthuishere.toolnexus.harness.FnTool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An OPT-IN harness style: the model sees only REPL and Poll. Inside REPL every tool of the host's
 * toolkit is an async function {@code ops.<name>(args)}; scripts keep their top-level declarations
 * between calls, can fan out with {@code Promise.all} and can be detached and collected with Poll.
 *
 * <p>It is a {@link Harness} adapter over a {@link CodeRuntime} (node or bun, one shared protocol-v1
 * driver), registered as "codemode". It never replaces the host's hooks or system prompt. Scripts run
 * with the engine's full authority (node and bun are not sandboxes).
 *
 * <pre>
 * CodemodeHarness h = new CodemodeHarness(new CodemodeHarness.Options().innerHooks(true).hooks(hostHooks).acknowledgeTrusted(true));
 * client = client.withHarness(h);
 * client.close();   // kills the engine children
 * </pre>
 */
public final class CodemodeHarness implements Harness {
    /** Configures the adapter. */
    public static final class Options {
        /** The engine: "node", "bun" or "auto" (node, then bun; default). */
        public String runtime = "auto";
        /** Caps one script (default 120 s). The clock pauses while a waiting operation is outstanding; a host watchdog enforces it even on a synchronous infinite loop by killing the engine child. */
        public Duration scriptTimeout = Duration.ofSeconds(120);
        /** Silences the one-time trusted-mode warning. */
        public boolean acknowledgeTrusted;
        /**
         * Routes every inner {@code ops} call through {@link #hooks}' beforeTool/afterTool (and so the
         * host's permission gate), with the REPL call as {@code parentId}. Off by default: inner calls
         * then run the toolkit directly with no hook overhead.
         */
        public boolean innerHooks;
        /** The host's hooks, used for inner calls when {@link #innerHooks} is on. (A harness is not handed the host's hooks, so pass the same set you gave the client.) */
        public LlmClient.Hooks hooks;
        /** When set, lets the system prompt list the available operations; without it the list is carried by the REPL tool description, built per run from the toolkit the loop hands over. */
        public Toolkit tools;
        /** A suggested turn cap, used only when the host left maxTurns unset. */
        public int maxTurns;
        /** Overrides the toolnexus state directory (driver copy, process ledger). */
        public String stateDir = "";
        /** Injects a ready runtime (tests, custom engines); {@link #runtime} is ignored. */
        public CodeRuntime codeRuntime;
        /** The engine binary (a name or path); default is the engine's own name. */
        public String command = "";
        /** The PATH used to find the engine (null = the process's PATH). */
        public String path;
        /** Further runtime tuning (watchdog grace, reply timeout, ...); stateDir, scriptTimeout, command and path above are applied over it. */
        public Config config;

        public Options runtime(String v) { this.runtime = v; return this; }
        public Options scriptTimeout(Duration v) { this.scriptTimeout = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
        public Options innerHooks(boolean v) { this.innerHooks = v; return this; }
        public Options hooks(LlmClient.Hooks v) { this.hooks = v; return this; }
        public Options tools(Toolkit v) { this.tools = v; return this; }
        public Options maxTurns(int v) { this.maxTurns = v; return this; }
        public Options stateDir(String v) { this.stateDir = v; return this; }
        public Options codeRuntime(CodeRuntime v) { this.codeRuntime = v; return this; }
        public Options command(String v) { this.command = v; return this; }
        public Options path(String v) { this.path = v; return this; }
        public Options config(Config v) { this.config = v; return this; }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    static final String PROMPT = "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns \"error: <message>\".";

    private final Options o;
    private final CodeRuntime rt;
    private final boolean ownRt;

    private final Object mu = new Object();
    private Toolkit base;
    private Map<String, Tool> tools = new TreeMap<>();
    private String opKey = "";
    private Session sess;
    private final List<String> pending = new ArrayList<>();
    /** The output of a detach=true script that completed before the engine could hand back a handle; Poll delivers it like any other. */
    private final Map<String, String> finished = new LinkedHashMap<>();
    private long inner;
    private boolean closed;

    /**
     * Builds the adapter. The engine is resolved and version-checked here, so a missing or too-old
     * node/bun fails now with a {@link io.github.muthuishere.toolnexus.coderuntime.RuntimeUnavailableException},
     * not on the model's first call. The child itself is spawned on the first REPL call. A quiet sweep
     * kills children left by dead hosts.
     */
    public CodemodeHarness(Options o) {
        this.o = o == null ? new Options() : o;
        if (!this.o.acknowledgeTrusted && WARNED.compareAndSet(false, true)) {
            String msg = "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority";
            if (this.o.innerHooks) {
                msg += "; inner ops calls pass beforeTool/afterTool (innerHooks)";
            } else {
                msg += "; calls made inside REPL scripts do not pass beforeTool/afterTool or permission gating, only the outer REPL call does (set innerHooks to route them)";
            }
            System.err.println(msg + ". Set acknowledgeTrusted to silence.");
        }
        if (this.o.codeRuntime != null) {
            this.rt = this.o.codeRuntime;
            this.ownRt = false;
        } else {
            Config cfg = this.o.config != null ? this.o.config : new Config();
            if (this.o.stateDir != null && !this.o.stateDir.isEmpty()) cfg.stateDir = this.o.stateDir;
            if (this.o.scriptTimeout != null && !this.o.scriptTimeout.isZero()) cfg.defaultTimeout = this.o.scriptTimeout;
            if (this.o.command != null && !this.o.command.isEmpty()) cfg.command = this.o.command;
            if (this.o.path != null) cfg.path = this.o.path;
            this.rt = CodeRuntimes.create(this.o.runtime, cfg);
            this.ownRt = true;
            ProcessLedger.sweepQuiet(cfg.stateDir);
        }
        if (this.o.tools != null) setBase(this.o.tools);
    }

    /** Registers the {@code codemode} harness in the registry (idempotent). Built-in names also register on first lookup. */
    public static void register() {
        Harnesses.register("codemode", Harness.API, cfg -> {
            if (cfg == null) return new CodemodeHarness(new Options());
            if (cfg instanceof Options v) return new CodemodeHarness(v);
            throw new IllegalArgumentException("toolnexus/codemode: config must be CodemodeHarness.Options, got " + cfg.getClass().getName());
        });
    }

    /** The resolved engine (name and version), for diagnostics. */
    public CodeRuntime runtime() {
        return rt;
    }

    private void setBase(Toolkit tk) {
        Map<String, Tool> m = new TreeMap<>();
        if (tk != null) {
            for (Tool t : tk.tools()) {
                if (!"REPL".equals(t.name()) && !"Poll".equals(t.name())) m.put(t.name(), t);
            }
        }
        synchronized (mu) {
            base = tk;
            tools = m;
        }
    }

    // ---- prompt and operation list -----------------------------------------------------

    /** Renders one operation as {@code name({a, b?}) - first line of the description}. */
    static String signature(Tool t) {
        Map<String, Object> schema = t.inputSchema() == null ? Map.of() : t.inputSchema();
        List<String> keys = new ArrayList<>();
        if (schema.get("properties") instanceof Map<?, ?> props) {
            for (Object k : props.keySet()) keys.add(String.valueOf(k));
        }
        java.util.Collections.sort(keys);
        java.util.Set<String> req = new java.util.HashSet<>();
        if (schema.get("required") instanceof List<?> r) {
            for (Object x : r) if (x instanceof String s) req.add(s);
        }
        List<String> parts = new ArrayList<>();
        for (String k : keys) if (req.contains(k)) parts.add(k);
        for (String k : keys) if (!req.contains(k)) parts.add(k + "?");
        String s = t.name() + "({" + String.join(", ", parts) + "})";
        String d = firstLine(t.description());
        if (!d.isEmpty()) s += " - " + d;
        return s;
    }

    static String firstLine(String s) {
        s = s == null ? "" : s.trim();
        int i = s.indexOf('\n');
        if (i >= 0) s = s.substring(0, i);
        if (s.length() > 100) s = s.substring(0, 100) + "...";
        return s;
    }

    private String opList() {
        List<Tool> ts;
        synchronized (mu) {
            ts = new ArrayList<>(tools.values());
        }
        ts.sort(java.util.Comparator.comparing(Tool::name));
        List<String> lines = new ArrayList<>();
        for (Tool t : ts) lines.add("- ops." + signature(t));
        return String.join("\n", lines);
    }

    /** Appended to the host's prompt, never replacing it. */
    @Override
    public String prompt(String base) {
        String p = PROMPT;
        if (o.tools != null) p += "\n\nOperations:\n" + opList();
        if (base == null || base.isEmpty()) return p;
        return base + "\n\n" + p;
    }

    /** Codemode adds none (inner hooks use {@link Options#hooks}). */
    @Override
    public LlmClient.Hooks hooks() {
        return null;
    }

    @Override
    public ClientOverrides clientOverrides() {
        return new ClientOverrides().maxTurns(o.maxTurns);
    }

    /** The model sees REPL and Poll only; {@code base}'s tools become operations inside scripts. {@code base} is not modified. */
    @Override
    public Toolkit tools(Toolkit base) {
        if (base != null) setBase(base);
        Toolkit out = Toolkit.mapTools(base, t -> null);
        out.register(replTool(), pollTool());
        return out;
    }

    /** Kills the engine children and releases the runtime. Idempotent. */
    @Override
    public void close() {
        Session s;
        synchronized (mu) {
            if (closed) return;
            closed = true;
            s = sess;
            sess = null;
        }
        RuntimeException first = null;
        if (s != null) {
            try {
                s.close();
            } catch (RuntimeException e) {
                first = e;
            }
        }
        if (ownRt) {
            try {
                rt.close();
            } catch (RuntimeException e) {
                if (first == null) first = e;
            }
        }
        if (first != null) throw first;
    }

    // ---- session ----------------------------------------------------------------------

    /** The live session, opening it (or reopening after a lost one) and teaching it the current operation set. */
    private Session session() {
        synchronized (mu) {
            if (closed) throw new IllegalStateException("codemode: harness is closed");
            String key = String.join("\u0000", tools.keySet());
            if (sess == null) {
                Session s = rt.open(opsLocked(), new SessionOptions());
                sess = s;
                opKey = key;
                return s;
            }
            if (!key.equals(opKey)) {
                sess.setOperations(opsLocked());
                opKey = key;
            }
            return sess;
        }
    }

    private List<Operation> opsLocked() {
        List<Operation> ops = new ArrayList<>();
        for (Map.Entry<String, Tool> e : tools.entrySet()) {
            Tool t = e.getValue();
            ops.add(new Operation(e.getKey(), t.description(), t.inputSchema(), false, handler(e.getKey())));
        }
        return ops;
    }

    private void dropSession(Session lost) {
        synchronized (mu) {
            if (sess == lost) {
                sess = null;
                pending.clear();
            }
        }
        if (lost != null) {
            try {
                lost.close();
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
    }

    /** Runs one operation: through the host's hooks when innerHooks is on, directly on the toolkit otherwise. */
    private Operation.Handler handler(String name) {
        return (call, args) -> {
            Toolkit b;
            Tool tool;
            synchronized (mu) {
                b = base;
                tool = tools.get(name);
            }
            if (b == null) throw new IllegalStateException("operation \"" + name + "\": no toolkit");
            ToolResult res;
            if (o.innerHooks && o.hooks != null) {
                res = viaHooks(b, tool, name, args, call.tag(), call.cancelled());
            } else {
                res = b.execute(name, args, new ToolContext(null, call.cancelled(), null, ""));
            }
            if (res.isError()) throw new RuntimeException(res.output());
            return res.output();
        };
    }

    private ToolResult viaHooks(Toolkit b, Tool tool, String name, Map<String, Object> args, String parent, AtomicBoolean cancelled) {
        LlmClient.Hooks h = o.hooks;
        if (parent == null || parent.isEmpty()) parent = "repl";
        long n;
        synchronized (mu) {
            n = ++inner;
        }
        String id = parent + "." + n;
        if (h.beforeTool != null) {
            LlmClient.ToolOverride ov = h.beforeTool.apply(new LlmClient.BeforeToolEvent(name, args, id, 0,
                    tool == null ? null : tool.hints(), parent));
            if (ov != null) {
                if (ov.result() != null) return ov.result(); // denied or answered by the gate; afterTool does not run
                if (ov.args() != null) args = ov.args();
            }
        }
        ToolResult res = b.execute(name, args, new ToolContext(null, cancelled, null, id));
        if (h.afterTool != null) {
            LlmClient.ToolOverride ov = h.afterTool.apply(new LlmClient.AfterToolEvent(name, args, res, id, 0, parent));
            if (ov != null && ov.result() != null) res = ov.result();
        }
        return res;
    }

    // ---- the two model-facing tools -------------------------------------------------------

    private Tool replTool() {
        String desc = "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll.";
        if (o.tools == null) {
            boolean have;
            synchronized (mu) {
                have = !tools.isEmpty();
            }
            if (have) desc += " Operations:\n" + opList();
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("code", Map.of("type", "string"));
        props.put("detach", Map.of("type", "boolean"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("code"));
        schema.put("properties", props);
        return new FnTool("REPL", desc, schema, null, this::execRepl);
    }

    private ToolResult execRepl(Map<String, Object> args, ToolContext tc) {
        String callId = tc == null ? "" : tc.callId();
        AtomicBoolean cancel = tc == null ? null : tc.cancellationToken();
        String code = String.valueOf(args.get("code"));
        boolean detach = Boolean.TRUE.equals(args.get("detach"));
        Session s;
        try {
            s = session();
        } catch (RuntimeException e) {
            return ToolResult.error("error: " + e.getMessage());
        }
        RunResult res;
        try {
            res = s.run(code, new RunOptions().timeout(o.scriptTimeout).detach(detach).tag(callId).cancel(cancel));
        } catch (SessionLostException lost) {
            dropSession(s);
            String msg = "error: " + lost.reason();
            if (lost.timeout()) msg = "error: script timed out (" + lost.reason() + ")";
            return ToolResult.error(msg + "; the session state was lost");
        } catch (CancellationException ce) {
            return ToolResult.error("[cancelled]");
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) return ToolResult.error("[cancelled]");
            return ToolResult.error("error: " + e.getMessage());
        }
        if (res.cancelledByCaller) return ToolResult.error("[cancelled]");
        if (detach) {
            synchronized (mu) {
                pending.add(res.handle);
                if (!res.detached) finished.put(res.handle, format(res));
            }
            return ToolResult.ok("script " + res.handle + " detached; call Poll");
        }
        ToolResult r = ToolResult.ok(format(res));
        return "done".equals(res.status) ? r : ToolResult.error(r.output());
    }

    /** The model-readable form of a run: log lines, then the value or the error. */
    static String format(RunResult r) {
        StringBuilder b = new StringBuilder();
        for (String e : r.events) b.append(e).append('\n');
        switch (r.status) {
            case "done" -> {
                if (r.value != null) {
                    if (r.value instanceof String s) b.append(s).append('\n');
                    else {
                        try {
                            b.append(Json.stringify(r.value)).append('\n');
                        } catch (RuntimeException ignored) {
                            // unprintable value: omitted, as in the Go port
                        }
                    }
                }
            }
            case "check" -> {
                b.append("error: check failed\n");
                for (var d : r.diagnostics) b.append(d.toString()).append('\n');
            }
            case "timeout" -> b.append("error: script timed out\n");
            case "cancelled" -> b.append("error: cancelled\n");
            default -> {
                String msg = r.error == null || r.error.isEmpty() ? r.status : r.error;
                b.append("error: ").append(msg).append('\n');
            }
        }
        String out = b.toString().trim();
        return out.isEmpty() ? "(no output)" : out;
    }

    private Tool pollTool() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("handle", Map.of("type", "string", "description", "one script (default: all detached scripts)"));
        props.put("wait", Map.of("type", "boolean", "description", "wait for completion (default true); false returns what is available now"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        return new FnTool("Poll", "Wait for detached scripts to finish and return their output.", schema, null, this::execPoll);
    }

    private ToolResult execPoll(Map<String, Object> args, ToolContext tc) {
        AtomicBoolean cancel = tc == null ? null : tc.cancellationToken();
        Session s;
        List<String> handles;
        synchronized (mu) {
            s = sess;
            handles = new ArrayList<>(pending);
        }
        if (args.get("handle") instanceof String h && !h.isEmpty()) handles = List.of(h);
        boolean wait = !(args.get("wait") instanceof Boolean w) || w;
        if (handles.isEmpty()) return ToolResult.ok("(no pending events)");
        List<String> lines = new ArrayList<>();
        for (String h : handles) {
            String out;
            boolean fin;
            synchronized (mu) {
                fin = finished.containsKey(h);
                out = finished.remove(h);
            }
            if (fin) {
                forget(h);
                lines.add("script " + h + ": " + out);
                continue;
            }
            if (s == null) {
                forget(h);
                continue;
            }
            RunResult r = null;
            while (true) {
                try {
                    r = s.poll(h, wait ? Duration.ofSeconds(5) : Duration.ZERO, cancel);
                } catch (SessionLostException lost) {
                    dropSession(s);
                    return ToolResult.error("error: " + lost.reason() + "; the session state was lost");
                } catch (CancellationException ce) {
                    return ToolResult.error("[cancelled]");
                } catch (RuntimeException e) {
                    lines.add("script " + h + ": error: " + e.getMessage());
                    forget(h);
                    r = null;
                    break;
                }
                if (r.done || !wait) break;
            }
            if (r == null || r.handle.isEmpty()) continue;
            if (!r.done) { // wait=false peek at a script still running
                if (!r.events.isEmpty()) lines.add("script " + h + " (running): " + String.join("\n", r.events));
                continue;
            }
            forget(h);
            lines.add("script " + h + ": " + formatPoll(r));
        }
        if (lines.isEmpty()) return ToolResult.ok("(no pending events)");
        return ToolResult.ok(String.join("\n", lines));
    }

    private static String formatPoll(RunResult r) {
        r.done = true;
        if (!"done".equals(r.status) && (r.error == null || r.error.isEmpty())) r.error = r.status;
        return format(r);
    }

    private void forget(String h) {
        synchronized (mu) {
            pending.remove(h);
        }
    }
}

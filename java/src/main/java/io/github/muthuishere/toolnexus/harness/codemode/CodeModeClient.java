package io.github.muthuishere.toolnexus.harness.codemode;

import io.github.muthuishere.toolnexus.Json;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.NativeTool;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.Toolkit;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An OPT-IN client style: the model sees only {@code REPL} and {@code Poll}. Inside REPL every tool
 * of the wrapped toolkit is {@code tools.<name>(args)} (an RPC to a node subprocess over stdio JSON
 * lines, prefix {@code @@}). Built only on the public toolnexus API; the core is untouched and nothing
 * here is loaded unless you use it.
 *
 * <p>Trusted mode: calls made inside REPL scripts deliberately skip beforeTool/afterTool hooks and
 * permission gating; only the outer REPL call passes them. A one-time warning is printed to stderr
 * unless {@link Options#acknowledgeTrusted}.
 */
public final class CodeModeClient {
    public static final String PROMPT = "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: ";

    static final String WARNING = "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass beforeTool/afterTool or permission gating; only the outer REPL call does. Set acknowledgeTrusted to silence.";

    private static final String PRELUDE = "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};\n"
        + "rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});\n"
        + "const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});\n"
        + "const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));";

    /** Style options. */
    public static final class Options {
        /** Options of the underlying client. systemPrompt is set by this style. */
        public LlmClient.Options client = new LlmClient.Options();
        /** The real toolkit exposed inside the REPL (MCP, skills, builtins...). */
        public Toolkit tools;
        /** JS runtime binary, default "node". */
        public String node = "node";
        /** Caps one script, default 120s. */
        public Duration scriptTimeout = Duration.ofSeconds(120);
        /** Silences the one-time trusted-mode warning. */
        public boolean acknowledgeTrusted;

        public Options client(LlmClient.Options v) { this.client = v; return this; }
        public Options tools(Toolkit v) { this.tools = v; return this; }
        public Options node(String v) { this.node = v; return this; }
        public Options scriptTimeout(Duration v) { this.scriptTimeout = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    /** Test seam: re-arm the once-per-process warning. */
    static void resetWarnedForTest() { WARNED.set(false); }

    private final LlmClient client;
    private final Toolkit front;

    private final Object mu = new Object();
    private final List<String[]> events = new ArrayList<>();
    private int inflight = 0;
    private int next = 0;

    private final String node;
    private final long limitMs;
    private final Toolkit inner;

    private CodeModeClient(Options o, String node) {
        this.node = node;
        this.limitMs = o.scriptTimeout == null || o.scriptTimeout.isZero() ? 120_000 : o.scriptTimeout.toMillis();
        this.inner = o.tools;
        this.front = Toolkit.create(new Toolkit.Options().builtins(false));
        front.register(repl(), poll());
        List<String> names = new ArrayList<>();
        for (Tool t : inner.tools()) names.add(t.name());
        o.client.systemPrompt(PROMPT + String.join(", ", names));
        this.client = LlmClient.create(o.client);
    }

    public static CodeModeClient create(Options o) {
        if (!o.acknowledgeTrusted && WARNED.compareAndSet(false, true)) {
            System.err.println(WARNING);
        }
        String node = o.node == null || o.node.isEmpty() ? "node" : o.node;
        if (lookPath(node) == null) {
            throw new IllegalStateException("codemode: runtime \"" + node + "\" not found: executable file not found in $PATH");
        }
        return new CodeModeClient(o, node);
    }

    public RunResult run(String prompt) {
        return client.run(prompt, front);
    }

    /** The model-facing toolkit (REPL + Poll only). */
    public Toolkit toolkit() { return front; }

    private Tool repl() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("code", Map.of("type", "string"));
        props.put("detach", Map.of("type", "boolean"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("code"));
        schema.put("properties", props);
        return NativeTool.of("REPL",
            "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
            schema, a -> {
                String code = String.valueOf(a.get("code"));
                if (Boolean.TRUE.equals(a.get("detach"))) {
                    int id;
                    synchronized (mu) { id = ++next; inflight++; }
                    Thread t = new Thread(() -> {
                        String out = runScript(code);
                        synchronized (mu) {
                            events.add(new String[]{String.valueOf(id), out});
                            inflight--;
                            mu.notifyAll();
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                    return "script " + id + " detached; call Poll";
                }
                return runScript(code);
            });
    }

    private Tool poll() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        return NativeTool.of("Poll", "Wait for detached scripts to finish and return their output.", schema, a -> {
            synchronized (mu) {
                while (inflight > 0) {
                    try { mu.wait(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                if (events.isEmpty()) return "(no pending events)";
                List<String> s = new ArrayList<>();
                for (String[] e : events) s.add("script " + e[0] + ": " + e[1]);
                events.clear();
                return String.join("\n", s);
            }
        });
    }

    private String runScript(String code) {
        Process p;
        try {
            p = new ProcessBuilder(node, "-e", PRELUDE + "(async()=>{" + code
                + "\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})")
                .redirectErrorStream(true).start();
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
        AtomicBoolean timedOut = new AtomicBoolean();
        Thread dog = new Thread(() -> {
            try {
                if (!p.waitFor(limitMs, TimeUnit.MILLISECONDS)) {
                    timedOut.set(true);
                    kill(p);
                }
            } catch (InterruptedException ignored) { }
        });
        dog.setDaemon(true);
        dog.start();
        Object wmu = new Object();
        BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("@@")) {
                    Map<String, Object> rpc = Json.toMap(l.substring(2));
                    Thread t = new Thread(() -> {
                        String txt;
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> args = (Map<String, Object>) rpc.get("args");
                            txt = inner.execute(String.valueOf(rpc.get("name")), args).output();
                        } catch (RuntimeException e) {
                            txt = "error: " + e.getMessage();
                        }
                        Map<String, Object> resp = new LinkedHashMap<>();
                        resp.put("id", rpc.get("id"));
                        resp.put("result", txt);
                        synchronized (wmu) {
                            try { in.write(Json.stringify(resp)); in.newLine(); in.flush(); } catch (Exception ignored) { }
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                    continue;
                }
                out.append(l).append('\n');
            }
        } catch (Exception ignored) { }
        int exit = -1;
        try { exit = p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        dog.interrupt();
        if (timedOut.get()) {
            out.append("error: script timed out\n");
        } else if (exit != 0 && out.length() == 0) {
            out.append("error: exit status ").append(exit).append('\n');
        }
        return out.toString().strip();
    }

    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /** exec.LookPath: a path with a separator is checked directly, otherwise PATH is searched. */
    static String lookPath(String name) {
        if (name.contains("/") || name.contains(File.separator)) {
            File f = new File(name);
            return f.isFile() && f.canExecute() ? f.getPath() : null;
        }
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String d : path.split(File.pathSeparator)) {
            File f = new File(d.isEmpty() ? "." : d, name);
            if (f.isFile() && f.canExecute()) return f.getPath();
        }
        return null;
    }
}

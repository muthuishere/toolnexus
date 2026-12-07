// Spike: three opt-in harness styles on the PUBLIC toolnexus Java API only.
//   java -cp <toolnexus classpath> Spikes.java freehand | codemode | verify
import com.sun.net.httpserver.HttpServer;
import io.github.muthuishere.toolnexus.*;
import io.github.muthuishere.toolnexus.LlmClient.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

public class Spikes {
    interface Step extends Function<Map<String, Object>, Map<String, Object>> {}

    static Map<String, Object> call(String id, String name, Map<String, Object> args) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("arguments", Json.stringify(args));
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("id", id); tc.put("type", "function"); tc.put("function", fn);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant"); m.put("content", null); m.put("tool_calls", List.of(tc));
        return m;
    }
    static Map<String, Object> say(String t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant"); m.put("content", t);
        return m;
    }

    /** Scripted OpenAI-shaped mock LLM on a local port. No network, no keys. */
    static HttpServer mock(List<Step> steps, List<Integer> sizes) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger i = new AtomicInteger();
        s.createContext("/", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            Map<String, Object> req = Json.toMap(new String(body, StandardCharsets.UTF_8));
            int n = i.getAndIncrement();
            if (sizes != null) synchronized (sizes) { sizes.add(body.length); }
            if (n >= steps.size()) n = steps.size() - 1;
            Map<String, Object> msg = steps.get(n).apply(req);
            String fin = msg.get("tool_calls") != null ? "tool_calls" : "stop";
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("message", msg); choice.put("finish_reason", fin);
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", body.length / 4); usage.put("completion_tokens", 10);
            usage.put("total_tokens", body.length / 4 + 10);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("choices", List.of(choice)); resp.put("usage", usage);
            byte[] out = Json.stringify(resp).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        s.start();
        return s;
    }

    static String url(HttpServer s) { return "http://127.0.0.1:" + s.getAddress().getPort(); }

    static LlmClient client(HttpServer s, LlmClient.Options o) {
        o.baseUrl = url(s); o.style = "openai"; o.model = "mock"; o.apiKey = "YOUR_KEY_HERE";
        return LlmClient.create(o);
    }

    static Toolkit newTK(Tool... tools) {
        Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false));
        return tk.register(tools);
    }

    static Tool tool(String name, String desc, Map<String, Object> props, Function<Map<String, Object>, String> fn) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object"); schema.put("properties", props);
        return NativeTool.of(name, desc, schema, a -> fn.apply(a));
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "freehand" -> freehand();
            case "codemode" -> codemode();
            case "verify" -> verify();
        }
        System.exit(0);
    }

    // ---- spike 1: freehand = one bash tool + model-triggered history prune ----
    static Object[] runFreehand(boolean prune) throws Exception {
        String big = "noisy-build-log-line\n".repeat(400);
        List<Step> s = new ArrayList<>();
        s.add(r -> call("c1", "bash", Map.of("command", "make build")));
        s.add(r -> call("c2", "bash", Map.of("command", "make test")));
        if (prune) s.add(r -> call("c3", "history", Map.of("prune", true)));
        s.add(r -> call("c4", "bash", Map.of("command", "echo ok")));
        s.add(r -> say("done"));
        List<Integer> sizes = new ArrayList<>();
        HttpServer srv = mock(s, sizes);
        AtomicBoolean pruned = new AtomicBoolean();
        Tool bash = tool("bash", "Run a shell command.", Map.of("command", Map.of("type", "string")), x -> big);
        Tool hist = tool("history", "Prune stale tool output from your own context.",
                Map.of("prune", Map.of("type", "boolean")), x -> { pruned.set(true); return "pruned"; });
        Tool[] tools = prune ? new Tool[]{bash, hist} : new Tool[]{bash};
        LlmClient.Options o = new LlmClient.Options().systemPrompt("You have a shell. Context is yours to manage.").maxTurns(10)
            .hooks(new Hooks().beforeLLM(ev -> {
                if (!pruned.get()) return null;
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < ev.messages().size(); i++) {
                    Object m = ev.messages().get(i);
                    if (m instanceof Map<?, ?> mm && "tool".equals(mm.get("role")) && i < ev.messages().size() - 2) {
                        Map<String, Object> cp = new LinkedHashMap<>();
                        mm.forEach((k, v) -> cp.put(String.valueOf(k), v));
                        cp.put("content", "[pruned by model]");
                        out.add(cp);
                    } else out.add(m);
                }
                return new LLMOverride(out, null);
            }));
        RunResult res = client(srv, o).run("build and test", newTK(tools));
        srv.stop(0);
        return new Object[]{sizes, res};
    }

    static void freehand() throws Exception {
        Object[] a = runFreehand(false), b = runFreehand(true);
        System.out.println("default  request bytes per turn: " + a[0] + " status " + ((RunResult) a[1]).status);
        System.out.println("freehand request bytes per turn: " + b[0] + " status " + ((RunResult) b[1]).status);
    }

    // ---- spike 2: code mode = REPL (node subprocess, tools as globals) + Poll ----
    static final String PRELUDE = "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};\n"
        + "rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});\n"
        + "const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});\n"
        + "const log=(...a)=>console.log(a.join(' '));";

    static Toolkit cmTk;
    static final Object mu = new Object();
    static int nextScript = 0, inflight = 0;
    static final List<String> events = new ArrayList<>();

    static String runScript(String code) {
        try {
            Process p = new ProcessBuilder("node", "-e", PRELUDE + "(async()=>{" + code + "\n})().then(()=>process.exit(0))")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = out.readLine()) != null) {
                if (l.startsWith("@@")) {
                    Map<String, Object> rpc = Json.toMap(l.substring(2));
                    String txt;
                    try {
                        @SuppressWarnings("unchecked") Map<String, Object> args = (Map<String, Object>) rpc.get("args");
                        txt = cmTk.execute((String) rpc.get("name"), args).output();
                    } catch (RuntimeException e) { txt = "error: " + e.getMessage(); }
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("id", rpc.get("id")); resp.put("result", txt);
                    in.write(Json.stringify(resp)); in.newLine(); in.flush();
                    continue;
                }
                sb.append(l).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Exception e) { return "error: " + e; }
    }

    static void codemode() throws Exception {
        Map<String, Object> codeProps = new LinkedHashMap<>();
        codeProps.put("code", Map.of("type", "string")); codeProps.put("detach", Map.of("type", "boolean"));
        Tool repl = tool("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
            codeProps, args -> {
                int sid;
                synchronized (mu) { sid = ++nextScript; }
                String code = (String) args.get("code");
                if (Boolean.TRUE.equals(args.get("detach"))) {
                    synchronized (mu) { inflight++; }
                    new Thread(() -> {
                        String o = runScript(code);
                        synchronized (mu) { events.add("script " + sid + ": " + o.strip()); inflight--; mu.notifyAll(); }
                    }).start();
                    return "script " + sid + " detached";
                }
                return runScript(code);
            });
        Tool poll = tool("Poll", "Wait for detached scripts; returns their output.", Map.of(), args -> {
            synchronized (mu) {
                while (inflight > 0) { try { mu.wait(); } catch (InterruptedException e) { break; } }
                String s = String.join("\n", events);
                events.clear();
                return s;
            }
        });
        Tool add = tool("add", "add two numbers", Map.of("a", Map.of("type", "number"), "b", Map.of("type", "number")),
            args -> String.valueOf(((Number) args.get("a")).doubleValue() + ((Number) args.get("b")).doubleValue()));
        cmTk = newTK(repl, poll, add);
        String js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";
        List<Integer> sizes = new ArrayList<>();
        List<Boolean> sawAdd = new ArrayList<>();
        HttpServer srv = mock(List.<Step>of(
            r -> call("c1", "REPL", Map.of("code", js)),
            r -> call("c2", "REPL", Map.of("code", js, "detach", true)),
            r -> call("c3", "Poll", Map.of()),
            r -> say("done")), sizes);
        LlmClient c = client(srv, new LlmClient.Options().maxTurns(8).hooks(new Hooks().beforeLLM(ev -> {
            List<Map<String, Object>> keep = new ArrayList<>();
            for (Map<String, Object> t : ev.tools()) if (!Json.stringify(t).contains("\"name\":\"add\"")) keep.add(t);
            System.out.println("turn " + ev.turn() + " model sees tools: " + ev.tools().stream().map(t -> Json.stringify(t).replaceAll(".*\"name\":\"([^\"]+)\".*", "$1")).toList()
                + " -> after hide: " + keep.size());
            return new LLMOverride(ev.messages(), keep);
        })));
        RunResult res = c.run("add things", cmTk);
        for (Object m : res.messages)
            if (m instanceof Map<?, ?> mm && "tool".equals(mm.get("role")))
                System.out.println("tool result: " + String.valueOf(mm.get("content")).strip());
        System.out.println("status " + res.status + " turns " + res.turns);
        srv.stop(0);
    }

    // ---- spike 3: verify-retry via afterRound; resume via ask(id) ----
    static void verify() throws Exception {
        int[] fails = {2}, retries = {0};
        HttpServer srv = mock(List.<Step>of(r -> say("first attempt"), r -> say("second attempt"), r -> say("third attempt")), null);
        LlmClient c = client(srv, new LlmClient.Options().maxTurns(10).hooks(new Hooks().afterRound(ev -> {
            if (!ev.isFinal() || fails[0] == 0 || retries[0] >= 3) return null;
            fails[0]--; retries[0]++;
            return RoundInjection.of("verify failed (#" + retries[0] + "): tests red, fix and finish");
        })));
        RunResult res = c.run("do it", newTK());
        System.out.println("verify-retry: status " + res.status + " turns " + res.turns + " retries " + retries[0] + " text " + res.text);
        srv.stop(0);

        List<Step> loop = new ArrayList<>();
        for (int i = 0; i < 6; i++) { String id = "t" + i; loop.add(r -> call(id, "noop", Map.of())); }
        loop.add(r -> say("finished"));
        HttpServer srv2 = mock(loop, null);
        Tool noop = tool("noop", "noop", Map.of(), x -> "ok");
        LlmClient.InMemoryConversationStore store = new LlmClient.InMemoryConversationStore();
        LlmClient c2 = client(srv2, new LlmClient.Options().maxTurns(3).store(store));
        Toolkit tk = newTK(noop);
        RunResult r1 = c2.ask("long job", tk, "job-1");
        System.out.println("resume run1: status " + r1.status + " limit " + r1.limit + " turns " + r1.turns);
        List<Object> stored = store.get("job-1");
        Set<String> ids = new HashSet<>();
        for (Object m : stored) if (m instanceof Map<?, ?> mm && "tool".equals(mm.get("role"))) ids.add(String.valueOf(mm.get("tool_call_id")));
        int dangling = 0;
        for (Object m : stored)
            if (m instanceof Map<?, ?> mm && mm.get("tool_calls") instanceof List<?> tcs)
                for (Object t : tcs) if (!ids.contains(String.valueOf(((Map<?, ?>) t).get("id")))) dangling++;
        System.out.println("stored msgs " + stored.size() + " dangling tool calls " + dangling);
        for (int i = 2; i <= 3; i++) {
            try {
                RunResult r = c2.ask("continue", tk, "job-1");
                System.out.println("resume run " + i + " : status " + r.status + " turns " + r.turns + " text " + r.text);
            } catch (RuntimeException e) { System.out.println("resume run " + i + " : EXCEPTION " + e); }
        }
        srv2.stop(0);
    }
}

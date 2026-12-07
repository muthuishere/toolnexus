package io.github.muthuishere.toolnexus.examples;

import com.sun.net.httpserver.HttpServer;
import io.github.muthuishere.toolnexus.Json;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.NativeTool;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.harness.codemode.CodeModeClient;
import io.github.muthuishere.toolnexus.harness.freehand.FreehandClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The two opt-in harness styles (SPEC.md 8D), hermetic: a local mock OpenAI-compatible server
 * plays the model. (1) FreehandClient: bash + history. (2) CodeModeClient: REPL + Poll over a
 * toolkit with one native tool, "add" (needs node on PATH).
 *
 *   gradle runHarnessStyles   (no API key, no network)
 */
public final class HarnessStyles {

    interface Step { Map<String, Object> reply(); }

    static Map<String, Object> call(String name, Map<String, Object> args) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("arguments", Json.stringify(args));
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("id", "c1");
        tc.put("type", "function");
        tc.put("function", fn);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", null);
        m.put("tool_calls", List.of(tc));
        return m;
    }

    static Map<String, Object> say(String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", text);
        return m;
    }

    /** Serves the scripted replies in order; records every request body. */
    static HttpServer serve(List<Step> steps, List<Map<String, Object>> seen) throws Exception {
        AtomicInteger i = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(Json.toMap(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Map<String, Object> msg = steps.get(Math.min(i.getAndIncrement(), steps.size() - 1)).reply();
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("message", msg);
            choice.put("finish_reason", msg.get("tool_calls") != null ? "tool_calls" : "stop");
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("choices", List.of(choice));
            resp.put("usage", Map.of("prompt_tokens", 10, "completion_tokens", 5, "total_tokens", 15));
            byte[] out = Json.stringify(resp).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return server;
    }

    static LlmClient.Options options(HttpServer server) {
        LlmClient.Options o = new LlmClient.Options();
        o.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        o.style = "openai";
        o.model = "mock";
        o.apiKey = "YOUR_KEY_HERE"; // local mock: explicit fake key, no real one needed
        return o;
    }

    /** Content of the tool messages in the last request the model saw. */
    @SuppressWarnings("unchecked")
    static String toolResults(List<Map<String, Object>> seen) {
        StringBuilder sb = new StringBuilder();
        for (Object m : (List<Object>) seen.get(seen.size() - 1).get("messages")) {
            Map<String, Object> mm = (Map<String, Object>) m;
            if ("tool".equals(mm.get("role"))) sb.append(mm.get("content"));
        }
        return sb.toString();
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("harness styles example failed: " + what);
    }

    public static void main(String[] args) throws Exception {
        // 1. Freehand: the model gets bash + history and nothing else.
        List<Map<String, Object>> seen = new ArrayList<>();
        HttpServer server = serve(List.of(
                () -> call("bash", Map.of("command", "echo hi")),
                () -> say("The shell said hi.")), seen);
        try {
            LlmClient.RunResult r = FreehandClient.create(new FreehandClient.Options()
                    .client(options(server).maxTurns(6)).acknowledgeTrusted(true)).run("say hi from the shell");
            System.out.println("freehand: " + r.text);
            check("done".equals(r.status) && "The shell said hi.".equals(r.text), "freehand answer");
            check(toolResults(seen).contains("hi"), "bash result reached the model");
        } finally {
            server.stop(0);
        }

        // 2. Code mode: the model gets REPL + Poll; "add" is only reachable inside a script.
        Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false)).register(
                NativeTool.of("add", "add two numbers",
                        Map.of("type", "object", "properties", Map.of(
                                "a", Map.of("type", "number"), "b", Map.of("type", "number"))),
                        a -> String.valueOf(((Number) a.get("a")).intValue() + ((Number) a.get("b")).intValue())));
        seen = new ArrayList<>();
        server = serve(List.of(
                () -> call("REPL", Map.of("code", "log(await tools.add({a:2,b:3}))")),
                () -> say("2 + 3 = 5")), seen);
        try {
            LlmClient.RunResult r = CodeModeClient.create(new CodeModeClient.Options()
                    .client(options(server).maxTurns(6)).tools(tk).acknowledgeTrusted(true)).run("add 2 and 3");
            System.out.println("codemode: " + r.text);
            check("done".equals(r.status) && "2 + 3 = 5".equals(r.text), "codemode answer");
            check(toolResults(seen).contains("5"), "REPL result reached the model");
        } finally {
            server.stop(0);
        }
        System.out.println("OK");
    }
}

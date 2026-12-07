package io.github.muthuishere.toolnexus.harness;

import com.sun.net.httpserver.HttpServer;
import io.github.muthuishere.toolnexus.Json;
import io.github.muthuishere.toolnexus.LlmClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Scripted OpenAI-shaped mock LLM on a local port. Hermetic: no network, no keys. */
public final class MockLlm implements AutoCloseable {
    private final HttpServer server;
    /** Every request body as sent, in order. */
    public final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    /** Every request body parsed, in order. */
    public final List<Map<String, Object>> requests = Collections.synchronizedList(new ArrayList<>());

    public MockLlm(List<Function<Map<String, Object>, Map<String, Object>>> steps) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger i = new AtomicInteger();
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> req = Json.toMap(body);
            bodies.add(body);
            requests.add(req);
            int n = Math.min(i.getAndIncrement(), steps.size() - 1);
            Map<String, Object> msg = steps.get(n).apply(req);
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("message", msg);
            choice.put("finish_reason", msg.get("tool_calls") != null ? "tool_calls" : "stop");
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", body.length() / 4);
            usage.put("completion_tokens", 10);
            usage.put("total_tokens", body.length() / 4 + 10);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("choices", List.of(choice));
            resp.put("usage", usage);
            byte[] out = Json.stringify(resp).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    public LlmClient.Options options() {
        LlmClient.Options o = new LlmClient.Options();
        o.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        o.style = "openai";
        o.model = "mock";
        o.apiKey = "YOUR_KEY_HERE";
        return o;
    }

    public static Map<String, Object> call(String id, String name, Map<String, Object> args) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("arguments", Json.stringify(args));
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("id", id);
        tc.put("type", "function");
        tc.put("function", fn);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", null);
        m.put("tool_calls", List.of(tc));
        return m;
    }

    public static Map<String, Object> say(String t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", t);
        return m;
    }

    /** Tool names the model was offered in one request. */
    @SuppressWarnings("unchecked")
    public static List<String> toolNames(Map<String, Object> req) {
        List<String> out = new ArrayList<>();
        Object ts = req.get("tools");
        if (ts instanceof List<?> l) {
            for (Object t : l) out.add(String.valueOf(((Map<String, Object>) ((Map<String, Object>) t).get("function")).get("name")));
        }
        return out;
    }

    /** Messages of one request. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> messages(Map<String, Object> req) {
        return (List<Map<String, Object>>) (List<?>) req.get("messages");
    }

    @Override
    public void close() { server.stop(0); }
}

package io.github.muthuishere.toolnexus.harness;

import com.sun.net.httpserver.HttpServer;
import io.github.muthuishere.toolnexus.LlmClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** A scripted HTTP model with per-step status codes, for openai or anthropic bodies. Hermetic: loopback only. */
public final class MiniLlm implements AutoCloseable {
    /** One scripted answer. */
    public record Step(int status, String body) {}

    private final HttpServer server;
    private final String style;
    public final List<String> bodies = Collections.synchronizedList(new ArrayList<>());

    public MiniLlm(String style, List<Step> steps) throws Exception {
        this.style = style;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger i = new AtomicInteger();
        server.createContext("/", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Step s = steps.get(Math.min(i.getAndIncrement(), steps.size() - 1));
            byte[] out = s.body().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(s.status(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    public LlmClient.Options options() {
        LlmClient.Options o = new LlmClient.Options();
        o.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        o.style = style;
        o.model = "mock";
        o.apiKey = "YOUR_KEY_HERE";
        return o;
    }

    public static Step say(String style, String text) {
        if (style.equals("anthropic")) {
            return new Step(200, "{\"content\":[{\"type\":\"text\",\"text\":\"" + text + "\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":100,\"output_tokens\":5}}");
        }
        return new Step(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}}");
    }

    public static Step bash(String style, String id, String cmdJson) {
        String args = cmdJson;
        if (style.equals("anthropic")) {
            return new Step(200, "{\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"name\":\"bash\",\"input\":" + args + "}],\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":100,\"output_tokens\":5}}");
        }
        String esc = args.replace("\\", "\\\\").replace("\"", "\\\"");
        return new Step(200, "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"bash\",\"arguments\":\"" + esc + "\"}}]},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5,\"total_tokens\":105}}");
    }

    @Override
    public void close() { server.stop(0); }
}

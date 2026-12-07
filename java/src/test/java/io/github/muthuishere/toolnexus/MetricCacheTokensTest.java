package io.github.muthuishere.toolnexus;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The "llm" metric event and Prometheus carry per-call cache tokens (#261 item 1). */
class MetricCacheTokensTest {

    private record Out(LlmClient.MetricEvent.Llm llm, String prom) {}

    private static String sse(Object o) { return "data: " + Json.stringify(o) + "\n\n"; }

    private static Out run(String style, Map<String, Object> usage, boolean stream) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            String body, ct;
            if (stream && "anthropic".equals(style)) {
                ct = "text/event-stream";
                body = sse(Map.of("type", "message_start", "message", Map.of("usage", usage)))
                        + sse(Map.of("type", "content_block_start", "index", 0,
                                "content_block", Map.of("type", "text", "text", "")))
                        + sse(Map.of("type", "content_block_delta", "index", 0,
                                "delta", Map.of("type", "text_delta", "text", "hi")))
                        + sse(Map.of("type", "message_delta", "delta", Map.of("stop_reason", "end_turn"),
                                "usage", Map.of("output_tokens", 5)));
            } else if (stream) {
                ct = "text/event-stream";
                body = sse(Map.of("choices", List.of(Map.of("delta", Map.of("content", "hi")))))
                        + sse(Map.of("choices", List.of(Map.of("delta", Map.of())), "usage", usage))
                        + "data: [DONE]\n\n";
            } else if ("anthropic".equals(style)) {
                ct = "application/json";
                body = Json.stringify(Map.of("content", List.of(Map.of("type", "text", "text", "hi")),
                        "stop_reason", "end_turn", "usage", usage));
            } else {
                ct = "application/json";
                body = Json.stringify(Map.of("choices", List.of(Map.of("message",
                        Map.of("role", "assistant", "content", "hi"), "finish_reason", "stop")), "usage", usage));
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", ct);
            ex.sendResponseHeaders(200, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        try (Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false))) {
            List<LlmClient.MetricEvent> events = new CopyOnWriteArrayList<>();
            LlmClient client = LlmClient.create(new LlmClient.Options()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .style(style).model("m").apiKey("YOUR_KEY_HERE").onMetric(events::add));
            if (stream) client.stream("x", tk, ev -> {}, null); else client.run("x", tk);
            LlmClient.MetricEvent.Llm llm = events.stream().filter(e -> e instanceof LlmClient.MetricEvent.Llm)
                    .map(e -> (LlmClient.MetricEvent.Llm) e).findFirst().orElseThrow();
            return new Out(llm, client.metrics());
        } finally {
            server.stop(0);
        }
    }

    private static final Map<String, Object> ANTHROPIC = Map.of("input_tokens", 100, "output_tokens", 5,
            "cache_read_input_tokens", 900, "cache_creation_input_tokens", 40);
    private static final Map<String, Object> OPENAI = Map.of("prompt_tokens", 1000, "completion_tokens", 5,
            "total_tokens", 1005, "prompt_tokens_details", Map.of("cached_tokens", 900));

    @Test
    void anthropicShape() throws IOException {
        Out o = run("anthropic", ANTHROPIC, false);
        assertEquals(100, o.llm().promptTokens());
        assertEquals(900, o.llm().cacheReadTokens());
        assertEquals(40, o.llm().cacheWriteTokens());
        assertTrue(o.prom().contains("type=\"cache_read\"} 900"), o.prom());
        assertTrue(o.prom().contains("type=\"cache_write\"} 40"), o.prom());
        assertEquals(900.0 / 1040.0, o.llm().cacheHitShare(), 1e-9);
    }

    @Test
    void openaiShape() throws IOException {
        Out o = run("openai", OPENAI, false);
        assertEquals(1000, o.llm().promptTokens());
        assertEquals(900, o.llm().cacheReadTokens());
        assertEquals(0, o.llm().cacheWriteTokens());
        assertTrue(o.prom().contains("type=\"cache_read\"} 900"), o.prom());
        assertFalse(o.prom().contains("cache_write"), o.prom());
        assertEquals(0.9, o.llm().cacheHitShare(), 1e-9);
    }

    @Test
    void noCacheDataUnchanged() throws IOException {
        Out o = run("openai", Map.of("prompt_tokens", 10, "completion_tokens", 2, "total_tokens", 12), false);
        assertEquals(0, o.llm().cacheReadTokens());
        assertEquals(0, o.llm().cacheWriteTokens());
        assertFalse(o.prom().contains("cache_"), o.prom());
        assertEquals(0.0, o.llm().cacheHitShare());
    }

    @Test
    void streamingAnthropicPerCallDelta() throws IOException {
        Out o = run("anthropic", ANTHROPIC, true);
        assertEquals(900, o.llm().cacheReadTokens());
        assertEquals(40, o.llm().cacheWriteTokens());
        assertEquals(900.0 / 1040.0, o.llm().cacheHitShare(), 1e-9);
    }

    @Test
    void streamingOpenAiPerCallDelta() throws IOException {
        Out o = run("openai", OPENAI, true);
        assertEquals(900, o.llm().cacheReadTokens());
        assertEquals(0, o.llm().cacheWriteTokens());
    }
}

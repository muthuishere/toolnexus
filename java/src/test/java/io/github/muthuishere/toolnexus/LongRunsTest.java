package io.github.muthuishere.toolnexus;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SPEC 8E: verify-and-retry, resume after a limit stop (turn-atomic history), compaction prefix. */
class LongRunsTest {

    /** A scripted reply: plain text, or one tool call. */
    private record Reply(String text, String callId, String callName) {
        static Reply say(String t) { return new Reply(t, null, null); }
        static Reply call(String id, String name) { return new Reply(null, id, name); }
    }

    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final AtomicInteger n = new AtomicInteger();

        Server(String style, boolean stream, List<Reply> replies) throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", ex -> {
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Reply r = replies.get(Math.min(n.getAndIncrement(), replies.size() - 1));
                String body = render(style, stream, r);
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                ex.sendResponseHeaders(200, b.length);
                try (var os = ex.getResponseBody()) { os.write(b); }
            });
            http.start();
        }

        String base() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

        @Override public void close() { http.stop(0); }
    }

    private static String sse(Object o) { return "data: " + Json.stringify(o) + "\n\n"; }

    private static String render(String style, boolean stream, Reply r) {
        boolean anth = "anthropic".equals(style);
        if (anth && !stream) {
            Map<String, Object> blk = r.text() != null
                    ? Map.of("type", "text", "text", r.text())
                    : Map.of("type", "tool_use", "id", r.callId(), "name", r.callName(), "input", Map.of());
            return Json.stringify(Map.of("content", List.of(blk),
                    "stop_reason", r.text() != null ? "end_turn" : "tool_use",
                    "usage", Map.of("input_tokens", 3, "output_tokens", 2)));
        }
        if (anth) {
            return sse(Map.of("type", "message_start", "message", Map.of("usage", Map.of("input_tokens", 3))))
                    + sse(Map.of("type", "content_block_start", "index", 0,
                            "content_block", Map.of("type", "text", "text", "")))
                    + sse(Map.of("type", "content_block_delta", "index", 0,
                            "delta", Map.of("type", "text_delta", "text", r.text())))
                    + sse(Map.of("type", "message_delta", "delta", Map.of("stop_reason", "end_turn"),
                            "usage", Map.of("output_tokens", 2)));
        }
        if (!stream) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", "assistant");
            if (r.text() != null) {
                m.put("content", r.text());
            } else {
                m.put("content", null);
                m.put("tool_calls", List.of(Map.of("id", r.callId(), "type", "function",
                        "function", Map.of("name", r.callName(), "arguments", "{}"))));
            }
            return Json.stringify(Map.of("choices", List.of(Map.of("message", m,
                    "finish_reason", r.text() != null ? "stop" : "tool_calls")),
                    "usage", Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)));
        }
        return sse(Map.of("choices", List.of(Map.of("delta", Map.of("content", r.text())))))
                + sse(Map.of("choices", List.of(Map.of("delta", Map.of())),
                        "usage", Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)))
                + "data: [DONE]\n\n";
    }

    private static LlmClient.Options opts(Server s, String style) {
        return new LlmClient.Options().baseUrl(s.base()).style(style).model("m").apiKey("YOUR_KEY_HERE").retries(0);
    }

    private static LlmClient.RunResult go(LlmClient c, boolean stream, String prompt) {
        return stream ? c.stream(prompt, (Toolkit) null, ev -> {}, null) : c.run(prompt);
    }

    private static Toolkit toolkit(Tool... tools) {
        return Toolkit.create(new Toolkit.Options().builtins(false).extraTools(tools));
    }

    private static Tool tool(String name, java.util.function.Supplier<ToolResult> body) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Map<String, Object> inputSchema() { return Map.of("type", "object", "properties", Map.of()); }
            @Override public String source() { return "custom"; }
            @Override public ToolResult execute(Map<String, Object> args, ToolContext ctx) { return body.get(); }
        };
    }

    private static final String[][] LOOPS = {
            {"openai", "false"}, {"openai", "true"}, {"anthropic", "false"}, {"anthropic", "true"}};

    // ---------------- verify-and-retry (all four loops) ----------------

    @Test
    void verifyFailsOnceThenPassesInEveryLoop() throws IOException {
        for (String[] l : LOOPS) {
            boolean stream = Boolean.parseBoolean(l[1]);
            try (Server s = new Server(l[0], stream, List.of(Reply.say("draft"), Reply.say("fixed")))) {
                List<LlmClient.VerifyInput> seen = new ArrayList<>();
                LlmClient c = LlmClient.create(opts(s, l[0]).verify(in -> {
                    seen.add(in);
                    return in.text().equals("fixed")
                            ? new LlmClient.VerifyResult(true, "")
                            : new LlmClient.VerifyResult(false, "fix it");
                }));
                LlmClient.RunResult r = go(c, stream, "go");
                String tag = l[0] + "/" + stream;
                assertEquals("done", r.status, tag);
                assertEquals("fixed", r.text, tag);
                assertEquals(2, r.turns, tag);
                assertNotNull(r.verify, tag);
                assertTrue(r.verify.passed(), tag);
                assertEquals(1, r.verify.retries(), tag);
                assertEquals(2, s.bodies.size(), tag);
                assertTrue(s.bodies.get(1).contains("fix it"), tag + " feedback reaches the model as a user message");
                assertEquals("draft", seen.get(0).text(), tag);
                assertEquals(0, seen.get(0).turn(), tag);
                assertFalse(seen.get(0).messages().isEmpty(), tag);
            }
        }
    }

    @Test
    void verifyExhaustedIsIncompleteVerifyNeverSilentDone() throws IOException {
        for (String[] l : LOOPS) {
            boolean stream = Boolean.parseBoolean(l[1]);
            try (Server s = new Server(l[0], stream, List.of(Reply.say("nope")))) {
                LlmClient c = LlmClient.create(opts(s, l[0]).maxVerifyRetries(2)
                        .verify(in -> new LlmClient.VerifyResult(false, "still wrong")));
                LlmClient.RunResult r = go(c, stream, "go");
                String tag = l[0] + "/" + stream;
                assertEquals("incomplete", r.status, tag);
                assertEquals("verify", r.limit, tag);
                assertTrue(r.resumable, tag);
                assertFalse(r.verify.passed(), tag);
                assertEquals(2, r.verify.retries(), tag);
                assertEquals("still wrong", r.verify.output(), tag);
                assertEquals(3, s.bodies.size(), tag);
            }
        }
    }

    @Test
    void verifyWorksOnTheLastAllowedTurn() throws IOException {
        // maxTurns=1: the only turn answers; a passing verify is done, a failing one is incomplete/verify
        // (no turn remains to retry) - never a silent done.
        try (Server s = new Server("openai", false, List.of(Reply.say("a")))) {
            LlmClient ok = LlmClient.create(opts(s, "openai").maxTurns(1)
                    .verify(in -> new LlmClient.VerifyResult(true, "")));
            LlmClient.RunResult r = ok.run("go");
            assertEquals("done", r.status);
            assertTrue(r.verify.passed());
            LlmClient bad = LlmClient.create(opts(s, "openai").maxTurns(1)
                    .verify(in -> new LlmClient.VerifyResult(false, "bad")));
            LlmClient.RunResult r2 = bad.run("go");
            assertEquals("incomplete", r2.status);
            assertEquals("verify", r2.limit);
            assertEquals(0, r2.verify.retries());
        }
    }

    @Test
    void verifyThrowCountsAsFailureWithErrorText() throws IOException {
        try (Server s = new Server("openai", false, List.of(Reply.say("x"), Reply.say("y")))) {
            AtomicInteger calls = new AtomicInteger();
            LlmClient c = LlmClient.create(opts(s, "openai").verify(in -> {
                if (calls.getAndIncrement() == 0) throw new IllegalStateException("boom-checker");
                return new LlmClient.VerifyResult(true, "");
            }));
            LlmClient.RunResult r = c.run("go");
            assertEquals("done", r.status);
            assertEquals(1, r.verify.retries());
            assertTrue(s.bodies.get(1).contains("boom-checker"));
        }
    }

    @Test
    void verifyPassingFirstTimeLeavesRequestsByteIdentical() throws IOException {
        try (Server a = new Server("openai", false, List.of(Reply.say("hi")));
             Server b = new Server("openai", false, List.of(Reply.say("hi")))) {
            LlmClient.RunResult plain = LlmClient.create(opts(a, "openai")).run("go");
            LlmClient.RunResult checked = LlmClient.create(opts(b, "openai")
                    .verify(in -> new LlmClient.VerifyResult(true, ""))).run("go");
            assertEquals(a.bodies, b.bodies);
            assertEquals(plain.messages, checked.messages);
            assertEquals(plain.text, checked.text);
            assertEquals("done", checked.status);
        }
    }

    @Test
    void absentOptionsLeaveResultFieldsEmpty() throws IOException {
        try (Server s = new Server("openai", false, List.of(Reply.say("hi")))) {
            LlmClient.RunResult r = LlmClient.create(opts(s, "openai")).run("go");
            assertNull(r.verify);
            assertEquals("", r.conversationId);
            assertFalse(r.resumable);
            assertEquals("done", r.status);
        }
    }

    // ---------------- resume after a limit stop ----------------

    @Test
    void incompleteRunPersistsAndResumesByConversationId() throws IOException {
        for (String style : new String[]{"openai", "anthropic"}) {
            try (Server s = new Server(style, false, List.of(
                    Reply.call("c1", "t"), Reply.call("c2", "t"), Reply.say("finished")))) {
                LlmClient c = LlmClient.create(opts(s, style).maxTurns(2));
                Toolkit tk = toolkit(tool("t", () -> ToolResult.ok("r")));
                LlmClient.RunResult r1 = c.ask("start", tk, "conv");
                assertEquals("incomplete", r1.status, style);
                assertEquals("maxTurns", r1.limit, style);
                assertEquals("conv", r1.conversationId, style);
                assertTrue(r1.resumable, style);
                List<Object> stored = c.conversationStore().get("conv");
                assertNotNull(stored, style);
                assertEquals(r1.messages.size(), stored.size(), style);

                LlmClient.RunResult r2 = c.ask("keep going", tk, "conv");
                assertEquals("done", r2.status, style);
                assertEquals("conv", r2.conversationId, style);
                assertFalse(r2.resumable, style);
                assertEquals("finished", r2.text, style);
                // the resumed request carries the earlier turns plus the new prompt
                String last = s.bodies.get(s.bodies.size() - 1);
                assertTrue(last.contains("start") && last.contains("keep going"), style);
            }
        }
    }

    @Test
    void verifyStopPersistsHistoryAndIsResumable() throws IOException {
        try (Server s = new Server("openai", false, List.of(Reply.say("bad"), Reply.say("good")))) {
            LlmClient c = LlmClient.create(opts(s, "openai").maxVerifyRetries(0)
                    .verify(in -> new LlmClient.VerifyResult(in.text().equals("good"), "retry")));
            LlmClient.RunResult r1 = c.ask("go", (Toolkit) null, "v");
            assertEquals("verify", r1.limit);
            assertTrue(r1.resumable);
            assertNotNull(c.conversationStore().get("v"));
            LlmClient.RunResult r2 = c.ask("again", (Toolkit) null, "v");
            assertEquals("done", r2.status);
            assertEquals("good", r2.text);
        }
    }

    /** Every assistant tool call in the stored history has a matching result (turn-atomic). */
    @SuppressWarnings("unchecked")
    private static void assertTurnAtomic(List<Object> stored) {
        List<String> called = new ArrayList<>();
        List<String> answered = new ArrayList<>();
        for (Object o : stored) {
            Map<String, Object> m = (Map<String, Object>) o;
            if ("assistant".equals(m.get("role")) && m.get("tool_calls") instanceof List<?> tcs) {
                for (Object tc : tcs) called.add(String.valueOf(((Map<String, Object>) tc).get("id")));
            }
            if ("tool".equals(m.get("role"))) answered.add(String.valueOf(m.get("tool_call_id")));
        }
        for (String id : called) assertTrue(answered.contains(id), "tool call " + id + " stored without its result: " + stored);
    }

    @Test
    void cancelledMidTurnNeverStoresAToolCallWithoutItsResult() throws Exception {
        try (Server s = new Server("openai", false, List.of(Reply.call("c1", "slow"), Reply.say("x")))) {
            CountDownLatch started = new CountDownLatch(1);
            Tool slow = tool("slow", () -> {
                started.countDown();
                try { Thread.sleep(30_000); } catch (InterruptedException e) { return ToolResult.error("interrupted"); }
                return ToolResult.ok("late");
            });
            LlmClient c = LlmClient.create(opts(s, "openai"));
            LlmClient.CancelToken token = new LlmClient.CancelToken();
            Thread canceller = new Thread(() -> {
                try { started.await(); Thread.sleep(100); } catch (InterruptedException ignored) { }
                token.cancel();
            });
            canceller.start();
            long t0 = System.nanoTime();
            assertThrows(LlmClient.CancelledException.class, () -> c.ask("go", toolkit(slow), "conv", token));
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(10));
            canceller.join();
            List<Object> stored = c.conversationStore().get("conv");
            assertNotNull(stored);
            assertTurnAtomic(stored);
        }
    }

    @Test
    void failingSecondTurnKeepsOnlyWholeTurns() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger n = new AtomicInteger();
        http.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            boolean first = n.getAndIncrement() == 0;
            byte[] b = (first ? render("openai", false, Reply.call("c1", "t")) : "{\"error\":\"down\"}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(first ? 200 : 400, b.length);
            try (var os = ex.getResponseBody()) { os.write(b); }
        });
        http.start();
        try {
            LlmClient c = LlmClient.create(new LlmClient.Options().baseUrl("http://127.0.0.1:" + http.getAddress().getPort())
                    .style("openai").model("m").apiKey("YOUR_KEY_HERE").retries(0));
            assertThrows(RuntimeException.class, () -> c.ask("go", toolkit(tool("t", () -> ToolResult.ok("r"))), "f"));
            List<Object> stored = c.conversationStore().get("f");
            assertNotNull(stored);
            assertTurnAtomic(stored);
        } finally {
            http.stop(0);
        }
    }

    // ---------------- cache-hit share / compaction prefix ----------------

    @Test
    void cacheShareFormula() {
        assertEquals(0.0, LlmClient.MetricEvent.cacheShare("openai", 1000, 0, 0));
        assertEquals(0.9, LlmClient.MetricEvent.cacheShare("openai", 1000, 900, 0), 1e-9);
        assertEquals(900.0 / 1040.0, LlmClient.MetricEvent.cacheShare("anthropic", 100, 900, 40), 1e-9);
        assertEquals(0.0, LlmClient.MetricEvent.cacheShare("anthropic", 0, 0, 0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void compactionKeepsSystemPrefixByteIdenticalAndCutsOnTurnBoundaries() {
        String system = "SYSTEM-PROMPT-PREFIX";
        List<Object> msgs = new ArrayList<>();
        msgs.add(new LinkedHashMap<>(Map.of("role", "system", "content", system)));
        for (int i = 0; i < 8; i++) {
            msgs.add(new LinkedHashMap<>(Map.of("role", "user", "content", "q" + i + " " + "pad ".repeat(40))));
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("role", "assistant");
            a.put("content", null);
            a.put("tool_calls", List.of(Map.of("id", "c" + i, "type", "function",
                    "function", Map.of("name", "t", "arguments", "{}"))));
            msgs.add(a);
            msgs.add(new LinkedHashMap<>(Map.of("role", "tool", "tool_call_id", "c" + i, "content", "r" + i + " " + "d ".repeat(40))));
            msgs.add(new LinkedHashMap<>(Map.of("role", "assistant", "content", "a" + i)));
        }
        List<Map<String, Object>> tools = List.of(Map.of("type", "function", "function", Map.of("name", "t")));
        String toolsBefore = Json.stringify(tools);
        String sysBefore = Json.stringify(msgs.get(0));
        var hook = Compaction.compactor(new Compaction.Options().maxTokens(300).keepTail(120).summarize(h -> "SUMMARY"));
        LlmClient.LLMOverride ov = hook.apply(new LlmClient.BeforeLLMEvent(msgs, tools, "m", 0));
        assertNotNull(ov, "compaction must have run");
        assertEquals(sysBefore, Json.stringify(ov.messages().get(0)), "system message byte-identical");
        assertTrue(ov.tools() == null || toolsBefore.equals(Json.stringify(ov.tools())), "tools untouched");
        assertEquals(toolsBefore, Json.stringify(tools));
        assertTrue(ov.messages().size() < msgs.size());
        // whole turns only: the first kept message after the summary is a user message, and no tool
        // result is orphaned from its assistant tool call
        List<String> called = new ArrayList<>();
        for (Object o : ov.messages()) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("tool_calls") instanceof List<?> tcs) {
                for (Object tc : tcs) called.add(String.valueOf(((Map<String, Object>) tc).get("id")));
            }
            if ("tool".equals(m.get("role"))) assertTrue(called.contains(String.valueOf(m.get("tool_call_id"))), "orphan tool result");
        }
    }
}

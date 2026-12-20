package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.Json;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.NativeTool;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.harness.MockLlm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.github.muthuishere.toolnexus.harness.MockLlm.call;
import static io.github.muthuishere.toolnexus.harness.MockLlm.say;
import static org.junit.jupiter.api.Assertions.*;

class FreehandClientTest {
    private PrintStream origErr;
    private ByteArrayOutputStream err;

    @BeforeEach
    void capture() {
        origErr = System.err;
        err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));
        FreehandClient.resetWarnedForTest();
    }

    @AfterEach
    void restore() { System.setErr(origErr); }

    private static FreehandClient make(MockLlm m, boolean ack) {
        return FreehandClient.create(new FreehandClient.Options()
            .client(m.options().maxTurns(10)).shell(List.of("sh", "-c")).acknowledgeTrusted(ack));
    }

    @Test
    void exposesExactlyBashAndHistoryWithTinyPrompt() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            RunResult res = make(m, true).run("hello");
            assertEquals("done", res.status);
            Map<String, Object> req = m.requests.get(0);
            assertEquals(List.of("bash", "history"), MockLlm.toolNames(req));
            Map<String, Object> sys = MockLlm.messages(req).get(0);
            assertEquals("system", sys.get("role"));
            // the rebuilt client runs over the adapter: the pinned prompt with the history sentence
            String text = String.valueOf(sys.get("content"));
            assertTrue(text.startsWith(FreehandHarness.SYSTEM_PROMPT_WITH_HISTORY.substring(0, 200)), text);
            assertTrue(text.contains("history drop=[call ids]"), text);
            String body = m.bodies.get(0);
            assertTrue(body.contains("timeout_s"));
            assertTrue(body.contains("\"drop\""));
        }
    }

    @Test
    void warnsOnceAndAcknowledgeSilences() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            make(m, true);
            assertFalse(err.toString().contains("trusted mode"), "acknowledgeTrusted silences the trusted-mode warning");
            make(m, false);
            make(m, false);
            String s = err.toString();
            assertTrue(s.contains("trusted mode"));
            assertEquals(s.indexOf("trusted mode"), s.lastIndexOf("trusted mode"), "printed exactly once");
        }
    }

    @Test
    void pruneShrinksLaterRequestKeepsPrefixAndNeverOrphansToolResults() throws Exception {
        String noisy = "yes noisy-build-log-line | head -400";
        List<Function<Map<String, Object>, Map<String, Object>>> steps = List.of(
            r -> call("c1", "bash", Map.of("command", noisy)),
            r -> call("c2", "bash", Map.of("command", noisy)),
            r -> call("c3", "history", Map.of("prune", true)),
            r -> call("c4", "bash", Map.of("command", "echo ok")),
            r -> say("done"));
        try (MockLlm m = new MockLlm(steps)) {
            RunResult res = make(m, true).run("build and test");
            assertEquals("done", res.status);
            assertEquals(5, m.requests.size());
            int before = m.bodies.get(2).length();   // request that carries the history call's turn (not yet pruned)
            int after = m.bodies.get(3).length();    // first request after history ran
            assertTrue(after < before / 2, "later request shrinks: " + before + " -> " + after);
            assertTrue(m.bodies.get(4).length() < before, "stays small");

            // prefix (system message + tools) byte-identical across every request
            String prefix0 = Json.stringify(MockLlm.messages(m.requests.get(0)).get(0)) + Json.stringify(m.requests.get(0).get("tools"));
            for (Map<String, Object> req : m.requests) {
                assertEquals(prefix0, Json.stringify(MockLlm.messages(req).get(0)) + Json.stringify(req.get("tools")));
            }
            assertTrue(m.bodies.get(0).contains("transcript.json"), "the prompt names the transcript file");
            // pruned request: old tool outputs stubbed, last two messages untouched
            List<Map<String, Object>> msgs = MockLlm.messages(m.requests.get(3));
            int n = msgs.size();
            int stubs = 0;
            for (int i = 0; i < n; i++) {
                if ("tool".equals(msgs.get(i).get("role"))) {
                    boolean stub = String.valueOf(msgs.get(i).get("content")).startsWith("[pruned by model");
                    if (i < n - 2) { assertTrue(stub, "old tool output stubbed at " + i); stubs++; }
                    else assertFalse(stub, "last turn untouched at " + i);
                }
            }
            assertTrue(stubs >= 2);
            // never orphan: every assistant tool_call id has a tool result and vice versa
            for (Map<String, Object> req : m.requests) {
                Set<Object> called = new HashSet<>(), answered = new HashSet<>();
                List<Map<String, Object>> ms = MockLlm.messages(req);
                for (Map<String, Object> msg : ms) {
                    if (msg.get("tool_calls") instanceof List<?> tcs)
                        for (Object tc : tcs) called.add(((Map<?, ?>) tc).get("id"));
                    if ("tool".equals(msg.get("role"))) answered.add(msg.get("tool_call_id"));
                }
                // a request is sent after the assistant call is answered, so sets must match exactly
                assertEquals(called, answered);
            }
        }
    }

    @Test
    void withoutPruneNothingIsStubbed() throws Exception {
        String noisy = "yes noisy-build-log-line | head -400";
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "bash", Map.of("command", noisy)),
            r -> call("c2", "bash", Map.of("command", "echo ok")),
            r -> say("done")))) {
            make(m, true).run("go");
            for (String b : m.bodies) assertFalse(b.contains("pruned by model"));
        }
    }

    @Test
    void bashTimeoutKillsTheCommand() throws Exception {
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "bash", Map.of("command", "echo start; sleep 30", "timeout_seconds", 0.4)),
            r -> say("done")))) {
            long t0 = System.currentTimeMillis();
            RunResult res = make(m, true).run("go");
            assertTrue(System.currentTimeMillis() - t0 < 10_000, "did not wait for sleep 30");
            String tool = "";
            for (Map<String, Object> msg : MockLlm.messages(m.requests.get(1))) {
                if ("tool".equals(msg.get("role"))) tool = String.valueOf(msg.get("content"));
            }
            assertTrue(tool.contains("start") && tool.contains("[killed after"), tool);
            assertEquals("done", res.status);
        }
    }

    @Test
    void defaultClientIsUnchanged() throws Exception {
        // creating the style first must not leak into a plain client
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            make(m, true);
            Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false)).register(
                NativeTool.of("echo", "echo", Map.of("type", "object", "properties", Map.of()), a -> "x"));
            LlmClient.Options o = m.options();
            RunResult res = LlmClient.create(o).run("hello", tk);
            assertEquals("done", res.status);
            Map<String, Object> req = m.requests.get(0);
            assertEquals(List.of("echo"), MockLlm.toolNames(req));
            List<Map<String, Object>> msgs = MockLlm.messages(req);
            assertEquals(1, msgs.size());
            assertEquals("user", msgs.get(0).get("role"));
            assertNull(o.hooks);
            assertNull(o.systemPrompt);
        }
    }
}

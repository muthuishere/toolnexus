package io.github.muthuishere.toolnexus.harness.codemode;

import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.Hooks;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.NativeTool;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.harness.MockLlm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.muthuishere.toolnexus.harness.MockLlm.call;
import static io.github.muthuishere.toolnexus.harness.MockLlm.say;
import static org.junit.jupiter.api.Assertions.*;

class CodeModeClientTest {
    private PrintStream origErr;
    private ByteArrayOutputStream err;

    @BeforeEach
    void capture() {
        origErr = System.err;
        err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));
        CodeModeClient.resetWarnedForTest();
    }

    @AfterEach
    void restore() { System.setErr(origErr); }

    private static Map<String, Object> obj() { return Map.of("type", "object", "properties", Map.of()); }

    private static Toolkit inner() {
        return Toolkit.create(new Toolkit.Options().builtins(false)).register(
            NativeTool.of("add", "add two numbers", obj(),
                a -> String.valueOf(((Number) a.get("a")).intValue() + ((Number) a.get("b")).intValue())),
            NativeTool.of("slow", "sleeps 400ms", obj(), a -> {
                try { Thread.sleep(400); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return "slept";
            }));
    }

    private static CodeModeClient make(MockLlm m, Toolkit tk, Duration timeout) {
        return CodeModeClient.create(new CodeModeClient.Options()
            .client(m.options().maxTurns(8)).tools(tk).scriptTimeout(timeout).acknowledgeTrusted(true));
    }

    /** Content of the n-th tool message of the last request. */
    private static String toolMsg(MockLlm m, int n) {
        List<Map<String, Object>> ms = MockLlm.messages(m.requests.get(m.requests.size() - 1));
        int seen = 0;
        for (Map<String, Object> x : ms) if ("tool".equals(x.get("role")) && seen++ == n) return String.valueOf(x.get("content"));
        throw new AssertionError("no tool message " + n);
    }

    private static final String SUM = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))";

    @Test
    void modelSeesOnlyReplAndPollAndPromptListsInnerTools() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            make(m, inner(), Duration.ofSeconds(30)).run("hello");
            Map<String, Object> req = m.requests.get(0);
            assertEquals(List.of("REPL", "Poll"), MockLlm.toolNames(req));
            String sys = String.valueOf(MockLlm.messages(req).get(0).get("content"));
            assertTrue(sys.startsWith(CodeModeClient.PROMPT));
            assertTrue(sys.endsWith("add, slow"), sys);
            String body = m.bodies.get(0);
            assertTrue(body.contains("\"detach\""));
        }
    }

    @Test
    void promiseAllFansOutInParallelAndRpcReachesTheToolkit() throws Exception {
        String js = "const t=Date.now();const xs=await Promise.all([tools.slow({}),tools.slow({}),tools.slow({})]);log(xs.join(','),Date.now()-t<1000)";
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "REPL", Map.of("code", SUM)),
            r -> call("c2", "REPL", Map.of("code", js)),
            r -> say("done")))) {
            RunResult res = make(m, inner(), Duration.ofSeconds(30)).run("go");
            assertEquals("done", res.status);
            assertEquals("sum 3,30", toolMsg(m, 0));
            assertEquals("slept,slept,slept true", toolMsg(m, 1), "three 400ms calls ran concurrently");
        }
    }

    @Test
    void detachThenPoll() throws Exception {
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "REPL", Map.of("code", SUM, "detach", true)),
            r -> call("c2", "Poll", Map.of()),
            r -> call("c3", "Poll", Map.of()),
            r -> say("done")))) {
            RunResult res = make(m, inner(), Duration.ofSeconds(30)).run("go");
            assertEquals("done", res.status);
            assertEquals("script 1 detached; call Poll", toolMsg(m, 0));
            assertEquals("script 1: sum 3,30", toolMsg(m, 1));
            assertEquals("(no pending events)", toolMsg(m, 2));
        }
    }

    @Test
    void throwingScriptReturnsErrorText() throws Exception {
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "REPL", Map.of("code", "log('before'); throw new Error('boom')")),
            r -> say("done")))) {
            RunResult res = make(m, inner(), Duration.ofSeconds(30)).run("go");
            assertEquals("done", res.status);
            assertEquals("before\nerror: boom", toolMsg(m, 0));
        }
    }

    @Test
    void hangingScriptTimesOutAndChildIsKilled() throws Exception {
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "REPL", Map.of("code", "log('pid', process.pid); await new Promise(()=>{});")),
            r -> say("done")))) {
            long t0 = System.currentTimeMillis();
            RunResult res = make(m, inner(), Duration.ofMillis(700)).run("go");
            assertTrue(System.currentTimeMillis() - t0 < 15_000);
            assertEquals("done", res.status);
            String out = toolMsg(m, 0);
            assertTrue(out.contains("error: script timed out"), out);
            Matcher mt = Pattern.compile("pid (\\d+)").matcher(out);
            assertTrue(mt.find(), out);
            long pid = Long.parseLong(mt.group(1));
            long deadline = System.currentTimeMillis() + 3000;
            while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.currentTimeMillis() < deadline) Thread.sleep(25);
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "no orphaned node process " + pid);
        }
    }

    @Test
    void missingRuntimeIsAClearError() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () ->
                CodeModeClient.create(new CodeModeClient.Options().client(m.options()).tools(inner())
                    .node("definitely-not-a-runtime-xyz").acknowledgeTrusted(true)));
            assertTrue(e.getMessage().contains("codemode: runtime \"definitely-not-a-runtime-xyz\" not found"), e.getMessage());
        }
    }

    @Test
    void warnsOnceAndAcknowledgeSilences() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            make(m, inner(), Duration.ofSeconds(5));
            assertEquals("", err.toString());
            for (int i = 0; i < 2; i++)
                CodeModeClient.create(new CodeModeClient.Options().client(m.options()).tools(inner()));
            String s = err.toString();
            assertTrue(s.contains("trusted mode"));
            assertEquals(s.indexOf("trusted mode"), s.lastIndexOf("trusted mode"));
        }
    }

    @Test
    void innerCallsSkipHooksOnlyOuterReplPasses() throws Exception {
        AtomicInteger outer = new AtomicInteger();
        try (MockLlm m = new MockLlm(List.of(
            r -> call("c1", "REPL", Map.of("code", SUM)),
            r -> say("done")))) {
            LlmClient.Options o = m.options().maxTurns(8);
            o.hooks(new Hooks().beforeTool(ev -> { outer.incrementAndGet(); return null; }));
            CodeModeClient c = CodeModeClient.create(new CodeModeClient.Options().client(o).tools(inner()).acknowledgeTrusted(true));
            c.run("go");
            assertEquals(1, outer.get(), "beforeTool saw REPL only, not the two inner add calls");
        }
    }

    @Test
    void defaultClientIsUnchanged() throws Exception {
        try (MockLlm m = new MockLlm(List.of(r -> say("hi")))) {
            make(m, inner(), Duration.ofSeconds(5));
            LlmClient.Options o = m.options();
            Toolkit tk = inner();
            RunResult res = LlmClient.create(o).run("hello", tk);
            assertEquals("done", res.status);
            assertEquals(List.of("add", "slow"), MockLlm.toolNames(m.requests.get(0)));
            assertEquals(1, MockLlm.messages(m.requests.get(0)).size());
            assertNull(o.systemPrompt);
        }
    }
}

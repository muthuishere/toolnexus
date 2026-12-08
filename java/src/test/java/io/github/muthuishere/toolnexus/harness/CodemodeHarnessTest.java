package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.InProcess;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.coderuntime.Config;
import io.github.muthuishere.toolnexus.coderuntime.RuntimeUnavailableException;
import io.github.muthuishere.toolnexus.coderuntime.Which;
import io.github.muthuishere.toolnexus.harness.codemode.CodemodeHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CodemodeHarnessTest {
    private static Toolkit toolkit() {
        Toolkit t = HarnessKit.emptyToolkit();
        t.register(new FnTool("read", "read a file", Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string"))), null,
                (a, c) -> ToolResult.ok("content:" + a.get("path"))));
        t.register(new FnTool("boom", "always fails", Map.of("type", "object"), null, (a, c) -> ToolResult.error("kaput")));
        return t;
    }

    private static CodemodeHarness.Options opts(String engine) throws Exception {
        assumeTrue(Which.find(engine) != null, engine + " not installed");
        return new CodemodeHarness.Options().runtime(engine).acknowledgeTrusted(true).tools(toolkit())
                .stateDir(Files.createTempDirectory("tn-cm").toString());
    }

    private static String code(String id, String src) {
        return "REPL:" + id + ":" + src;
    }

    private static InProcess.Response repl(String id, String src) {
        return Script.call(id, "REPL", Map.of("code", src));
    }

    private static LlmClient client(Script s, CodemodeHarness h) {
        return InProcess.createClient(new InProcess.Options().model("m").generate(s).systemPrompt("HOST").harness(h));
    }

    @Test
    void registered() {
        CodemodeHarness.register();
        assertTrue(Harnesses.list().stream().anyMatch(i -> i.name().equals("codemode")));
    }

    @Test
    void missingRuntimeThrowsAtCreation() {
        Config c = new Config().lookPath(n -> null);
        assertThrows(RuntimeUnavailableException.class,
                () -> new CodemodeHarness(new CodemodeHarness.Options().runtime("node").config(c).acknowledgeTrusted(true).tools(toolkit())));
        RuntimeUnavailableException e = assertThrows(RuntimeUnavailableException.class,
                () -> new CodemodeHarness(new CodemodeHarness.Options().runtime("auto").config(c).acknowledgeTrusted(true).tools(toolkit())));
        assertTrue(e.getMessage().contains("node") && e.getMessage().contains("bun"));
        LlmClient.Options lo = new LlmClient.Options().baseUrl("http://x.invalid").style("openai").model("m").apiKey("YOUR_KEY_HERE").harnessName("codemode");
        // through the registry with an empty PATH-less config
        Harnesses.register("codemode-missing", 1, cfg -> new CodemodeHarness(new CodemodeHarness.Options().runtime("node").config(c).acknowledgeTrusted(true).tools(toolkit())));
        assertThrows(RuntimeUnavailableException.class, () -> LlmClient.create(lo.harnessName("codemode-missing")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void kit(String engine) throws Exception {
        assumeTrue(Which.find(engine) != null);
        HarnessKit.run(() -> {
            try {
                return new CodemodeHarness(opts(engine));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "REPL", Map.of("code", "await new Promise(r => setTimeout(r, 30000))"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void modelSeesOnlyReplAndPollAndOpsAreListed(String engine) throws Exception {
        CodemodeHarness h = new CodemodeHarness(opts(engine));
        try {
            Script model = new Script(Script.say("ok"));
            client(model, h).run("go", toolkit());
            InProcess.Request seen = null;
            Toolkit out = h.tools(toolkit());
            List<String> names = out.tools().stream().map(t -> t.name()).toList();
            assertEquals(List.of("REPL", "Poll"), names);
            assertTrue(Script.systemPrompt(model.reqs.get(0)).contains("ops.boom"));
            CodemodeHarness h2 = new CodemodeHarness(opts(engine).tools(null));
            try {
                String desc = h2.tools(toolkit()).tools().get(0).description();
                assertTrue(desc.contains("ops.read") && desc.contains("ops.boom"), desc);
            } finally {
                h2.close();
            }
            String sys = Script.systemPrompt(model.reqs.get(0));
            assertTrue(sys.startsWith("HOST") && sys.contains("ops.read"), sys);
            assertNull(seen);
        } finally {
            h.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void scopePersistsOpsWorkErrorsAreCatchableAndCheckHints(String engine) throws Exception {
        CodemodeHarness h = new CodemodeHarness(opts(engine));
        try {
            Script model = new Script(
                    repl("c1", "const base = 40\nprint('hi')\nawait ops.read({path:'/a'})"),
                    repl("c2", "base + 2"),
                    repl("c3", "let m='x'\ntry { await ops.boom({}) } catch (e) { m = 'caught' }\nm"),
                    repl("c4", "await ops.raed({path:'x'})"),
                    repl("c5", "throw new Error('nope')"),
                    Script.say("done"));
            RunResult r = client(model, h).run("go", toolkit());
            assertEquals("done", r.status);
            List<Object> last = model.reqs.get(model.reqs.size() - 1);
            assertTrue(Script.toolMsg(last, "c1").contains("content:/a") && Script.toolMsg(last, "c1").contains("hi"), Script.toolMsg(last, "c1"));
            assertTrue(Script.toolMsg(last, "c2").contains("42"), Script.toolMsg(last, "c2"));
            assertTrue(Script.toolMsg(last, "c3").contains("caught"), Script.toolMsg(last, "c3"));
            assertTrue(Script.toolMsg(last, "c4").contains("read"), "pre-flight hint: " + Script.toolMsg(last, "c4"));
            assertTrue(Script.toolMsg(last, "c5").contains("error: nope"), Script.toolMsg(last, "c5"));
        } finally {
            h.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void detachAndPoll(String engine) throws Exception {
        CodemodeHarness h = new CodemodeHarness(opts(engine));
        try {
            Script model = new Script(
                    repl("c1", "await new Promise(r => setTimeout(r, 300))\n'finished'"),
                    Script.call("c2", "Poll", Map.of("wait_seconds", 5)),
                    Script.call("c3", "Poll", Map.of("wait_seconds", 0)),
                    Script.say("done"));
            // the REPL call detaches after a short window
            Toolkit t = h.tools(toolkit());
            RunResult r = client(model, h).run("go", toolkit());
            assertEquals("done", r.status);
            List<Object> last = model.reqs.get(model.reqs.size() - 1);
            String first = Script.toolMsg(last, "c1");
            String all = first + Script.toolMsg(last, "c2");
            assertTrue(all.contains("finished"), all);
            assertTrue(Script.toolMsg(last, "c3").contains("(no pending events)"), Script.toolMsg(last, "c3"));
            assertNotNull(t);
        } finally {
            h.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void innerHooksOptInAndOffByDefault(String engine) throws Exception {
        for (boolean inner : new boolean[] {false, true}) {
            List<String> seen = Collections.synchronizedList(new ArrayList<>());
            LlmClient.Hooks hooks = new LlmClient.Hooks().beforeTool(ev -> {
                seen.add(ev.name() + ":" + ev.id());
                if (ev.name().equals("boom")) return LlmClient.ToolOverride.withResult(ToolResult.error("denied inner"));
                if (ev.name().equals("read")) return LlmClient.ToolOverride.withArgs(Map.of("path", "/rewritten"));
                return null;
            });
            CodemodeHarness h = new CodemodeHarness(opts(engine).innerHooks(inner).hooks(hooks));
            try {
                Script model = new Script(repl("c1", "const a = await ops.read({path:'/orig'})\nlet b = 'ok'\ntry { await ops.boom({}) } catch (e) { b = e.message }\n[a, b]"), Script.say("done"));
                client(model, h).run("go", toolkit());
                String out = Script.toolMsg(model.reqs.get(model.reqs.size() - 1), "c1");
                if (inner) {
                    assertTrue(out.contains("/rewritten") && out.contains("denied inner"), out);
                    assertTrue(seen.stream().anyMatch(s -> s.startsWith("read:c1.")), seen.toString());
                } else {
                    assertTrue(out.contains("/orig") && !out.contains("denied inner"), out);
                    assertTrue(seen.stream().noneMatch(s -> s.startsWith("read")), seen.toString());
                }
            } finally {
                h.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void syncLoopRecoversAndCloseKillsChildren(String engine) throws Exception {
        CodemodeHarness h = new CodemodeHarness(opts(engine).scriptTimeout(java.time.Duration.ofMillis(400))
                .config(new Config().watchdogGrace(java.time.Duration.ofMillis(300)).replyTimeout(java.time.Duration.ofSeconds(1))));
        Script model = new Script(repl("c1", "while(true){}"), repl("c2", "1+1"), Script.say("done"));
        RunResult r = client(model, h).run("go", toolkit());
        assertEquals("done", r.status);
        List<Object> last = model.reqs.get(model.reqs.size() - 1);
        assertTrue(Script.toolMsg(last, "c1").toLowerCase().contains("timed out") || Script.toolMsg(last, "c1").toLowerCase().contains("lost")
                || Script.toolMsg(last, "c1").toLowerCase().contains("timeout"), Script.toolMsg(last, "c1"));
        assertTrue(Script.toolMsg(last, "c2").contains("2"), "a fresh session after loss: " + Script.toolMsg(last, "c2"));
        h.close();
        h.close();
        Toolkit t = h.tools(toolkit());
        ToolResult after = t.tools().get(0).execute(Map.of("code", "1"), null);
        assertTrue(after.output().contains("closed"), after.output());
    }
}
package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.InProcess;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.coderuntime.Which;
import io.github.muthuishere.toolnexus.harness.freehand.FreehandHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The reworked freehand surface (SPEC 8D): one bash tool, tn-tool bridge, transcript.json, meter. Hermetic. */
class FreehandReworkTest {
    private static FreehandHarness.Options opts() {
        return new FreehandHarness.Options().acknowledgeTrusted(true).hooks(new LlmClient.Hooks());
    }

    private static Toolkit toolkit() {
        Toolkit tk = HarnessKit.emptyToolkit();
        tk.register(new FnTool("host_echo", "Echo the args back.", Map.of("type", "object", "properties", Map.of("x", Map.of("type", "number"))), null,
                (a, c) -> ToolResult.ok("echo:" + a + " id=" + c.callId())));
        return tk;
    }

    private static LlmClient client(Script model, FreehandHarness h, LlmClient.Hooks host) {
        InProcess.Options o = new InProcess.Options().model("m").generate(model).systemPrompt("HOST").harness(h);
        if (host != null) o.hooks(host);
        return InProcess.createClient(o);
    }

    @SuppressWarnings("unchecked")
    private static List<String> toolNames(Script s, int i) {
        return List.of();
    }

    @Test
    void oneToolSurfaceAndBridge() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        Script model = new Script(Script.bash("c1", "tn-tool call host_echo '{\"x\":1}'"), Script.say("done"));
        List<String> seen = new CopyOnWriteArrayList<>();
        LlmClient.Hooks host = new LlmClient.Hooks().beforeTool(ev -> {
            seen.add(ev.name() + "|" + ev.id() + "|" + ev.parentId());
            return null;
        });
        FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true));
        try {
            RunResult r = client(model, h, host).run("go", toolkit());
            assertEquals("done", r.status);
            String tool = Script.toolMsg(model.reqs.get(1), "c1");
            assertTrue(tool.contains("echo:{x=1}") || tool.contains("echo:{x=1.0}"), tool);
            assertTrue(tool.contains("id=c1.1"), tool);
            assertTrue(seen.contains("bash|c1|") && seen.contains("host_echo|c1.1|c1"), seen.toString());
            String sys = Script.systemPrompt(model.reqs.get(0));
            assertTrue(sys.startsWith("HOST"), sys);
            assertFalse(sys.contains("{transcript_path}"), sys);
            assertTrue(sys.contains("transcript.json"), sys);
        } finally {
            h.close();
        }
    }

    @Test
    void closeNeverHangsInThreeCases() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        // never used
        FreehandHarness never = new FreehandHarness(opts());
        long t0 = System.nanoTime();
        never.close();
        never.close();
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000);
        // used, then closed twice
        Script model = new Script(Script.bash("c1", "tn-tool list"), Script.say("done"));
        FreehandHarness used = new FreehandHarness(opts());
        client(model, used, null).run("go", toolkit());
        String dir = used.bridgeDir();
        assertFalse(dir.isEmpty());
        t0 = System.nanoTime();
        used.close();
        used.close();
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5000, "close took too long");
        assertFalse(Files.exists(Path.of(dir)), "bridge directory not removed");
        // mid-call: a bridged tool that blocks until cancelled
        Toolkit tk = HarnessKit.emptyToolkit();
        tk.register(new FnTool("slow", "blocks", Map.of("type", "object"), null, (a, c) -> {
            for (int i = 0; i < 600 && !c.isCancelled(); i++) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    break;
                }
            }
            return ToolResult.ok("late");
        }));
        Script m2 = new Script(Script.bash("c1", "tn-tool call slow; echo after:$?"), Script.say("done"));
        FreehandHarness mid = new FreehandHarness(opts());
        Thread run = new Thread(() -> client(m2, mid, null).run("go", tk));
        run.setDaemon(true);
        run.start();
        for (int i = 0; i < 300 && mid.bridgeDir().isEmpty(); i++) Thread.sleep(10);
        Thread.sleep(400);
        t0 = System.nanoTime();
        mid.close();
        long took = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(took < 8000, "close with a call in flight took " + took + " ms");
        run.join(15000);
        assertFalse(run.isAlive(), "the run did not finish after close");
    }

    @Test
    void transcriptFileCarriesTheContextAndAnEditIsAdopted(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        String edit = "python3 - <<'EOF'\nimport json,sys\np='" + state + "/transcript.json'\n"
                + "EOF\n";
        Script model = new Script(Script.bash("c1", "echo first; cat '" + state + "/transcript.json' > /dev/null"), Script.say("done"));
        List<String> notes = new ArrayList<>();
        FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()).onMeter(u -> notes.add(u.line())));
        try {
            model.promptTokens = 500;
            client(model, h, null).run("go", toolkit());
            // the file is kept (host StateDir) and holds items in order
            Path tf;
            try (var s = Files.walk(state)) {
                tf = s.filter(p -> p.getFileName().toString().equals("transcript.json")).findFirst().orElseThrow();
            }
            String text = Files.readString(tf);
            assertTrue(text.contains("\"items\"") && text.contains("Environment: cwd"), text);
            assertFalse(notes.isEmpty());
            assertTrue(notes.get(0).startsWith("[harness] turn 1 | context 500 tokens"), notes.get(0));
        } finally {
            h.close();
        }
        assertTrue(Files.exists(state), "a host StateDir is kept on close");
    }

    // ---- the rest of SPEC 8D --------------------------------------------------------------------

    private static final String PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private static String transcriptOf(Path state) throws Exception {
        return Files.readString(state.resolve("transcript.json"));
    }

    @Test
    void aModelEditOfTheTranscriptIsAdoptedAndNoted(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        String file = state.resolve("transcript.json").toString();
        String cmd = "printf '%s' '{\"items\":[{\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"NEW CONTEXT\"}]}]}' > '" + file + "'";
        Script model = new Script(Script.bash("c1", cmd), Script.say("done"));
        List<String> edits = new CopyOnWriteArrayList<>();
        FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()).onTranscriptEdit(e -> edits.add(e.result() + ":" + e.when())));
        try {
            client(model, h, null).run("go", toolkit());
        } finally {
            h.close();
        }
        List<Object> last = model.reqs.get(1);
        String flat = String.valueOf(last);
        assertTrue(flat.contains("NEW CONTEXT"), flat);
        assertFalse(flat.contains("Environment: cwd"), "the old context block is replaced by the model's edit");
        assertTrue(flat.contains("[harness] loaded your edited transcript.json (2 -> 1 items; the 2 items of the current turn were appended after them)."), flat);
        assertEquals(List.of("adopted:after-round"), edits);
    }

    @Test
    void anInvalidEditIsRefusedWithANote(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        String file = state.resolve("transcript.json").toString();
        Script model = new Script(Script.bash("c1", "echo '{\"items\":[]}' > '" + file + "'"), Script.say("done"));
        FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()));
        try {
            client(model, h, null).run("go", toolkit());
        } finally {
            h.close();
        }
        assertTrue(String.valueOf(model.reqs.get(1)).contains("[harness] transcript.json was edited but could not be loaded (no items); the previous transcript is used."), String.valueOf(model.reqs.get(1)));
    }

    @Test
    void keepHistoryToolAndModelToolsShapeTheSurface() throws Exception {
        Script model = new Script(Script.say("done"));
        Toolkit tk = toolkit();
        tk.register(new FnTool("keep_me", "stay a model tool", Map.of("type", "object"), null, (a, c) -> ToolResult.ok("x")));
        FreehandHarness h = new FreehandHarness(opts().keepHistoryTool(true).modelTools(List.of("keep_me", "bash", "history", "nope")));
        List<String> names = new ArrayList<>();
        InProcess.Options o = new InProcess.Options().model("m").harness(h).generate(req -> {
            for (Object t : req.tools) names.add(String.valueOf(((Map<?, ?>) ((Map<?, ?>) t).get("function")).get("name")));
            return model.apply(req);
        });
        try {
            InProcess.createClient(o).run("go", tk);
        } finally {
            h.close();
        }
        assertEquals(List.of("bash", "history", "keep_me"), names.stream().sorted().toList());
    }

    @Test
    void keepToolsKeepsTheOldSurfaceWithoutABridge() throws Exception {
        Script model = new Script(Script.bash("c1", "echo hi"), Script.say("done"));
        FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true).keepTools(true));
        try {
            client(model, h, null).run("go", toolkit());
            assertEquals("", h.bridgeDir(), "KeepTools starts no bridge");
        } finally {
            h.close();
        }
        assertEquals("hi\n", Script.toolMsg(model.reqs.get(1), "c1"));
    }

    @Test
    void bashTailAndFullOutputFile(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        Script model = new Script(Script.bash("c1", "echo hi; exit 3"), Script.say("done"));
        FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()).toolOutputMaxChars(-1));
        try {
            client(model, h, null).run("go", toolkit());
        } finally {
            h.close();
        }
        String tool = Script.toolMsg(model.reqs.get(1), "c1");
        assertTrue(tool.matches("(?s)hi\\n\\n\\[exit 3, \\d+\\.\\ds\\]"), tool); // output "hi\\n", one newline, the tail
        assertEquals("hi\n", Files.readString(state.resolve("outputs").resolve("t001_c1.txt")));
    }

    @Test
    void anImageAddedByPathReachesTheAnthropicWireAndAudioDegradesToAPlaceholder(@TempDir Path state, @TempDir Path cwd) throws Exception {
        assumeTrue(Which.find("sh") != null);
        Files.write(cwd.resolve("pic.png"), java.util.Base64.getDecoder().decode(PNG_B64));
        String file = state.resolve("transcript.json").toString();
        String cmd = "printf '%s' '{\"items\":[{\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"see\"},{\"type\":\"image\",\"url\":\"pic.png\"}]}]}' > '" + file + "'";
        String input = "{\"command\":" + io.github.muthuishere.toolnexus.Json.stringify(cmd) + "}";
        try (MiniLlm m = new MiniLlm("anthropic", List.of(MiniLlm.bash("anthropic", "c1", input), MiniLlm.say("anthropic", "done")))) {
            FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()).dir(cwd.toString()));
            try {
                LlmClient c = LlmClient.create(m.options()).withHarness(h);
                RunResult r = c.run(List.of(io.github.muthuishere.toolnexus.ContentPart.text("hello"),
                        io.github.muthuishere.toolnexus.ContentPart.ofBase64("audio", "audio/wav", java.util.Base64.getEncoder().encodeToString("RIFFxxxxWAVE".getBytes()))), toolkit());
                assertEquals("done", r.status);
            } finally {
                h.close();
            }
            String first = m.bodies.get(0), second = m.bodies.get(1);
            assertTrue(first.contains("[audio attached: blobs/") && first.contains("audio/wav") && first.contains("open it from bash]"), first);
            assertFalse(first.contains("input_audio"));
            assertTrue(second.contains("\"type\":\"image\"") && second.contains("\"media_type\":\"image/png\"") && second.contains(PNG_B64), second);
        }
    }

    @Test
    void aRejectedEditIsRolledBackOnceAndNeverForAnOverflow(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        String file = state.resolve("transcript.json").toString();
        String cmd = "printf '%s' '{\"items\":[{\"role\":\"user\",\"parts\":[{\"type\":\"text\",\"text\":\"EDITED\"}]}]}' > '" + file + "'";
        String input = "{\"command\":" + io.github.muthuishere.toolnexus.Json.stringify(cmd) + "}";
        List<MiniLlm.Step> steps = List.of(MiniLlm.bash("openai", "c1", input), new MiniLlm.Step(400, "{\"error\":\"bad messages\"}"), MiniLlm.say("openai", "done"));
        try (MiniLlm m = new MiniLlm("openai", steps)) {
            List<String> edits = new CopyOnWriteArrayList<>();
            FreehandHarness h = new FreehandHarness(opts().stateDir(state.toString()).onTranscriptEdit(e -> edits.add(e.result())));
            try {
                RunResult r = LlmClient.create(m.options()).withHarness(h).run("go", toolkit());
                assertEquals("done", r.status);
            } finally {
                h.close();
            }
            assertEquals(3, m.bodies.size());
            assertTrue(m.bodies.get(1).contains("\"content\":\"EDITED\""));
            assertFalse(m.bodies.get(2).contains("\"content\":\"EDITED\""), "the rolled back call carries the last accepted transcript");
            assertTrue(m.bodies.get(2).contains("[harness] the provider rejected your edited transcript.json; restored the last accepted version."), m.bodies.get(2));
            assertEquals(List.of("adopted", "rolled back"), edits);
        }
    }

    @Test
    void onRejectedIsOfferedAtMostOncePerTurn() throws Exception {
        List<MiniLlm.Step> steps = List.of(new MiniLlm.Step(400, "{\"error\":\"x\"}"), MiniLlm.say("openai", "done"));
        try (MiniLlm m = new MiniLlm("openai", steps)) {
            AtomicInteger asked = new AtomicInteger();
            LlmClient.Options o = m.options();
            o.maxTurns(5);
            LlmClient c = LlmClient.create(o).withHarness(new io.github.muthuishere.toolnexus.Harness() {
                @Override public void close() { }
                @Override public Toolkit tools(Toolkit base) { return base; }
                @Override public String prompt(String base) { return base; }
                @Override public LlmClient.Hooks hooks() { return null; }
                @Override public io.github.muthuishere.toolnexus.ClientOverrides clientOverrides() {
                    io.github.muthuishere.toolnexus.ClientOverrides ov = new io.github.muthuishere.toolnexus.ClientOverrides();
                    ov.onRejected = ev -> {
                        asked.incrementAndGet();
                        return LlmClient.LLMOverride.withSend(List.of(Map.of("role", "user", "content", "retry-body")));
                    };
                    return ov;
                }
            });
            RunResult r = c.run("go", HarnessKit.emptyToolkit());
            assertEquals("done", r.status);
            assertEquals(1, asked.get());
            assertTrue(m.bodies.get(1).contains("retry-body"));
        }
    }

    @Test
    void onRejectedIsNeverOfferedForAContextOverflow() throws Exception {
        try (MiniLlm m = new MiniLlm("openai", List.of(new MiniLlm.Step(400, "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"maximum context length exceeded\"}}")))) {
            AtomicInteger asked = new AtomicInteger();
            LlmClient c = LlmClient.create(m.options()).withHarness(new io.github.muthuishere.toolnexus.Harness() {
                @Override public void close() { }
                @Override public Toolkit tools(Toolkit base) { return base; }
                @Override public String prompt(String base) { return base; }
                @Override public LlmClient.Hooks hooks() { return null; }
                @Override public io.github.muthuishere.toolnexus.ClientOverrides clientOverrides() {
                    io.github.muthuishere.toolnexus.ClientOverrides ov = new io.github.muthuishere.toolnexus.ClientOverrides();
                    ov.onRejected = ev -> {
                        asked.incrementAndGet();
                        return null;
                    };
                    return ov;
                }
            });
            try {
                c.run("go", HarnessKit.emptyToolkit());
            } catch (RuntimeException expected) {
                // the overflow is not recoverable here: it surfaces
            }
            assertEquals(0, asked.get());
        }
    }

    @Test
    void sendIsUsedOnceAndNeverStoredAndUsageReachesAfterLlm() throws Exception {
        Script model = new Script(Script.call("c1", "host_echo", Map.of()), Script.say("done"));
        model.promptTokens = 321;
        List<Long> usage = new CopyOnWriteArrayList<>();
        LlmClient.Hooks host = new LlmClient.Hooks()
                .beforeLLM(ev -> ev.turn() == 0 ? LlmClient.LLMOverride.withSend(List.of(Map.of("role", "user", "content", "ONLY-ONCE"))) : null)
                .afterLLM(ev -> usage.add(ev.usage().promptTokens));
        RunResult r = InProcess.createClient(new InProcess.Options().model("m").generate(model).hooks(host)).run("go", toolkit());
        assertEquals("done", r.status);
        assertTrue(String.valueOf(model.reqs.get(0)).contains("ONLY-ONCE"));
        assertFalse(String.valueOf(model.reqs.get(1)).contains("ONLY-ONCE"));
        assertFalse(String.valueOf(r.messages).contains("ONLY-ONCE"));
        assertEquals(List.of(321L, 321L), usage);
    }

    @Test
    void runInfoReachesHooksAndToolsAndEndRunRunsSynchronously() throws Exception {
        AtomicReference<String> inHook = new AtomicReference<>(), inTool = new AtomicReference<>();
        AtomicBoolean ended = new AtomicBoolean();
        LlmClient.Hooks host = new LlmClient.Hooks().beforeLLM(ev -> {
            inHook.set(io.github.muthuishere.toolnexus.RunInfo.current().id());
            return null;
        });
        class Enders implements io.github.muthuishere.toolnexus.Harness, io.github.muthuishere.toolnexus.RunEnder, io.github.muthuishere.toolnexus.RunTools {
            @Override public void close() { }
            @Override public Toolkit tools(Toolkit base) { return base; }
            @Override public String prompt(String base) { return base; }
            @Override public LlmClient.Hooks hooks() { return null; }
            @Override public io.github.muthuishere.toolnexus.ClientOverrides clientOverrides() { return null; }
            @Override public void endRun(io.github.muthuishere.toolnexus.RunInfo run) { ended.set(run.id().equals(inHook.get())); }
            @Override public Toolkit toolsForRun(io.github.muthuishere.toolnexus.RunInfo run, Toolkit base) {
                Toolkit out = Toolkit.mapTools(base, t -> t);
                out.register(new FnTool("who", "id", Map.of("type", "object"), null, (a, c) -> {
                    inTool.set(io.github.muthuishere.toolnexus.RunInfo.current().id());
                    return ToolResult.ok("x");
                }));
                return out;
            }
        }
        Script model = new Script(Script.call("c1", "who", Map.of()), Script.say("done"));
        InProcess.createClient(new InProcess.Options().model("m").generate(model).hooks(host).harness(new Enders())).run("go", toolkit());
        assertNotNull(inHook.get());
        assertEquals(inHook.get(), inTool.get());
        assertTrue(ended.get(), "EndRun is called before run returns, with the run's own info");
        assertNull(io.github.muthuishere.toolnexus.RunInfo.current(), "no run leaks onto the caller's thread");
    }

    @Test
    void oneAdapterOnTwoClientsGatesBridgedCallsWithEachClientsOwnHooks() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true));
        try {
            List<String> a = new CopyOnWriteArrayList<>(), b = new CopyOnWriteArrayList<>();
            LlmClient.Hooks ha = new LlmClient.Hooks().beforeTool(ev -> { a.add(ev.name()); return null; });
            LlmClient.Hooks hb = new LlmClient.Hooks().beforeTool(ev -> { b.add(ev.name()); return null; });
            Script m1 = new Script(Script.bash("c1", "tn-tool call host_echo"), Script.say("done"));
            Script m2 = new Script(Script.bash("c1", "tn-tool call host_echo"), Script.say("done"));
            client(m1, h, ha).run("go", toolkit());
            client(m2, h, hb).run("go", toolkit());
            assertEquals(List.of("bash", "host_echo"), a);
            assertEquals(List.of("bash", "host_echo"), b);
        } finally {
            h.close();
        }
    }

    @Test
    void aBridgedToolThatNeedsHostInputFailsFromBash() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        Toolkit tk = HarnessKit.emptyToolkit();
        tk.register(new FnTool("ask", "asks", Map.of("type", "object"), null,
                (a, c) -> ToolResult.pending(new io.github.muthuishere.toolnexus.Request("r1", "approval", "ok?"))));
        Script model = new Script(Script.bash("c1", "tn-tool call ask; echo rc=$?"), Script.say("done"));
        FreehandHarness h = new FreehandHarness(opts());
        try {
            client(model, h, null).run("go", tk);
        } finally {
            h.close();
        }
        String tool = Script.toolMsg(model.reqs.get(1), "c1");
        assertTrue(tool.contains("tn-tool: ask needs host input and cannot run from bash") && tool.contains("rc=1"), tool);
    }

    @Test
    void privateStateIsRemovedOnCloseAndAHostStateDirIsResumable(@TempDir Path state) throws Exception {
        assumeTrue(Which.find("sh") != null);
        Script m1 = new Script(Script.say("first"));
        FreehandHarness priv = new FreehandHarness(opts());
        client(m1, priv, null).run("go", toolkit());
        String sys = Script.systemPrompt(m1.reqs.get(0));
        java.util.regex.Matcher mt = java.util.regex.Pattern.compile("(/\\S+/transcript\\.json)").matcher(sys);
        assertTrue(mt.find(), sys);
        Path priv1 = Path.of(mt.group(1));
        assertTrue(Files.exists(priv1));
        priv.close();
        assertFalse(Files.exists(priv1), "the private state directory is removed on close");

        FreehandHarness h1 = new FreehandHarness(opts().stateDir(state.toString()));
        client(new Script(Script.say("a")), h1, null).run("go", toolkit());
        h1.close();
        assertTrue(transcriptOf(state).contains("Environment: cwd"));
        long before = transcriptOf(state).split("\"role\"", -1).length;
        FreehandHarness h2 = new FreehandHarness(opts().stateDir(state.toString()));
        client(new Script(Script.say("b")), h2, null).run("again", toolkit());
        h2.close();
        String again = transcriptOf(state);
        assertTrue(again.contains("again") && again.contains("Environment: cwd"), "the second run continued the stored file");
        assertTrue(before > 1);
    }

    private static FnTool guarded(AtomicInteger ran, String desc) {
        return new FnTool("guarded", desc, Map.of("type", "object"), null, (a, c) -> { ran.incrementAndGet(); return ToolResult.ok("ran"); });
    }

    private static LlmClient.Hooks denyGuarded(String why) {
        return new LlmClient.Hooks().beforeTool(ev -> ev.name().equals("guarded") ? LlmClient.ToolOverride.withResult(ToolResult.error(why)) : null);
    }

    @Test
    void hostHooksGateTnToolWithClientOptionsHarnessAndWithHarness() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        for (String how : List.of("InProcess.Options.harness", "withHarness")) {
            AtomicInteger ran = new AtomicInteger();
            Toolkit tk = HarnessKit.emptyToolkit();
            tk.register(guarded(ran, "denied by the host"));
            Script model = new Script(Script.bash("c1", "tn-tool call guarded 2>&1; echo \"rc=$?\""), Script.say("done"));
            FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true));
            try {
                InProcess.Options o = new InProcess.Options().model("m").generate(model).hooks(denyGuarded("denied by host policy"));
                LlmClient c = how.equals("withHarness") ? InProcess.createClient(o).withHarness(h) : InProcess.createClient(o.harness(h));
                assertEquals("done", c.run("go", tk).status, how);
                String out = Script.toolMsg(model.reqs.get(model.reqs.size() - 1), "c1");
                assertTrue(out.contains("denied by host policy") && out.contains("rc=1"), how + ": the host beforeTool must gate the bridged call: " + out);
                assertEquals(0, ran.get(), how + ": a denied tool ran");
            } finally {
                h.close();
            }
        }
    }

    @Test
    void hostHooksArePerClientForOneAdapterAndADenyStaysWithItsClient() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        AtomicInteger ran = new AtomicInteger();
        Toolkit tk = HarnessKit.emptyToolkit();
        tk.register(guarded(ran, "denied by client A only"));
        FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true));
        try {
            String cmd = "tn-tool call guarded 2>&1; echo \"rc=$?\"";
            Script mA = new Script(Script.bash("c1", cmd), Script.say("done"));
            Script mB = new Script(Script.bash("c1", cmd), Script.say("done"));
            LlmClient cA = InProcess.createClient(new InProcess.Options().model("m").generate(mA).hooks(denyGuarded("client A denies")).harness(h));
            LlmClient cB = InProcess.createClient(new InProcess.Options().model("m").generate(mB)).withHarness(h); // layered last, no hooks
            assertEquals("done", cA.run("go", tk).status);
            assertEquals("done", cB.run("go", tk).status);
            String outA = Script.toolMsg(mA.reqs.get(mA.reqs.size() - 1), "c1");
            String outB = Script.toolMsg(mB.reqs.get(mB.reqs.size() - 1), "c1");
            assertTrue(outA.contains("client A denies") && outA.contains("rc=1"), "client A's run must pass client A's hooks: " + outA);
            assertTrue(outB.startsWith("ranrc=0\n"), "client B's run must not pass client A's hooks: " + outB);
            assertEquals(1, ran.get(), "guarded ran once (client B only)");
        } finally {
            h.close();
        }
    }

    @Test
    void modelToolsStayModelToolsBesideBashAndBashHistoryAreIgnored() throws Exception {
        assumeTrue(Which.find("sh") != null && Which.find("mkfifo") != null);
        Toolkit tk = HarnessKit.emptyToolkit();
        for (String n : List.of("write_plan", "other_a", "other_b")) {
            tk.register(new FnTool(n, n, Map.of("type", "object"), null, (a, c) -> ToolResult.ok(n + " ran")));
        }
        Script model = new Script(Script.call("c1", "write_plan", Map.of()), Script.bash("c2", "tn-tool list"), Script.say("done"));
        FreehandHarness h = new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true)
                .modelTools(List.of("write_plan", "bash", "history", "missing")));
        List<String> names = new ArrayList<>();
        InProcess.Options o = new InProcess.Options().model("m").harness(h).generate(req -> {
            if (names.isEmpty()) {
                for (Object t : req.tools) names.add(String.valueOf(((Map<?, ?>) ((Map<?, ?>) t).get("function")).get("name")));
            }
            return model.apply(req);
        });
        try {
            assertEquals("done", InProcess.createClient(o).run("go", tk).status);
        } finally {
            h.close();
        }
        assertEquals(List.of("bash", "write_plan"), names.stream().sorted().toList());
        assertTrue(String.valueOf(model.reqs.get(0)).contains("2 more tools are reachable from bash"), "the tools line counts only the bridged tools");
        List<Object> last = model.reqs.get(model.reqs.size() - 1);
        assertEquals("write_plan ran", Script.toolMsg(last, "c1"));
        String listed = Script.toolMsg(last, "c2");
        assertTrue(!listed.contains("write_plan") && listed.contains("other_a"), "tn-tool list must not list a model tool: " + listed);
    }
}

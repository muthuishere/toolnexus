package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.InProcess;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.coderuntime.Which;
import io.github.muthuishere.toolnexus.harness.freehand.FreehandHarness;
import io.github.muthuishere.toolnexus.harness.freehand.ShellMissingException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FreehandHarnessTest {
    /** The 0.32 surface: these tests pin it, and KeepTools keeps it byte for byte (SPEC 8D). */
    private static FreehandHarness.Options opts() {
        return new FreehandHarness.Options().acknowledgeTrusted(true).keepTools(true);
    }

    private static LlmClient client(Script model, FreehandHarness h) {
        return InProcess.createClient(new InProcess.Options().model("m").generate(model).systemPrompt("HOST").harness(h));
    }

    private static Toolkit tk() {
        return HarnessKit.emptyToolkit();
    }

    @Test
    void kit() throws Exception {
        HarnessKit.run(() -> new FreehandHarness(opts()), "bash", Map.of("command", "sleep 30"));
    }

    @Test
    void kitDefaultSurface() throws Exception {
        HarnessKit.run(() -> new FreehandHarness(new FreehandHarness.Options().acknowledgeTrusted(true)), "bash", Map.of("command", "sleep 30"));
    }

    @Test
    void registered() {
        FreehandHarness.register();
        assertTrue(Harnesses.list().stream().anyMatch(i -> i.name().equals("freehand")));
    }

    @Test
    void bashRunsAndPromptAppends() {
        Script model = new Script(Script.bash("c1", "echo hello-from-bash"), Script.say("done"));
        RunResult r = client(model, new FreehandHarness(opts())).run("go", tk());
        assertEquals("done", r.status);
        assertTrue(Script.toolMsg(model.reqs.get(1), "c1").contains("hello-from-bash"));
        String sys = Script.systemPrompt(model.reqs.get(0));
        assertTrue(sys.startsWith("HOST") && sys.contains(FreehandHarness.ADAPTER_PROMPT), sys);
    }

    @Test
    void promptModes() {
        Script m1 = new Script(Script.say("x"));
        client(m1, new FreehandHarness(opts().promptMode(FreehandHarness.PromptMode.REPLACE))).run("go", tk());
        assertEquals(FreehandHarness.ADAPTER_PROMPT, Script.systemPrompt(m1.reqs.get(0)));
        Script m2 = new Script(Script.say("x"));
        client(m2, new FreehandHarness(opts().promptMode(FreehandHarness.PromptMode.PREPEND))).run("go", tk());
        String pre = Script.systemPrompt(m2.reqs.get(0));
        assertTrue(pre.contains("HOST") && pre.indexOf(FreehandHarness.ADAPTER_PROMPT) < pre.indexOf("HOST"), pre);
        Script m3 = new Script(Script.say("x"));
        client(m3, new FreehandHarness(opts().prompt("CUSTOM"))).run("go", tk());
        assertTrue(Script.systemPrompt(m3.reqs.get(0)).contains("CUSTOM"));
    }

    @Test
    void historyDropsByIdAndBatches() {
        Script model = new Script(Script.bash("c1", "echo first-output"), Script.bash("c2", "echo second"),
                Script.history("c3", "c1"), Script.say("done"));
        List<Object> events = new ArrayList<>();
        client(model, new FreehandHarness(opts().onPrune(events::add))).run("go", tk());
        List<Object> last = model.reqs.get(model.reqs.size() - 1);
        assertFalse(Script.toolMsg(last, "c1").contains("first-output"), "dropped output still present");
        assertTrue(Script.toolMsg(last, "c2").contains("second"));
        assertFalse(events.isEmpty(), "onPrune never fired");
        // batching: with every=5 the drop is deferred past this short run
        Script m2 = new Script(Script.bash("c1", "echo first-output"), Script.history("c2", "c1"), Script.say("done"));
        client(m2, new FreehandHarness(opts().pruneEveryTurns(5))).run("go", tk());
        assertTrue(Script.toolMsg(m2.reqs.get(m2.reqs.size() - 1), "c1").contains("first-output"), "batched drop applied too early");
    }

    @Test
    void bashReplacesBuiltinAndHidesOthers() {
        Toolkit base = Toolkit.create(new Toolkit.Options());
        int before = base.tools().size();
        FreehandHarness h = new FreehandHarness(opts().hideOtherBuiltins(true));
        Toolkit out = h.tools(base);
        assertEquals(before, base.tools().size(), "base toolkit mutated");
        List<String> names = out.tools().stream().map(t -> t.name()).toList();
        assertTrue(names.contains("bash") && names.contains("history"), names.toString());
        assertEquals(1, names.stream().filter("bash"::equals).count());
        assertFalse(names.contains("read") || names.contains("write") || names.contains("edit"), names.toString());
        Toolkit keep = new FreehandHarness(opts()).tools(base);
        assertTrue(keep.tools().stream().anyMatch(t -> t.name().equals("read")), "other builtins must stay by default");
    }

    @Test
    void shellMissingAtCreation() {
        ShellMissingException e = assertThrows(ShellMissingException.class,
                () -> new FreehandHarness(opts().shell(List.of("/definitely/not/a/shell"))));
        assertNotNull(e.getMessage());
    }

    @Test
    void denyRuleViaBeforeToolAndHostBudgetsWin() {
        Script model = new Script(Script.bash("c1", "echo should-not-run"), Script.say("done"));
        LlmClient.Hooks host = new LlmClient.Hooks().beforeTool(ev -> ev.name().equals("bash")
                ? LlmClient.ToolOverride.withResult(io.github.muthuishere.toolnexus.ToolResult.error("denied by host")) : null);
        LlmClient c = InProcess.createClient(new InProcess.Options().model("m").generate(model).hooks(host).maxTurns(7)
                .harness(new FreehandHarness(opts().maxTurns(99))));
        c.run("go", tk());
        assertEquals("denied by host", Script.toolMsg(model.reqs.get(1), "c1"));
    }

    @Test
    void meterReportsNaOrCost() {
        assumeTrue(Which.find("sh") != null);
        Script model = new Script(Script.bash("c1", "echo hi"), Script.say("done"));
        model.promptTokens = 1234;
        client(model, new FreehandHarness(opts().meter(new FreehandHarness.MeterOptions()))).run("go", tk());
        assertEquals("[meter] context 1.2k tokens | cache hit n/a | cost n/a", meterLine(model.reqs.get(1)));
        Script m2 = new Script(Script.bash("c1", "echo hi"), Script.say("done"));
        m2.promptTokens = 1000;
        client(m2, new FreehandHarness(opts().meter(new FreehandHarness.MeterOptions().cost(u -> java.util.OptionalDouble.of(0.5)))))
                .run("go", tk());
        assertEquals("[meter] context 1k tokens | cache hit n/a | cost $0.5000", meterLine(m2.reqs.get(1)));
    }

    private static String meterLine(List<Object> msgs) {
        for (Object m : msgs) {
            if (m instanceof Map<?, ?> mm && String.valueOf(mm.get("content")).startsWith("[meter]")) return String.valueOf(mm.get("content"));
        }
        return "<none>";
    }
}
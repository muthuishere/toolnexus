package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.ClientOverrides;
import io.github.muthuishere.toolnexus.Harness;
import io.github.muthuishere.toolnexus.HarnessApiException;
import io.github.muthuishere.toolnexus.Harnesses;
import io.github.muthuishere.toolnexus.InProcess;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;
import io.github.muthuishere.toolnexus.UnknownHarnessException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The core seam (SPEC 8D.1): ChainHooks, registry, overrides, and "no harness = byte-identical". */
class HarnessSeamTest {
    /** A harness that records nothing and adds one tool, a prompt suffix and its own hooks. */
    private static class Probe implements Harness {
        final List<String> log;
        final ClientOverrides overrides;
        final AtomicInteger closes = new AtomicInteger();

        Probe(List<String> log, ClientOverrides overrides) {
            this.log = log;
            this.overrides = overrides;
        }

        @Override public Toolkit tools(Toolkit base) {
            Toolkit out = Toolkit.mapTools(base, t -> t);
            out.register(new FnTool("probe_tool", "p", Map.of("type", "object"), null, (a, c) -> ToolResult.ok("probed")));
            return out;
        }

        @Override public String prompt(String base) { return base + "|PROBE"; }

        @Override public LlmClient.Hooks hooks() {
            return new LlmClient.Hooks()
                    .beforeTool(ev -> {
                        log.add("probe.beforeTool:" + ev.name());
                        return null;
                    })
                    .afterTool(ev -> {
                        log.add("probe.afterTool:" + ev.name());
                        return null;
                    })
                    .afterRound(ev -> LlmClient.RoundInjection.of("from-probe"));
        }

        @Override public ClientOverrides clientOverrides() { return overrides; }

        @Override public void close() { closes.incrementAndGet(); }
    }

    @Test
    void chainHooksRunsHostFirstAndNeitherIsDropped() {
        List<String> order = new ArrayList<>();
        LlmClient.Hooks host = new LlmClient.Hooks()
                .beforeTool(ev -> {
                    order.add("host.before");
                    return LlmClient.ToolOverride.withArgs(Map.of("path", "/host"));
                })
                .afterTool(ev -> {
                    order.add("host.after");
                    return LlmClient.ToolOverride.withResult(ToolResult.ok(ev.result().output() + "+host"));
                })
                .afterLLM(ev -> order.add("host.afterLLM"))
                .afterRound(ev -> LlmClient.RoundInjection.of("host-says"));
        LlmClient.Hooks mine = new LlmClient.Hooks()
                .beforeTool(ev -> {
                    order.add("mine.before:" + ev.args().get("path"));
                    return null;
                })
                .afterTool(ev -> {
                    order.add("mine.after:" + ev.result().output());
                    return LlmClient.ToolOverride.withResult(ToolResult.ok(ev.result().output() + "+mine"));
                })
                .afterLLM(ev -> order.add("mine.afterLLM"))
                .afterRound(ev -> LlmClient.RoundInjection.of("mine-says"));
        LlmClient.Hooks chained = Harnesses.chainHooks(host, null, mine);
        var bt = chained.beforeTool.apply(new LlmClient.BeforeToolEvent("t", Map.of("path", "/orig"), "id", 1));
        assertEquals(Map.of("path", "/host"), bt.args());
        var at = chained.afterTool.apply(new LlmClient.AfterToolEvent("t", Map.of(), ToolResult.ok("r"), "id", 1));
        assertEquals("r+host+mine", at.result().output());
        chained.afterLLM.accept(new LlmClient.AfterLLMEvent(Map.of(), "m", 1));
        assertEquals(List.of("host.before", "mine.before:/host", "host.after", "mine.after:r+host", "host.afterLLM", "mine.afterLLM"), order);
        assertEquals(List.of("host-says", "mine-says"), chained.afterRound.apply(new LlmClient.AfterRoundEvent(1, false, "", List.of())).inject());
    }

    @Test
    void beforeToolResultShortCircuitsTheRest() {
        List<String> order = new ArrayList<>();
        LlmClient.Hooks deny = new LlmClient.Hooks().beforeTool(ev -> LlmClient.ToolOverride.withResult(ToolResult.error("denied")));
        LlmClient.Hooks later = new LlmClient.Hooks().beforeTool(ev -> {
            order.add("later");
            return null;
        });
        var out = Harnesses.chainHooks(deny, later).beforeTool.apply(new LlmClient.BeforeToolEvent("t", Map.of(), "id", 1));
        assertEquals("denied", out.result().output());
        assertTrue(order.isEmpty());
    }

    @Test
    void chainHooksEdgeCases() {
        assertNull(Harnesses.chainHooks());
        assertNull(Harnesses.chainHooks((LlmClient.Hooks) null));
        LlmClient.Hooks only = new LlmClient.Hooks();
        assertSame(only, Harnesses.chainHooks(null, only));
        // a null field on one set is skipped, the other still runs
        LlmClient.Hooks a = new LlmClient.Hooks().beforeLLM(ev -> new LlmClient.LLMOverride(List.of("m1"), null));
        LlmClient.Hooks b = new LlmClient.Hooks().beforeLLM(ev -> new LlmClient.LLMOverride(null, null, "model-b"));
        var ov = Harnesses.chainHooks(a, new LlmClient.Hooks(), b).beforeLLM.apply(new LlmClient.BeforeLLMEvent(List.of(), List.of(), "m", 1));
        assertEquals(List.of("m1"), ov.messages());
        assertEquals("model-b", ov.model());
    }

    @Test
    void registryRefusesUnknownNamesAndWrongApi() {
        UnknownHarnessException e = assertThrows(UnknownHarnessException.class, () -> Harnesses.lookup("nope", null));
        assertTrue(e.getMessage().contains("nope"));
        LlmClient.Options o = new LlmClient.Options().baseUrl("http://x.invalid").style("openai").model("m").apiKey("YOUR_KEY_HERE").harnessName("nope");
        UnknownHarnessException c = assertThrows(UnknownHarnessException.class, () -> LlmClient.create(o));
        assertEquals("nope", c.harnessName());
        assertThrows(HarnessApiException.class, () -> Harnesses.register("future", 2, cfg -> null));
        assertThrows(IllegalArgumentException.class, () -> Harnesses.register("", Harness.API, cfg -> null));
        assertEquals(1, Harness.API);
        Harnesses.register("probe-registered", Harness.API, cfg -> new Probe(new ArrayList<>(), null));
        assertTrue(Harnesses.list().stream().anyMatch(i -> i.name().equals("probe-registered") && i.api() == Harness.API));
        LlmClient made = LlmClient.create(new LlmClient.Options().baseUrl("http://x.invalid").style("openai").model("m").apiKey("YOUR_KEY_HERE").harnessName("probe-registered"));
        assertEquals(1, made.harnesses().size());
    }

    @Test
    void harnessComposesWithHostHooksPromptAndToolkit() {
        List<String> log = new ArrayList<>();
        Probe probe = new Probe(log, null);
        Script model = new Script(Script.call("c1", "probe_tool", Map.of()), Script.say("done"));
        LlmClient.Hooks host = new LlmClient.Hooks().beforeTool(ev -> {
            log.add("host.beforeTool:" + ev.name());
            return null;
        });
        LlmClient plain = InProcess.createClient(new InProcess.Options().model("m").generate(model).systemPrompt("HOST").hooks(host));
        LlmClient layered = plain.withHarness(probe);
        assertNotSame(plain, layered);
        assertTrue(plain.harnesses().isEmpty(), "the receiver must not be modified");
        RunResult res = layered.run("go", Toolkit.create(new Toolkit.Options().builtins(false)));
        assertEquals("done", res.status);
        assertEquals(List.of("host.beforeTool:probe_tool", "probe.beforeTool:probe_tool", "probe.afterTool:probe_tool"), log);
        assertEquals("HOST|PROBE", Script.systemPrompt(model.reqs.get(0)));
        layered.close();
        layered.close();
        assertEquals(2, probe.closes.get(), "client.close() closes layered harnesses (idempotent ones make it idempotent)");
        assertSame(plain, plain.withHarness(null));
    }

    @Test
    void layeringAppliesHarnessesInCallOrder() {
        List<String> log = new ArrayList<>();
        Probe a = new Probe(log, null) {
            @Override public String prompt(String base) { return base + "|A"; }
        };
        Probe b = new Probe(log, null) {
            @Override public String prompt(String base) { return base + "|B"; }
        };
        Script model = new Script(Script.say("ok"));
        InProcess.createClient(new InProcess.Options().model("m").generate(model).systemPrompt("H")).withHarness(a).withHarness(b)
                .run("go", Toolkit.create(new Toolkit.Options().builtins(false)));
        assertEquals("H|A|B", Script.systemPrompt(model.reqs.get(0)));
    }

    @Test
    void hostBudgetsWinAndOverridesApply() {
        ClientOverrides ov = new ClientOverrides().disableCompaction(true).disableStopRecovery(true).maxTurns(50);
        List<LlmClient.MetricEvent> seen = new ArrayList<>();
        List<String> order = new ArrayList<>();
        ov.onMetric(ev -> order.add("harness"));
        Harness h = new Probe(new ArrayList<>(), ov);
        LlmClient.Options host = new LlmClient.Options().baseUrl("http://x.invalid").style("openai").model("m").apiKey("YOUR_KEY_HERE");
        host.stopRecovery = true;
        host.compactOnOverflow = e -> null;
        host.onMetric = ev -> order.add("host");
        LlmClient.Options merged = Harnesses.apply(host, h);
        assertNull(merged.compactOnOverflow);
        assertFalse(merged.stopRecovery);
        assertEquals(50, merged.maxTurns, "a suggestion applies only when the host left maxTurns unset");
        merged.onMetric.accept(new LlmClient.MetricEvent.Run("m", 1, 0, 0, 0, null));
        assertEquals(List.of("host", "harness"), order);
        assertTrue(host.stopRecovery && host.compactOnOverflow != null && host.maxTurns == null, "the host's options object is not modified");
        host.maxTurns = 2;
        assertEquals(2, Harnesses.apply(host, h).maxTurns, "a host maxTurns always wins");
        assertTrue(seen.isEmpty());
    }

    @Test
    void noHarnessIsByteIdentical() throws Exception {
        List<String> bodies = new ArrayList<>();
        for (boolean viaSeam : new boolean[] {false, true}) {
            try (MockLlm m = new MockLlm(List.of(r -> MockLlm.say("hello")))) {
                LlmClient.Options o = m.options().maxTurns(3).systemPrompt("SYS");
                if (viaSeam) o.harness = null; // the seam exists, but nothing is layered
                LlmClient c = viaSeam ? LlmClient.create(o).withHarness(null) : LlmClient.create(o);
                assertEquals("done", c.run("hi", Toolkit.create(new Toolkit.Options().builtins(false))).status);
                bodies.add(m.bodies.get(0));
            }
        }
        assertEquals(bodies.get(0), bodies.get(1));
    }
}
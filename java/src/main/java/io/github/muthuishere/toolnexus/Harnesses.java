package io.github.muthuishere.toolnexus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The harness registry and the composition helpers (SPEC 8D.1). A harness registers by name with
 * an integer {@link Harness#API}; an unknown name or an API mismatch fails at client creation.
 */
public final class Harnesses {
    private Harnesses() {}

    /** One registered harness, for doctor-style listings. */
    public record Info(String name, int api) {}

    /** Builds a harness from a style-specific config value (may be null). */
    @FunctionalInterface
    public interface Factory {
        Harness create(Object config) throws Exception;
    }

    private record Entry(int api, Factory factory) {}

    private static final Map<String, Entry> REG = new ConcurrentHashMap<>();

    /**
     * Registers a harness style under {@code name}. {@code api} is the {@link Harness#API} the
     * adapter was built for; any other value is refused. Registering a name twice replaces the earlier factory.
     */
    public static void register(String name, int api, Factory factory) {
        if (name == null || name.isEmpty() || factory == null) {
            throw new IllegalArgumentException("toolnexus: Harnesses.register needs a name and a factory");
        }
        if (api != Harness.API) throw new HarnessApiException(name, api, Harness.API);
        REG.put(name, new Entry(api, factory));
    }

    /**
     * Builds the harness registered under {@code name} with {@code config}. The built-in styles
     * {@code freehand} and {@code codemode} are registered on first use of their name.
     */
    public static Harness lookup(String name, Object config) {
        Entry e = REG.get(name);
        if (e == null) {
            registerBuiltin(name);
            e = REG.get(name);
        }
        if (e == null) throw new UnknownHarnessException(name, names());
        try {
            return e.factory().create(config);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RuntimeException(ex.getMessage(), ex);
        }
    }

    private static void registerBuiltin(String name) {
        if ("freehand".equals(name)) io.github.muthuishere.toolnexus.harness.freehand.FreehandHarness.register();
        else if ("codemode".equals(name)) io.github.muthuishere.toolnexus.harness.codemode.CodemodeHarness.register();
    }

    private static List<String> names() {
        List<String> out = new ArrayList<>(REG.keySet());
        java.util.Collections.sort(out);
        return out;
    }

    /** The registered harnesses (name + api), sorted by name. An empty list means only the default loop is available. */
    public static List<Info> list() {
        List<Info> out = new ArrayList<>();
        for (Map.Entry<String, Entry> e : REG.entrySet()) out.add(new Info(e.getKey(), e.getValue().api()));
        out.sort(java.util.Comparator.comparing(Info::name));
        return out;
    }

    /**
     * Merges {@code h} into a copy of {@code opts} without overwriting anything the host set: hooks
     * are chained after the host's, the prompt goes through {@link Harness#prompt}, and
     * {@link ClientOverrides} apply under the rule that host budgets win.
     */
    public static LlmClient.Options apply(LlmClient.Options opts, Harness h) {
        LlmClient.Options o = opts.copy();
        o.hooks = chainHooks(o.hooks, h.hooks());
        o.systemPrompt = h.prompt(o.systemPrompt == null ? "" : o.systemPrompt);
        ClientOverrides ov = h.clientOverrides();
        if (ov != null) {
            if (ov.disableCompaction) o.compactOnOverflow = null;
            if (ov.disableStopRecovery) o.stopRecovery = false;
            if (o.maxTurns == null && ov.maxTurns > 0) o.maxTurns = ov.maxTurns;
            if (ov.onRejected != null) {
                java.util.function.Function<LlmClient.RejectedEvent, LlmClient.LLMOverride> prev = o.onRejected;
                java.util.function.Function<LlmClient.RejectedEvent, LlmClient.LLMOverride> mine = ov.onRejected;
                o.onRejected = prev == null ? mine : ev -> {
                    LlmClient.LLMOverride r = prev.apply(ev);
                    return r != null ? r : mine.apply(ev);
                };
            }
            if (ov.onMetric != null) {
                Consumer<LlmClient.MetricEvent> host = o.onMetric;
                Consumer<LlmClient.MetricEvent> mine = ov.onMetric;
                o.onMetric = ev -> {
                    if (host != null) host.accept(ev);
                    mine.accept(ev);
                };
            }
        }
        o.harness = null;
        o.harnessName = null;
        o.harnessConfig = null;
        return o;
    }

    /**
     * Composes hook sets in argument order (put the host first): beforeLLM, beforeTool and afterTool
     * run in sequence, each seeing the previous one's rewrite (a beforeTool result short-circuits
     * the rest); afterLLM all run; afterRound injections are concatenated. Any exception aborts, as
     * for a single hook. Null sets and null fields are skipped; the result is null when nothing is set.
     */
    public static LlmClient.Hooks chainHooks(LlmClient.Hooks... hs) {
        List<LlmClient.Hooks> live = new ArrayList<>();
        for (LlmClient.Hooks h : hs) if (h != null) live.add(h);
        if (live.isEmpty()) return null;
        if (live.size() == 1) return live.get(0);
        List<Function<LlmClient.BeforeLLMEvent, LlmClient.LLMOverride>> bl = new ArrayList<>();
        List<Consumer<LlmClient.AfterLLMEvent>> al = new ArrayList<>();
        List<Function<LlmClient.BeforeToolEvent, LlmClient.ToolOverride>> bt = new ArrayList<>();
        List<Function<LlmClient.AfterToolEvent, LlmClient.ToolOverride>> at = new ArrayList<>();
        List<Function<LlmClient.AfterRoundEvent, LlmClient.RoundInjection>> ar = new ArrayList<>();
        for (LlmClient.Hooks h : live) {
            if (h.beforeLLM != null) bl.add(h.beforeLLM);
            if (h.afterLLM != null) al.add(h.afterLLM);
            if (h.beforeTool != null) bt.add(h.beforeTool);
            if (h.afterTool != null) at.add(h.afterTool);
            if (h.afterRound != null) ar.add(h.afterRound);
        }
        LlmClient.Hooks out = new LlmClient.Hooks();
        if (!bl.isEmpty()) {
            out.beforeLLM = ev -> {
                List<Object> messages = null;
                List<Map<String, Object>> tools = null;
                String model = null;
                List<Object> send = null;
                boolean any = false;
                for (Function<LlmClient.BeforeLLMEvent, LlmClient.LLMOverride> f : bl) {
                    LlmClient.LLMOverride ov = f.apply(ev);
                    if (ov == null) continue;
                    any = true;
                    if (ov.messages() != null) {
                        messages = ov.messages();
                        ev = new LlmClient.BeforeLLMEvent(messages, ev.tools(), ev.model(), ev.turn());
                    }
                    if (ov.tools() != null) {
                        tools = ov.tools();
                        ev = new LlmClient.BeforeLLMEvent(ev.messages(), tools, ev.model(), ev.turn());
                    }
                    if (ov.send() != null) send = ov.send();
                    if (ov.model() != null && !ov.model().isEmpty()) {
                        model = ov.model();
                        ev = new LlmClient.BeforeLLMEvent(ev.messages(), ev.tools(), model, ev.turn());
                    }
                }
                return any ? new LlmClient.LLMOverride(messages, tools, model, send) : null;
            };
        }
        if (!al.isEmpty()) {
            out.afterLLM = ev -> {
                for (Consumer<LlmClient.AfterLLMEvent> f : al) f.accept(ev);
            };
        }
        if (!bt.isEmpty()) {
            out.beforeTool = ev -> {
                java.util.Map<String, Object> args = null;
                boolean any = false;
                for (Function<LlmClient.BeforeToolEvent, LlmClient.ToolOverride> f : bt) {
                    LlmClient.ToolOverride ov = f.apply(ev);
                    if (ov == null) continue;
                    any = true;
                    if (ov.result() != null) return new LlmClient.ToolOverride(args, ov.result());
                    if (ov.args() != null) {
                        args = ov.args();
                        ev = new LlmClient.BeforeToolEvent(ev.name(), args, ev.id(), ev.turn(), ev.hints(), ev.parentId());
                    }
                }
                return any ? new LlmClient.ToolOverride(args, null) : null;
            };
        }
        if (!at.isEmpty()) {
            out.afterTool = ev -> {
                java.util.Map<String, Object> args = null;
                ToolResult result = null;
                boolean any = false;
                for (Function<LlmClient.AfterToolEvent, LlmClient.ToolOverride> f : at) {
                    LlmClient.ToolOverride ov = f.apply(ev);
                    if (ov == null) continue;
                    any = true;
                    ToolResult r = ev.result();
                    java.util.Map<String, Object> a = ev.args();
                    if (ov.result() != null) {
                        result = ov.result();
                        r = result;
                    }
                    if (ov.args() != null) {
                        args = ov.args();
                        a = args;
                    }
                    ev = new LlmClient.AfterToolEvent(ev.name(), a, r, ev.id(), ev.turn(), ev.parentId());
                }
                return any ? new LlmClient.ToolOverride(args, result) : null;
            };
        }
        if (!ar.isEmpty()) {
            out.afterRound = ev -> {
                List<String> merged = null;
                for (Function<LlmClient.AfterRoundEvent, LlmClient.RoundInjection> f : ar) {
                    LlmClient.RoundInjection inj = f.apply(ev);
                    if (inj == null) continue;
                    if (merged == null) merged = new ArrayList<>();
                    if (inj.inject() != null) merged.addAll(inj.inject());
                }
                return merged == null ? null : new LlmClient.RoundInjection(merged);
            };
        }
        return out;
    }
}

package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.harness.FnTool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The shared state of the {@code history} tool and its prune hook: the call ids the model asked to
 * drop, queued until the next batch boundary, and the ids already stubbed (re-applied every turn so
 * the prompt prefix stays stable). Exported as a building block for hosts that compose their own harness.
 */
public final class History {
    /** One batched prune: the call ids whose results were actually replaced by stubs this turn, and the turn counter. */
    public record PruneEvent(int turn, List<String> stubbed) {}

    private final int every;
    private final Consumer<PruneEvent> onPrune;
    private final List<String> pending = new ArrayList<>();
    private boolean pruneAll;
    private final Set<String> applied = new LinkedHashSet<>();
    private int turn;
    private int lastApply;

    /**
     * @param every batch size: queued drops are applied at most once per that many model calls
     *              (counted from the first call); &lt;=1 applies on the next call
     * @param onPrune may be null
     */
    public History(int every, Consumer<PruneEvent> onPrune) {
        this.every = Math.max(every, 1);
        this.onPrune = onPrune;
    }

    static String stubText(String id) {
        return "[pruned by model: call " + id + "]";
    }

    /**
     * The model-facing history tool. {@code {"drop":["call_1",...]}} queues those tool results to be
     * replaced by stubs; the deprecated {@code {"prune":true}} queues every tool result outside the
     * last two messages. The result's metadata {@code history} carries the queued ids so a host's
     * afterTool hook (which also sees the call's own id) can audit what the model dropped.
     */
    public Tool tool() {
        Map<String, Object> drop = new LinkedHashMap<>();
        drop.put("type", "array");
        drop.put("items", Map.of("type", "string"));
        drop.put("description", "tool call ids whose results to stub");
        Map<String, Object> prune = new LinkedHashMap<>();
        prune.put("type", "boolean");
        prune.put("description", "deprecated: stub every tool result except the last two messages");
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("drop", drop);
        props.put("prune", prune);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        return new FnTool("history",
                "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
                schema, null, (a, ctx) -> {
                    List<String> ids = new ArrayList<>();
                    if (a.get("drop") instanceof List<?> raw) {
                        for (Object v : raw) {
                            String s = String.valueOf(v).trim();
                            if (!s.isEmpty()) ids.add(s);
                        }
                    }
                    boolean pr = Boolean.TRUE.equals(a.get("prune"));
                    if (ids.isEmpty() && !pr) return ToolResult.error("nothing to drop: pass drop=[call ids]");
                    synchronized (this) {
                        pending.addAll(ids);
                        if (pr) pruneAll = true;
                    }
                    Map<String, Object> h = new LinkedHashMap<>();
                    h.put("drop", ids.isEmpty() ? null : ids); // Go: a nil slice encodes as null
                    h.put("pruneAll", pr);
                    return ToolResult.ok("ok: " + ids.size() + " tool result(s) queued to be stubbed", Map.of("history", h));
                });
    }

    /**
     * The prune hook: it rewrites the outgoing messages so applied ids carry stubs. Queued ids are
     * applied only when at least {@code every} model calls have passed since the last batch, so the
     * prefix changes rarely. Stubbing never removes a message, so no tool result is orphaned.
     */
    public LlmClient.Hooks hook() {
        return new LlmClient.Hooks().beforeLLM(ev -> {
            List<String> stubbed = new ArrayList<>();
            Set<String> snapshot;
            int turnNo;
            synchronized (this) {
                turn++;
                if ((!pending.isEmpty() || pruneAll) && turn - lastApply >= every) {
                    List<String> present = toolResultIds(ev.messages());
                    Set<String> want = new LinkedHashSet<>(pending);
                    if (pruneAll) want.addAll(toolResultIds(ev.messages().subList(0, Math.max(0, ev.messages().size() - 2))));
                    for (String id : present) {
                        if (want.contains(id) && !applied.contains(id)) {
                            applied.add(id);
                            stubbed.add(id);
                        }
                    }
                    pending.clear();
                    pruneAll = false;
                    lastApply = turn;
                    Collections.sort(stubbed);
                }
                if (applied.isEmpty()) return null;
                snapshot = new LinkedHashSet<>(applied);
                turnNo = turn;
            }
            Object[] r = stubMessages(ev.messages(), snapshot);
            @SuppressWarnings("unchecked")
            List<Object> out = (List<Object>) r[0];
            int n = (Integer) r[1];
            if (onPrune != null && !stubbed.isEmpty()) onPrune.accept(new PruneEvent(turnNo, stubbed));
            if (n == 0) return null;
            return new LlmClient.LLMOverride(out, null);
        });
    }

    /** Call ids of tool results in transcript order, for both the OpenAI (role "tool") and Anthropic (tool_result blocks) shapes. */
    static List<String> toolResultIds(List<Object> msgs) {
        List<String> ids = new ArrayList<>();
        for (Object m : msgs) {
            if (!(m instanceof Map<?, ?> mm)) continue;
            if ("tool".equals(mm.get("role"))) {
                if (mm.get("tool_call_id") instanceof String id && !id.isEmpty()) ids.add(id);
                continue;
            }
            for (Map<?, ?> b : blocks(mm.get("content"))) {
                if ("tool_result".equals(b.get("type")) && b.get("tool_use_id") instanceof String id && !id.isEmpty()) ids.add(id);
            }
        }
        return ids;
    }

    private static List<Map<?, ?>> blocks(Object content) {
        List<Map<?, ?>> out = new ArrayList<>();
        if (content instanceof List<?> l) {
            for (Object x : l) if (x instanceof Map<?, ?> b) out.add(b);
        }
        return out;
    }

    /** A copy of {@code msgs} with the given ids' results replaced by stubs, and how many it replaced. The input is not mutated. */
    @SuppressWarnings("unchecked")
    static Object[] stubMessages(List<Object> msgs, Set<String> ids) {
        List<Object> out = new ArrayList<>(msgs.size());
        int n = 0;
        for (Object m : msgs) {
            out.add(m);
            int i = out.size() - 1;
            if (!(m instanceof Map<?, ?> mm)) continue;
            if ("tool".equals(mm.get("role"))) {
                if (mm.get("tool_call_id") instanceof String id && ids.contains(id)) {
                    Map<String, Object> cp = new LinkedHashMap<>((Map<String, Object>) mm);
                    cp.put("content", stubText(id));
                    out.set(i, cp);
                    n++;
                }
                continue;
            }
            List<Map<?, ?>> bs = blocks(mm.get("content"));
            boolean changed = false;
            List<Object> nb = new ArrayList<>();
            for (Map<?, ?> b : bs) {
                if ("tool_result".equals(b.get("type")) && b.get("tool_use_id") instanceof String id && ids.contains(id)) {
                    Map<String, Object> cp = new LinkedHashMap<>((Map<String, Object>) b);
                    cp.put("content", stubText(id));
                    nb.add(cp);
                    changed = true;
                    n++;
                    continue;
                }
                nb.add(b);
            }
            if (changed) {
                Map<String, Object> cp = new LinkedHashMap<>((Map<String, Object>) mm);
                cp.put("content", nb);
                out.set(i, cp);
            }
        }
        return new Object[] {out, n};
    }
}
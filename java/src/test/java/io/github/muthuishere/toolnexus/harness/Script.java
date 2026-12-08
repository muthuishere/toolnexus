package io.github.muthuishere.toolnexus.harness;

import io.github.muthuishere.toolnexus.InProcess;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** An in-process model: step i answers call i (the last repeats), and every request it was handed is kept. */
public final class Script implements Function<InProcess.Request, InProcess.Response> {
    private final List<InProcess.Response> steps;
    /** Snapshots of each request's messages (copied when the model was called, so later transcript edits do not leak in). */
    public final List<List<Object>> reqs = Collections.synchronizedList(new ArrayList<>());
    public int promptTokens;

    public Script(InProcess.Response... steps) {
        this.steps = List.of(steps);
    }

    @Override
    public synchronized InProcess.Response apply(InProcess.Request req) {
        int n = reqs.size();
        reqs.add(new ArrayList<>(req.messages));
        InProcess.Response r = steps.get(Math.min(n, steps.size() - 1));
        if (promptTokens > 0) r.usage(promptTokens, 10);
        return r;
    }

    public static InProcess.Response bash(String id, String cmd) {
        return InProcess.Response.toolCalls(new InProcess.ToolCall("bash", Map.of("command", cmd)).id(id));
    }

    public static InProcess.Response call(String id, String name, Map<String, Object> args) {
        return InProcess.Response.toolCalls(new InProcess.ToolCall(name, args).id(id));
    }

    public static InProcess.Response history(String id, String... drop) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("drop", List.of(drop));
        return call(id, "history", a);
    }

    public static InProcess.Response say(String text) {
        return InProcess.Response.content(text);
    }

    /** The content of the tool message answering {@code id} in {@code messages}, or "&lt;absent&gt;". */
    public static String toolMsg(List<Object> messages, String id) {
        for (Object m : messages) {
            if (m instanceof Map<?, ?> mm && "tool".equals(mm.get("role")) && id.equals(mm.get("tool_call_id"))) {
                return String.valueOf(mm.get("content"));
            }
        }
        return "<absent>";
    }

    public static String systemPrompt(List<Object> messages) {
        for (Object m : messages) {
            if (m instanceof Map<?, ?> mm && "system".equals(mm.get("role"))) return String.valueOf(mm.get("content"));
        }
        return "";
    }
}

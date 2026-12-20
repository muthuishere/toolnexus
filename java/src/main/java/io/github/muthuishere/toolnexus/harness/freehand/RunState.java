package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.ContentParts;
import io.github.muthuishere.toolnexus.ContentPart;
import io.github.muthuishere.toolnexus.LlmClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One run's (or one conversation's) transcript: the items of transcript.json, the blobs and outputs next to it, the
 * meter's sums and the edit rules (SPEC 8D freehand). Messages in and out are in the canonical shape: openai
 * {@code {role, content}} / anthropic block lists, user and tool parts as §1B maps ({@code type, mimeType, data|url, name}).
 */
final class RunState {
    final FreehandHarness a;
    final Path dir;
    final String style;
    ZonedDateTime start;

    List<Item> items = new ArrayList<>();
    final Meta meta = new Meta();
    boolean fresh = true;
    String sha = "";
    int size;
    String refused = "";
    Map<String, Object> sys;
    FreehandHarness.MeterUsage pending;
    int bashTurn, bashK;
    CtxInfo info = new CtxInfo();

    List<Item> lastSent = new ArrayList<>(), lastAccepted = new ArrayList<>(), since = new ArrayList<>();
    boolean accepted, editInFlight, dirty;
    /** Non-text parts of tool results the client's openai loop keeps off its messages (captured by an afterTool hook). */
    final Map<String, List<ContentPart>> toolParts = new HashMap<>();
    /** The run's original prompt parts, when the host passed a part list (the seed message carries a degraded copy). */
    List<ContentPart> promptParts;

    static final class Meta {
        int hostSeen, nextId, calls, in, cached, out;
        double cost;
        boolean costKnown = true;
    }

    static final class CtxInfo {
        List<String> skills = new ArrayList<>();
        int bridged;
        List<String> servers = new ArrayList<>();
    }

    /** A §1B part. */
    record Cp(String type, String text, String mimeType, String data, String url, String name) {
        static Cp text(String t) { return new Cp("text", t == null ? "" : t, "", "", "", ""); }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", type);
            if (!text.isEmpty()) m.put("text", text);
            if (!mimeType.isEmpty()) m.put("mimeType", mimeType);
            if (!data.isEmpty()) m.put("data", data);
            if (!url.isEmpty()) m.put("url", url);
            if (!name.isEmpty()) m.put("name", name);
            return m;
        }
    }

    RunState(FreehandHarness a, Path dir, String style) {
        this.a = a;
        this.dir = dir;
        this.style = "anthropic".equals(style) ? "anthropic" : "openai";
        this.start = FreehandHarness.now();
    }

    boolean anthropic() { return "anthropic".equals(style); }

    Path transcriptPath() { return dir.resolve("transcript.json"); }

    Path metaPath() { return dir.resolve("freehand.json"); }

    // ---- persistence --------------------------------------------------------------------------

    /** Reads a stored transcript and its bookkeeping, when present. */
    @SuppressWarnings("unchecked")
    void load() {
        try {
            Object o = GoJson.parse(Files.readString(metaPath()));
            if (o instanceof Map<?, ?> m) {
                meta.hostSeen = intOf(m.get("hostSeen"));
                meta.nextId = intOf(m.get("nextId"));
                meta.calls = intOf(m.get("calls"));
                meta.in = intOf(m.get("in"));
                meta.cached = intOf(m.get("cached"));
                meta.out = intOf(m.get("out"));
                meta.cost = m.get("cost") instanceof Number n ? n.doubleValue() : 0;
                meta.costKnown = m.get("costKnown") instanceof Boolean b && b;
            }
        } catch (Exception ignored) {
            // no bookkeeping yet
        }
        byte[] b;
        try {
            b = Files.readAllBytes(transcriptPath());
        } catch (IOException e) {
            return;
        }
        try {
            Object o = GoJson.parse(new String(b, StandardCharsets.UTF_8));
            if (!(o instanceof Map<?, ?> m) || !(m.get("items") instanceof List<?> l)) return;
            List<Item> its = new ArrayList<>();
            for (Object x : l) its.add(Item.fromJson(x));
            validateItems(its);
            items = its;
            sha = shaOf(b);
            size = b.length;
        } catch (Exception ignored) {
            // an unreadable stored transcript starts over
        }
    }

    private static int intOf(Object o) { return o instanceof Number n ? n.intValue() : 0; }

    static String shaOf(byte[] b) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static byte[] encodeTranscript(List<Item> items) {
        List<Object> l = new ArrayList<>();
        for (Item it : items) l.add(it.toMap());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("items", l);
        return (GoJson.indented(root, false, false) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static void writeAtomic(Path p, byte[] b) throws IOException {
        Path tmp = Files.createTempFile(p.getParent(), ".tmp-" + p.getFileName() + "-", "");
        try {
            Files.write(tmp, b);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best effort
            }
            throw e;
        }
    }

    /** Writes transcript.json and freehand.json. */
    void save() {
        byte[] b = encodeTranscript(items);
        try {
            writeAtomic(transcriptPath(), b);
            sha = shaOf(b);
            size = b.length;
        } catch (IOException ignored) {
            // the next sync tries again
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hostSeen", meta.hostSeen);
        m.put("nextId", meta.nextId);
        m.put("calls", meta.calls);
        m.put("in", meta.in);
        m.put("cached", meta.cached);
        m.put("out", meta.out);
        m.put("cost", meta.cost);
        m.put("costKnown", meta.costKnown);
        try {
            writeAtomic(metaPath(), GoJson.compact(m, false, false).getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // bookkeeping only
        }
        dirty = false;
    }

    /** Flushes at the end of a run. */
    synchronized void flush() {
        if (dirty) save();
    }

    void appendItem(Item it) {
        if (it.id.isEmpty()) {
            meta.nextId++;
            it.id = "i" + meta.nextId;
        }
        items.add(it);
        if (accepted) since.add(it);
        dirty = true;
    }

    void note(String text) { appendItem(Item.note(text)); }

    // ---- sync ---------------------------------------------------------------------------------

    /**
     * Brings the transcript up to date at a turn boundary: adopts (or refuses) a model edit of the file, appends the
     * messages the loop added since the last sync, then the notes, and writes the file.
     */
    void sync(List<Object> msgs, String when) {
        FreehandHarness.TranscriptEdit adopt = checkEdit(when);
        int before = items.size();
        List<Object> fresh = newMessages(msgs);
        List<Item> attachedItems = new ArrayList<>();
        List<Item.Part> attached = new ArrayList<>();
        List<Item> newItems = fromWire(fresh, attached);
        if (items.isEmpty() && adopt == null) {
            String block = contextBlock(attached);
            if (!block.isEmpty()) {
                Item c0 = new Item("user", new ArrayList<>(List.of(Item.Part.text(block))));
                c0.id = "c0";
                items.add(c0);
                dirty = true;
            }
        }
        for (Item it : newItems) appendItem(it);
        if (adopt != null) {
            int t = items.size() - before;
            String msg = "[harness] loaded your edited transcript.json (" + adopt.itemsBefore() + " -> " + adopt.itemsAfter() + " items";
            if (t > 0) msg += "; the " + t + " items of the current turn were appended after them";
            note(msg + ").");
        }
        if (pending != null) {
            if (!a.options().noMeter && !pending.line().isEmpty()) note(pending.line());
            pending = null;
        }
        if (dirty) save();
        if (adopt != null && a.options().onTranscriptEdit != null) {
            a.options().onTranscriptEdit.accept(adopt.withTurn(meta.calls));
        }
    }

    private List<Object> newMessages(List<Object> msgs) {
        List<Object> out;
        if (fresh && !items.isEmpty() && msgs.size() <= meta.hostSeen) {
            // a resumed conversation whose host history is no longer than when the file was last synced: the host
            // rewound or dropped turns, so the file no longer describes it. Rebuild from the host's history.
            items = keepContextBlock(items);
            out = msgs;
        } else if (fresh && !items.isEmpty()) {
            if (meta.hostSeen > 0 && msgs.size() > meta.hostSeen && !isSystem(msgs.get(meta.hostSeen))) {
                out = msgs.subList(meta.hostSeen, msgs.size());
            } else {
                out = trailingTurn(msgs);
            }
        } else if (msgs.size() >= meta.hostSeen) {
            out = msgs.subList(meta.hostSeen, msgs.size());
        } else {
            // the host shortened its working transcript (a reactive compaction): rebuild
            items = keepContextBlock(items);
            out = msgs;
        }
        fresh = false;
        meta.hostSeen = msgs.size();
        return out;
    }

    private static List<Item> keepContextBlock(List<Item> items) {
        List<Item> keep = new ArrayList<>();
        for (Item it : items) if ("c0".equals(it.id)) keep.add(it);
        return keep;
    }

    /**
     * The system message to send: a stored system message (a resumed conversation) carries the transcript path an
     * earlier run filled in, often a private directory removed since, so the core text inside it is pointed at this
     * run's transcript.json.
     */
    Map<String, Object> currentSystem(Map<String, Object> sysMsg) {
        if (!(sysMsg.get("content") instanceof String text)) return sysMsg;
        String path = a.options().transcriptPathInShell;
        if (path == null || path.isEmpty()) path = transcriptPath().toString();
        String fixed = rerenderPath(text, a.coreText(), path);
        if (fixed.equals(text)) return sysMsg;
        Map<String, Object> out = new LinkedHashMap<>(sysMsg);
        out.put("content", fixed);
        return out;
    }

    /** Replaces, in system, the core text as rendered with any transcript path by the core text rendered with path. */
    static String rerenderPath(String system, String core, String path) {
        if (path.isEmpty() || !core.contains(FreehandHarness.TRANSCRIPT_PLACEHOLDER)) return system;
        String[] parts = core.split(Pattern.quote(FreehandHarness.TRANSCRIPT_PLACEHOLDER), -1);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append(parts[i].isEmpty() && i == parts.length - 1 ? "[^\\n]*" : "[^\\n]*?");
            b.append(Pattern.quote(parts[i]));
        }
        try {
            return Pattern.compile(b.toString()).matcher(system)
                    .replaceAll(Matcher.quoteReplacement(core.replace(FreehandHarness.TRANSCRIPT_PLACEHOLDER, path)));
        } catch (RuntimeException e) {
            return system;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> trailingTurn(List<Object> msgs) {
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (!(msgs.get(i) instanceof Map<?, ?> mm)) continue;
            Map<String, Object> m = (Map<String, Object>) mm;
            Object role = m.get("role");
            if ("assistant".equals(role) || "tool".equals(role) || "model".equals(role)) return msgs.subList(i + 1, msgs.size());
            if (hasToolResult(m)) return msgs.subList(i + 1, msgs.size());
        }
        return msgs;
    }

    static boolean isSystem(Object m) {
        return m instanceof Map<?, ?> mm && "system".equals(mm.get("role"));
    }

    // ---- edits --------------------------------------------------------------------------------

    /** Compares transcript.json with what the harness last wrote and adopts a valid edit (null when none or refused). */
    private FreehandHarness.TranscriptEdit checkEdit(String when) {
        byte[] b;
        try {
            b = Files.readAllBytes(transcriptPath());
        } catch (IOException e) {
            return null; // removed: the harness writes it again
        }
        if (sha.isEmpty()) return null; // never written yet
        String sum = shaOf(b);
        if (sum.equals(sha) || sum.equals(refused)) return null;
        int itemsBeforeCount = items.size(), sizeBefore = size;
        String reason = "";
        List<Item> parsed = new ArrayList<>();
        String text = new String(b, StandardCharsets.UTF_8);
        Object root = null;
        boolean ok = true;
        try {
            root = GoJson.parse(text);
        } catch (Exception e) {
            ok = false;
            String d = e.getMessage() == null ? "invalid" : e.getMessage().split("\n")[0].replace(')', ']');
            reason = "not valid JSON: " + d;
        }
        if (ok) {
            if (!(root instanceof Map<?, ?> m)) {
                reason = "not valid JSON: json: cannot unmarshal " + (root instanceof List ? "array" : "value") + " into Go value of type map[string]json.RawMessage";
            } else if (!(m.get("items") instanceof List<?> l)) {
                reason = "no items array";
            } else {
                try {
                    for (Object x : l) parsed.add(Item.fromJson(x));
                    validateItems(parsed);
                } catch (Item.FormatException e) {
                    reason = "an item is not a valid object: " + e.getMessage().replace(')', ']');
                    while (parsed.size() < l.size()) parsed.add(new Item("", new ArrayList<>())); // Go decodes every element before reporting
                } catch (IllegalArgumentException e) {
                    reason = e.getMessage();
                }
            }
        }
        if (!reason.isEmpty()) {
            refused = sum;
            FreehandHarness.TranscriptEdit ev = new FreehandHarness.TranscriptEdit(meta.calls, when, itemsBeforeCount, parsed.size(), size, b.length, "refused", reason);
            note("[harness] transcript.json was edited but could not be loaded (" + reason + "); the previous transcript is used.");
            if (a.options().onTranscriptEdit != null) a.options().onTranscriptEdit.accept(ev);
            return null;
        }
        loadInputParts(parsed);
        for (Item it : parsed) {
            if (it.id.isEmpty()) {
                meta.nextId++;
                it.id = "i" + meta.nextId;
            }
        }
        items = parsed;
        sha = sum;
        size = b.length;
        editInFlight = true;
        dirty = true;
        return new FreehandHarness.TranscriptEdit(0, when, itemsBeforeCount, parsed.size(), sizeBefore, b.length, "adopted", "");
    }

    /** Checks the shape SPEC 8D requires of the file; throws IllegalArgumentException with the reason. */
    static void validateItems(List<Item> items) {
        if (items.isEmpty()) throw new IllegalArgumentException("no items");
        if (!"user".equals(items.get(0).role)) throw new IllegalArgumentException("the first item is not a user item");
        Set<String> open = new HashSet<>(); // calls of the latest assistant item still waiting for a result
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            String label = it.id.isEmpty() ? "#" + (i + 1) : it.id;
            switch (it.role) {
                case "user", "note" -> { }
                case "assistant" -> {
                    if (!open.isEmpty()) throw new IllegalArgumentException("call " + firstKey(open) + " has no tool result");
                    for (Item.Call c : it.calls) {
                        if (c.id.isEmpty() || c.name.isEmpty()) throw new IllegalArgumentException("item " + label + " has a call without an id or name");
                        if (seen.contains(c.id)) throw new IllegalArgumentException("call id " + c.id + " is used twice");
                        seen.add(c.id);
                        open.add(c.id);
                    }
                }
                case "tool" -> {
                    if (!open.contains(it.call)) {
                        if (seen.contains(it.call)) {
                            throw new IllegalArgumentException("call " + it.call + " has more than one tool result, or its result does not follow the assistant item that made it");
                        }
                        throw new IllegalArgumentException("tool result " + label + " answers no call");
                    }
                    open.remove(it.call);
                }
                default -> throw new IllegalArgumentException("item " + label + " has unknown role " + goQuote(it.role));
            }
        }
        if (!open.isEmpty()) throw new IllegalArgumentException("call " + firstKey(open) + " has no tool result");
    }

    private static String firstKey(Set<String> m) {
        String best = "";
        for (String k : m) if (best.isEmpty() || GoJson.compareCodePoints(k, best) < 0) best = k;
        return best;
    }

    /** Go's %q for plain strings. */
    private static String goQuote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\t') sb.append("\\t");
            else if (c == '\r') sb.append("\\r");
            else if (c < 0x20 || c == 0x7f) sb.append(String.format("\\x%02x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    // ---- the hooks ----------------------------------------------------------------------------

    /** BeforeLLM: sync, render, and the history hook (KeepHistoryTool). Returns the messages for this call. */
    synchronized List<Object> beforeLLM(List<Object> messages, int turn) {
        if (!messages.isEmpty() && isSystem(messages.get(0))) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) messages.get(0);
            sys = currentSystem(m);
        } else {
            sys = null;
        }
        sync(messages, "before-call");
        List<Object> send = render();
        lastSent = copyItems(items);
        if (a.options().keepHistoryTool) {
            LlmClient.Hooks h = a.history().hook();
            LlmClient.LLMOverride ov = h.beforeLLM.apply(new LlmClient.BeforeLLMEvent(send, null, null, turn));
            if (ov != null && ov.messages() != null) send = ov.messages();
        }
        return send;
    }

    synchronized void captureToolParts(String callId, List<ContentPart> parts) {
        toolParts.put(callId, new ArrayList<>(parts));
    }

    /**
     * The first sync of a run: the seed message carries a degraded copy of the host's prompt parts, so it is replaced
     * by the original parts (an audio or file part the style cannot take is kept as a blob).
     */
    @SuppressWarnings("unchecked")
    synchronized List<Object> withPromptParts(List<Object> messages, io.github.muthuishere.toolnexus.RunInfo ri) {
        if (promptParts != null || ri == null || ri.promptParts() == null) return messages;
        promptParts = ri.promptParts();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Map<?, ?> mm && "user".equals(mm.get("role")) && !hasToolResult((Map<String, Object>) mm)) {
                List<Object> parts = new ArrayList<>();
                for (ContentPart cp : promptParts) {
                    List<Cp> one = contentParts(List.of(cp));
                    if (one == null) return messages;
                    parts.add(one.get(0));
                }
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) mm);
                copy.put("content", parts);
                List<Object> out = new ArrayList<>(messages);
                out.set(i, copy);
                return out;
            }
        }
        return messages;
    }

    synchronized void afterRound(List<Object> messages) {
        sync(messages, "after-round");
    }

    /**
     * Restores the last transcript the provider accepted when it refused a request that carried an adopted edit; the
     * messages to retry the call with, or null.
     */
    synchronized List<Object> onRejected(int status, String body) {
        if (!editInFlight || !accepted) return null;
        String b = body == null ? "" : body.toLowerCase(Locale.ROOT);
        if (status != 400 && !(status == 422 && (b.contains("message") || b.contains("input")))) return null;
        int before = items.size(), bytesBefore = size;
        List<Item> restored = copyItems(lastAccepted);
        restored.addAll(since);
        items = restored;
        since = new ArrayList<>(since);
        editInFlight = false;
        note("[harness] the provider rejected your edited transcript.json; restored the last accepted version.");
        save();
        if (a.options().onTranscriptEdit != null) {
            a.options().onTranscriptEdit.accept(new FreehandHarness.TranscriptEdit(meta.calls, "rejected", before, items.size(), bytesBefore, size, "rolled back", ""));
        }
        List<Object> send = render();
        lastSent = copyItems(items);
        return send;
    }

    private static List<Item> copyItems(List<Item> l) { return new ArrayList<>(l); }

    /** Records one model call: the meter's numbers, and that the request was accepted (the rollback point). */
    synchronized void observe(String model, LlmClient.Usage u) {
        meta.calls++;
        lastAccepted = lastSent;
        since = new ArrayList<>();
        accepted = true;
        editInFlight = false;
        dirty = true;
        if (u == null || u.promptTokens + u.completionTokens + u.cacheReadTokens + u.cacheWriteTokens == 0) return;
        long ctx = u.promptTokens + u.cacheWriteTokens;
        if (anthropic()) ctx += u.cacheReadTokens; // anthropic's input_tokens excludes the cache
        double share = ctx > 0 ? (double) u.cacheReadTokens / (double) ctx : 0;
        FreehandHarness.MeterUsage mu = new FreehandHarness.MeterUsage(model, ctx, u.promptTokens, u.completionTokens,
                u.cacheReadTokens, u.cacheWriteTokens, share, meta.calls, "");
        meta.in += (int) ctx;
        meta.cached += (int) u.cacheReadTokens;
        meta.out += (int) u.completionTokens;
        java.util.function.Function<FreehandHarness.MeterUsage, OptionalDouble> cost = a.options().cost;
        if (cost == null && a.options().meter != null) cost = a.options().meter.cost;
        if (cost == null) {
            meta.costKnown = false;
        } else {
            OptionalDouble usd = cost.apply(mu);
            if (usd != null && usd.isPresent() && meta.costKnown) meta.cost += usd.getAsDouble();
            else meta.costKnown = false;
        }
        if (!a.options().noMeter) mu = mu.withLine(meterLine(ctx));
        pending = mu;
        if (a.options().onMeter != null) a.options().onMeter.accept(mu);
    }

    /** Renders SPEC 8D's meter note. */
    private String meterLine(long ctxTokens) {
        StringBuilder b = new StringBuilder();
        b.append("[harness] turn ").append(meta.calls).append(" | context ").append(thousands(ctxTokens));
        int w = a.options().contextWindow;
        if (w > 0) b.append(" / ").append(thousands(w));
        b.append(" tokens | total in ").append(thousands(meta.in)).append(" (cached ").append(thousands(meta.cached))
                .append(") out ").append(thousands(meta.out));
        if (meta.costKnown) b.append(" | $").append(GoJson.fixed(meta.cost, 2));
        Duration d = Duration.between(start, FreehandHarness.now());
        long nanos = d.toNanos();
        double minutes = (double) (nanos / 60_000_000_000L) + (double) (nanos % 60_000_000_000L) / (60 * 1e9);
        b.append(" | ").append(GoJson.fixed(minutes, 1)).append(" min elapsed");
        return b.toString();
    }

    static String thousands(long n) {
        String s = Long.toString(Math.abs(n));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (i > 0 && (s.length() - i) % 3 == 0) out.append(',');
            out.append(s.charAt(i));
        }
        return (n < 0 ? "-" : "") + out;
    }

    /** Keeps one bash call's full output under outputs/ and returns its path ("" when it could not be written). */
    String saveOutput(byte[] out) {
        int turn, k;
        synchronized (this) {
            turn = meta.calls;
            if (bashTurn != turn) {
                bashTurn = turn;
                bashK = 0;
            }
            bashK++;
            k = bashK;
        }
        Path d = dir.resolve("outputs");
        try {
            Files.createDirectories(d);
            Path p = d.resolve(String.format("t%03d_c%d.txt", turn, k));
            Files.write(p, out);
            return p.toString();
        } catch (IOException e) {
            return "";
        }
    }

    // ---- first-message context block ----------------------------------------------------------

    String contextBlock(List<Item.Part> attached) {
        List<String> lines = new ArrayList<>();
        String env = a.environmentLine();
        if (!env.isEmpty()) lines.add(env);
        if (!info.skills.isEmpty()) {
            lines.add(FreehandHarness.SKILLS_HEADER);
            lines.addAll(info.skills);
        }
        if (info.bridged > 0) lines.add(FreehandHarness.toolsLine(info.bridged, info.servers));
        if (!attached.isEmpty()) {
            lines.add(FreehandHarness.ATTACHMENTS_HEADER);
            for (Item.Part p : attached) {
                lines.add("- " + dir.resolve("blobs").resolve(p.blob) + "  " + p.mimeType + "  " + p.name + "  " + p.bytes + " bytes");
            }
        }
        return String.join("\n", lines);
    }

    // ---- wire <-> items -----------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> toMaps(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object e : l) if (e instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        }
        return out;
    }

    private static String s(Map<String, Object> m, String k) {
        return m.get(k) instanceof String v ? v : "";
    }

    static boolean hasToolResult(Map<String, Object> m) {
        for (Map<String, Object> b : toMaps(m.get("content"))) if ("tool_result".equals(b.get("type"))) return true;
        return false;
    }

    /** Reads a part list in the canonical shape or the client's wire blocks; null when it is not one. */
    @SuppressWarnings("unchecked")
    static List<Cp> contentParts(Object v) {
        if (!(v instanceof List<?> l)) return null;
        List<Cp> out = new ArrayList<>();
        for (Object e : l) {
            if (e instanceof Cp c) {
                out.add(c);
            } else if (e instanceof ContentPart p) {
                out.add(new Cp(p.type(), p.text() == null ? "" : p.text(), p.mimeType() == null ? "" : p.mimeType(),
                        p.data() == null ? "" : p.data(), p.url() == null ? "" : p.url(), p.name() == null ? "" : p.name()));
            } else if (e instanceof Map<?, ?> m) {
                Cp cp = partFromMap((Map<String, Object>) m);
                if (cp == null) return null;
                out.add(cp);
            } else {
                return null;
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** Reads a §1B part, or one of the client's wire blocks (openai image_url / file / input_audio, anthropic image / document). */
    @SuppressWarnings("unchecked")
    static Cp partFromMap(Map<String, Object> m) {
        String t = s(m, "type");
        switch (t) {
            case "text":
                return Cp.text(s(m, "text"));
            case "image", "file", "audio", "document": {
                String type = "document".equals(t) ? "file" : t;
                String mime = s(m, "mimeType"), data = s(m, "data"), url = s(m, "url");
                if (m.get("source") instanceof Map<?, ?> src) { // anthropic block
                    Map<String, Object> sm = (Map<String, Object>) src;
                    if (!s(sm, "data").isEmpty() || "base64".equals(s(sm, "type"))) {
                        data = s(sm, "data");
                        mime = s(sm, "media_type");
                    } else {
                        url = s(sm, "url");
                    }
                }
                if ("file".equals(t) && m.get("file") instanceof Map<?, ?> fm) { // openai file block
                    Map<String, Object> f = (Map<String, Object>) fm;
                    url = s(f, "file_data");
                    return new Cp("file", "", mime, "", url, s(f, "filename"));
                }
                return new Cp(type, "", mime, data, url, s(m, "name"));
            }
            case "image_url": {
                Object iu = m.get("image_url");
                String url = iu instanceof Map<?, ?> im ? s((Map<String, Object>) im, "url") : iu instanceof String x ? x : "";
                return new Cp("image", "", "", "", url, "");
            }
            case "input_audio": {
                Map<String, Object> au = m.get("input_audio") instanceof Map<?, ?> am ? (Map<String, Object>) am : Map.of();
                String fmt = s(au, "format");
                String mime = fmt.equals("mp3") ? "audio/mpeg" : fmt.equals("wav") ? "audio/wav" : "audio/" + fmt;
                return new Cp("audio", "", mime, s(au, "data"), "", "");
            }
            default:
                return null;
        }
    }

    /** Converts loop messages to items, storing attachments as blobs; also the user attachments it stored. */
    List<Item> fromWire(List<Object> msgs, List<Item.Part> attached) {
        List<Item> items = new ArrayList<>();
        for (Object raw : msgs) {
            if (!(raw instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) raw;
            String role = s(m, "role");
            switch (role) {
                case "system" -> { }
                case "user" -> {
                    if (hasToolResult(m)) {
                        List<Item.Part> text = new ArrayList<>();
                        for (Map<String, Object> b : toMaps(m.get("content"))) {
                            Object type = b.get("type");
                            if ("tool_result".equals(type)) {
                                items.add(toolItem(s(b, "tool_use_id"), resultParts(b.get("content"), b.get("parts"), s(b, "tool_use_id"))));
                            } else if ("text".equals(type)) {
                                text.add(Item.Part.text(s(b, "text")));
                            }
                        }
                        if (!text.isEmpty()) items.add(new Item("user", text));
                        continue;
                    }
                    List<Item.Part> parts = userParts(m.get("content"));
                    for (Item.Part p : parts) if (!p.blob.isEmpty()) attached.add(p);
                    items.add(new Item("user", parts));
                }
                case "assistant", "model" -> items.add(assistantItem(m));
                case "tool" -> items.add(toolItem(s(m, "tool_call_id"), resultParts(m.get("content"), m.get("parts"), s(m, "tool_call_id"))));
                default -> { }
            }
        }
        return items;
    }

    private static Item toolItem(String call, List<Item.Part> parts) {
        Item it = new Item("tool", parts);
        it.call = call;
        return it;
    }

    private List<Item.Part> userParts(Object content) {
        if (content instanceof String str) return new ArrayList<>(List.of(Item.Part.text(str)));
        List<Cp> cps = contentParts(content);
        if (cps != null) {
            List<Item.Part> out = new ArrayList<>();
            for (Cp cp : cps) out.add(storePart(cp));
            return out;
        }
        List<Item.Part> out = new ArrayList<>();
        for (Map<String, Object> b : toMaps(content)) {
            if (b.get("text") instanceof String t) out.add(Item.Part.text(t));
        }
        if (out.isEmpty()) out.add(Item.Part.text(content == null ? "<nil>" : String.valueOf(content)));
        return out;
    }

    /** A tool result: its text, then its attachments. */
    private List<Item.Part> resultParts(Object content, Object parts, String callId) {
        List<Item.Part> out = new ArrayList<>();
        if (content instanceof String c) {
            out.add(Item.Part.text(c));
        } else {
            List<Cp> cps = contentParts(content);
            if (cps != null) {
                for (Cp cp : cps) out.add(storePart(cp));
            } else {
                for (Map<String, Object> b : toMaps(content)) {
                    if (b.get("text") instanceof String t) out.add(Item.Part.text(t));
                }
            }
        }
        List<Cp> extra = contentParts(parts);
        List<ContentPart> captured = toolParts.remove(callId);
        if (extra != null) {
            for (Cp cp : extra) out.add(storePart(cp));
        } else {
            if (captured != null && content instanceof String) {
                for (ContentPart cp : captured) {
                    List<Cp> one = contentParts(List.of(cp));
                    if (one != null) out.add(storePart(one.get(0)));
                }
            }
        }
        if (out.isEmpty()) out.add(Item.Part.text(""));
        return out;
    }

    @SuppressWarnings("unchecked")
    private Item assistantItem(Map<String, Object> m) {
        Item it = new Item("assistant");
        Object c = m.get("content");
        if (c instanceof String str) {
            if (!str.isEmpty()) it.parts.add(Item.Part.text(str));
        } else {
            for (Map<String, Object> b : toMaps(c)) {
                Object type = b.get("type");
                if ("text".equals(type)) {
                    String t = s(b, "text");
                    if (!t.isEmpty()) it.parts.add(Item.Part.text(t));
                } else if ("tool_use".equals(type)) {
                    Map<String, Object> args = b.get("input") instanceof Map<?, ?> im ? (Map<String, Object>) im : new LinkedHashMap<>();
                    it.calls.add(new Item.Call(s(b, "id"), s(b, "name"), args));
                }
            }
        }
        for (Map<String, Object> tc : toMaps(m.get("tool_calls"))) {
            Map<String, Object> fn = tc.get("function") instanceof Map<?, ?> fm ? (Map<String, Object>) fm : new LinkedHashMap<>();
            Map<String, Object> args = new LinkedHashMap<>();
            Object a = fn.get("arguments");
            if (a instanceof String str) {
                if (!str.strip().isEmpty()) {
                    try {
                        Object parsed = GoJson.parse(str);
                        if (parsed instanceof Map<?, ?> pm) args = (Map<String, Object>) pm;
                        else if (parsed == null) args = null;
                        else args = rawArgs(str);
                    } catch (Exception e) {
                        args = rawArgs(str);
                    }
                }
            } else if (a instanceof Map<?, ?> am) {
                args = (Map<String, Object>) am;
            }
            it.calls.add(new Item.Call(s(tc, "id"), s(fn, "name"), args));
        }
        return it;
    }

    private static Map<String, Object> rawArgs(String raw) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("_raw", raw);
        return m;
    }

    // ---- items -> wire ------------------------------------------------------------------------

    private static String joinText(List<Item.Part> parts) {
        List<String> texts = new ArrayList<>();
        for (Item.Part p : parts) if ("text".equals(p.type)) texts.add(p.text);
        return String.join("\n", texts);
    }

    /** Builds the request messages for the style from the transcript (canonical shape). */
    List<Object> render() {
        List<Object> out = new ArrayList<>();
        if (sys != null && !anthropic()) out.add(sys);
        Map<String, String> names = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            switch (it.role) {
                case "user" -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("role", "user");
                    m.put("content", userContent(it.parts));
                    out.add(m);
                }
                case "note" -> {
                    List<String> lines = new ArrayList<>(List.of(it.text));
                    while (i + 1 < items.size() && "note".equals(items.get(i + 1).role)) {
                        i++;
                        lines.add(items.get(i).text);
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("role", "user");
                    m.put("content", String.join("\n", lines));
                    out.add(m);
                }
                case "assistant" -> {
                    for (Item.Call c : it.calls) names.put(c.id, c.name);
                    if (anthropic()) {
                        List<Object> blocks = new ArrayList<>();
                        String t = joinText(it.parts);
                        if (!t.isEmpty()) blocks.add(textBlock(t));
                        for (Item.Call c : it.calls) {
                            Map<String, Object> b = new LinkedHashMap<>();
                            b.put("type", "tool_use");
                            b.put("id", c.id);
                            b.put("name", c.name);
                            b.put("input", c.args == null ? new LinkedHashMap<String, Object>() : c.args);
                            blocks.add(b);
                        }
                        if (blocks.isEmpty()) continue;
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("role", "assistant");
                        m.put("content", blocks);
                        out.add(m);
                        continue;
                    }
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", "assistant");
                    msg.put("content", joinText(it.parts));
                    if (!it.calls.isEmpty()) {
                        List<Object> calls = new ArrayList<>();
                        for (Item.Call c : it.calls) {
                            Map<String, Object> fn = new LinkedHashMap<>();
                            fn.put("name", c.name);
                            fn.put("arguments", GoJson.compact(c.args == null ? new LinkedHashMap<String, Object>() : c.args, true, true));
                            Map<String, Object> call = new LinkedHashMap<>();
                            call.put("id", c.id);
                            call.put("type", "function");
                            call.put("function", fn);
                            calls.add(call);
                        }
                        msg.put("tool_calls", calls);
                    }
                    out.add(msg);
                }
                case "tool" -> {
                    if (anthropic()) {
                        List<Object> blocks = new ArrayList<>();
                        while (true) {
                            Item t = items.get(i);
                            Object[] rc = resultContent(t.parts);
                            Map<String, Object> b = new LinkedHashMap<>();
                            b.put("type", "tool_result");
                            b.put("tool_use_id", t.call);
                            b.put("content", rc[0]);
                            @SuppressWarnings("unchecked") List<Cp> atts = (List<Cp>) rc[1];
                            if (!atts.isEmpty()) b.put("parts", cpMaps(atts));
                            blocks.add(b);
                            if (i + 1 < items.size() && "tool".equals(items.get(i + 1).role)) {
                                i++;
                                continue;
                            }
                            break;
                        }
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("role", "user");
                        m.put("content", blocks);
                        out.add(m);
                        continue;
                    }
                    Object[] rc = resultContent(it.parts);
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", "tool");
                    msg.put("tool_call_id", it.call);
                    msg.put("content", rc[0]);
                    @SuppressWarnings("unchecked") List<Cp> atts = (List<Cp>) rc[1];
                    if (!atts.isEmpty()) {
                        msg.put("parts", cpMaps(atts));
                        msg.put("name", names.getOrDefault(it.call, ""));
                    }
                    out.add(msg);
                }
                default -> { }
            }
        }
        return out;
    }

    private static Map<String, Object> textBlock(String t) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("type", "text");
        b.put("text", t);
        return b;
    }

    private static List<Object> cpMaps(List<Cp> cps) {
        List<Object> l = new ArrayList<>();
        for (Cp c : cps) l.add(c.toMap());
        return l;
    }

    /** A plain string for one text part, else a §1B part list. */
    private Object userContent(List<Item.Part> parts) {
        if (parts.size() == 1 && "text".equals(parts.get(0).type)) return parts.get(0).text;
        List<Object> out = new ArrayList<>();
        for (Item.Part p : parts) out.add(renderPart(p).toMap());
        if (out.isEmpty()) return "";
        return out;
    }

    /** A tool result's text and the attachments the style carries; the others become text. */
    private Object[] resultContent(List<Item.Part> parts) {
        List<String> texts = new ArrayList<>();
        List<Cp> atts = new ArrayList<>();
        for (Item.Part p : parts) {
            Cp cp = renderPart(p);
            if ("text".equals(cp.type())) texts.add(cp.text());
            else atts.add(cp);
        }
        return new Object[] {String.join("\n", texts), atts};
    }

    /** Turns a transcript part into a §1B part the style can carry, or a text note naming its file. */
    private Cp renderPart(Item.Part p) {
        if ("text".equals(p.type)) return Cp.text(p.text);
        if (!p.blob.isEmpty()) {
            byte[] data;
            try {
                data = readBlob(p.blob);
            } catch (IOException | RuntimeException e) {
                return Cp.text("[" + p.type + " missing: blobs/" + p.blob + "]");
            }
            Cp cp = new Cp(p.type, "", p.mimeType, Base64.getEncoder().encodeToString(data), "", p.name);
            if (!supported(cp)) {
                return Cp.text("[" + p.type + " attached: blobs/" + p.blob + " " + p.mimeType + " " + p.bytes + " bytes; open it from bash]");
            }
            return cp;
        }
        if (isRemoteUrl(p.url)) {
            Cp cp = new Cp(p.type, "", p.mimeType, "", p.url, p.name);
            if (!supported(cp)) return Cp.text("[" + p.type + " attached: " + p.url + "]");
            return cp;
        }
        if (!p.url.isEmpty()) return Cp.text("[image not attached: not loaded]");
        return Cp.text("");
    }

    private boolean supported(Cp cp) {
        try {
            String mime = cp.mimeType();
            if (mime.isEmpty()) mime = "image".equals(cp.type()) ? "image/png" : "audio".equals(cp.type()) ? "audio/wav" : "application/octet-stream";
            ContentPart part = cp.data().isEmpty()
                    ? ContentPart.ofUrl(cp.type(), mime, cp.url())
                    : ContentPart.ofBase64(cp.type(), mime, cp.data());
            return ContentParts.partSupported(style, part);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---- attachments --------------------------------------------------------------------------

    static String blobExt(String mime) {
        return switch (mime == null ? "" : mime.toLowerCase(Locale.ROOT)) {
            case "image/png" -> "png";
            case "image/jpeg", "image/jpg" -> "jpg";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            case "application/pdf" -> "pdf";
            case "audio/wav", "audio/x-wav", "audio/wave" -> "wav";
            case "audio/mpeg", "audio/mp3" -> "mp3";
            case "text/plain" -> "txt";
            default -> "bin";
        };
    }

    /** Stores data under blobs/&lt;sha256&gt;.&lt;ext&gt; and returns the stored part. */
    Item.Part saveBlob(String kind, String mime, String name, byte[] data) throws IOException {
        String blob = shaOf(data) + "." + blobExt(mime);
        Path d = dir.resolve("blobs");
        Files.createDirectories(d);
        Path p = d.resolve(blob);
        if (!Files.exists(p)) writeAtomic(p, data);
        Item.Part part = new Item.Part();
        part.type = kind;
        part.mimeType = mime == null ? "" : mime;
        part.name = name == null ? "" : name;
        part.blob = blob;
        part.bytes = data.length;
        return part;
    }

    byte[] readBlob(String blob) throws IOException {
        if (!blob.equals(Path.of(blob).getFileName().toString()) || blob.startsWith(".")) throw new IOException("bad blob name");
        return Files.readAllBytes(dir.resolve("blobs").resolve(blob));
    }

    static boolean isRemoteUrl(String u) {
        String l = u.toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://");
    }

    /** Converts a §1B part to a transcript part: text stays text, inline data becomes a blob, a remote URL is kept. */
    Item.Part storePart(Cp cp) {
        if ("text".equals(cp.type()) || cp.type().isEmpty()) return Item.Part.text(cp.text());
        byte[] data;
        String mime = cp.mimeType();
        if (!cp.data().isEmpty()) {
            try {
                data = Base64.getDecoder().decode(cp.data());
            } catch (IllegalArgumentException e) {
                return Item.Part.text("[" + cp.type() + " not stored: bad base64]");
            }
        } else if (cp.url().startsWith("data:")) {
            String rest = cp.url().substring(5);
            int comma = rest.indexOf(',');
            String meta = comma < 0 ? rest : rest.substring(0, comma);
            String payload = comma < 0 ? "" : rest.substring(comma + 1);
            int semi = meta.indexOf(';');
            String m = semi < 0 ? meta : meta.substring(0, semi);
            if (!m.isEmpty() && mime.isEmpty()) mime = m;
            try {
                data = Base64.getDecoder().decode(payload);
            } catch (IllegalArgumentException e) {
                return Item.Part.text("[" + cp.type() + " not stored: bad data URL]");
            }
        } else {
            Item.Part p = new Item.Part();
            p.type = cp.type();
            p.mimeType = mime;
            p.name = cp.name();
            p.url = cp.url();
            return p;
        }
        try {
            return saveBlob(cp.type(), mime, cp.name(), data);
        } catch (IOException e) {
            return Item.Part.text("[" + cp.type() + " not stored: " + e.getMessage() + "]");
        }
    }

    /** Stores a bridged tool's non-text parts and returns one announcement line per part, for tn-tool's output. */
    synchronized List<String> saveToolParts(List<ContentPart> parts) {
        List<String> lines = new ArrayList<>();
        for (ContentPart cp : parts) {
            if (ContentPart.TEXT.equals(cp.type())) continue;
            List<Cp> one = contentParts(List.of(cp));
            if (one == null) continue;
            Item.Part p = storePart(one.get(0));
            if (p.blob.isEmpty()) {
                if (!p.url.isEmpty()) lines.add("[" + cp.type() + " at " + p.url + " " + (cp.mimeType() == null ? "" : cp.mimeType()) + "]");
                else lines.add(p.text);
                continue;
            }
            lines.add("[" + p.type + " saved: " + dir.resolve("blobs").resolve(p.blob) + " " + p.mimeType + " " + p.bytes + " bytes; add it to transcript.json to view it]");
        }
        return lines;
    }

    /** Sniffs png, jpeg, gif and webp by their magic bytes. */
    static String imageMime(byte[] h) {
        if (h.length >= 8 && h[0] == (byte) 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G' && h[4] == '\r' && h[5] == '\n' && h[6] == 0x1a && h[7] == '\n') return "image/png";
        if (h.length >= 3 && h[0] == (byte) 0xFF && h[1] == (byte) 0xD8 && h[2] == (byte) 0xFF) return "image/jpeg";
        if (h.length >= 6 && (new String(h, 0, 6, StandardCharsets.ISO_8859_1).equals("GIF87a") || new String(h, 0, 6, StandardCharsets.ISO_8859_1).equals("GIF89a"))) return "image/gif";
        if (h.length >= 12 && new String(h, 0, 4, StandardCharsets.ISO_8859_1).equals("RIFF") && new String(h, 8, 4, StandardCharsets.ISO_8859_1).equals("WEBP")) return "image/webp";
        return "";
    }

    private List<Path> allowedRoots() {
        List<Path> out = new ArrayList<>();
        for (String r : new String[] {a.workDir(), dir.toString(), System.getProperty("java.io.tmpdir"), "/tmp"}) {
            if (r == null || r.isEmpty()) continue;
            try {
                out.add(Path.of(r).toRealPath());
            } catch (IOException | RuntimeException ignored) {
                // a root that does not exist allows nothing
            }
        }
        return out;
    }

    /** Loads an input-form image part, or says why it cannot: {part, reason}. */
    private Object[] loadImage(String url) {
        String p = url.startsWith("file://") ? url.substring(7) : url;
        Path path = Path.of(p);
        if (!path.isAbsolute()) path = Path.of(a.workDir()).resolve(p);
        Path real;
        try {
            real = path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return new Object[] {null, "not found"};
        }
        if (!Files.isRegularFile(real)) {
            return new Object[] {null, Files.exists(real) ? "not a regular file" : "not found"};
        }
        boolean ok = false;
        for (Path r : allowedRoots()) {
            if (real.startsWith(r)) {
                ok = true;
                break;
            }
        }
        if (!ok) return new Object[] {null, "outside allowed folders"};
        long max = a.options().imageMaxBytes > 0 ? a.options().imageMaxBytes : FreehandHarness.DEFAULT_IMAGE_MAX_BYTES;
        try {
            if (Files.size(real) > max) return new Object[] {null, "too large"};
            byte[] data = Files.readAllBytes(real);
            String mime = imageMime(data);
            if (mime.isEmpty()) return new Object[] {null, "not an image"};
            return new Object[] {saveBlob("image", mime, real.getFileName().toString(), data), ""};
        } catch (IOException e) {
            return new Object[] {null, "not found"};
        }
    }

    /** Rewrites every input-form image part of an edited transcript to the stored form, or to [image not attached: REASON]. */
    private void loadInputParts(List<Item> its) {
        for (Item it : its) {
            for (int j = 0; j < it.parts.size(); j++) {
                Item.Part p = it.parts.get(j);
                if (!p.blob.isEmpty() || p.url.isEmpty() || isRemoteUrl(p.url) || p.url.startsWith("data:")) continue;
                if (!"image".equals(p.type)) {
                    it.parts.set(j, Item.Part.text("[" + p.type + " not attached: only images can be added by path]"));
                    continue;
                }
                Object[] r = loadImage(p.url);
                if (!((String) r[1]).isEmpty()) it.parts.set(j, Item.Part.text("[image not attached: " + r[1] + "]"));
                else it.parts.set(j, (Item.Part) r[0]);
            }
        }
    }
}

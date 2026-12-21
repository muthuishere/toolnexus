package io.github.muthuishere.toolnexus.harness.freehand;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One entry of transcript.json (SPEC 8D). The file never depends on the provider style; the harness converts
 * items to and from the client's messages. Field order and omission match Go's struct tags.
 */
final class Item {
    /** A text part or an attachment part (stored form: blob; input form, model edits only: url). */
    static final class Part {
        String type = "";
        String text = "";
        String mimeType = "";
        String name = "";
        String blob = "";
        long bytes;
        String url = "";

        static Part text(String t) {
            Part p = new Part();
            p.type = "text";
            p.text = t == null ? "" : t;
            return p;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", type);
            if (!text.isEmpty()) m.put("text", text);
            if (!mimeType.isEmpty()) m.put("mimeType", mimeType);
            if (!name.isEmpty()) m.put("name", name);
            if (!blob.isEmpty()) m.put("blob", blob);
            if (bytes != 0) m.put("bytes", bytes);
            if (!url.isEmpty()) m.put("url", url);
            return m;
        }
    }

    /** One tool call of an assistant item. */
    static final class Call {
        String id = "";
        String name = "";
        Map<String, Object> args;

        Call() {}

        Call(String id, String name, Map<String, Object> args) {
            this.id = id;
            this.name = name;
            this.args = args;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("args", args);
            return m;
        }
    }

    String id = "";
    String role = ""; // user | assistant | tool | note
    List<Part> parts = new ArrayList<>();
    List<Call> calls = new ArrayList<>();
    String call = "";
    String text = "";

    Item() {}

    Item(String role) {
        this.role = role;
    }

    Item(String role, List<Part> parts) {
        this.role = role;
        this.parts = parts;
    }

    static Item note(String text) {
        Item it = new Item("note");
        it.text = text;
        return it;
    }

    /** A shallow copy (parts and calls lists are copied, their elements shared; elements are never mutated in place). */
    Item copy() {
        Item c = new Item();
        c.id = id;
        c.role = role;
        c.parts = new ArrayList<>(parts);
        c.calls = new ArrayList<>(calls);
        c.call = call;
        c.text = text;
        return c;
    }

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("role", role);
        if (!parts.isEmpty()) {
            List<Object> l = new ArrayList<>();
            for (Part p : parts) l.add(p.toMap());
            m.put("parts", l);
        }
        if (!calls.isEmpty()) {
            List<Object> l = new ArrayList<>();
            for (Call c : calls) l.add(c.toMap());
            m.put("calls", l);
        }
        if (!call.isEmpty()) m.put("call", call);
        if (!text.isEmpty()) m.put("text", text);
        return m;
    }

    /** Thrown for an item that does not fit the item shape (the detail is the parser's own wording). */
    static final class FormatException extends Exception {
        FormatException(String m) {
            super(m);
        }
    }

    /** Reads one parsed JSON value as an item, the way Go's typed Unmarshal does: wrong types fail, unknown fields are dropped. */
    @SuppressWarnings("unchecked")
    static Item fromJson(Object raw) throws FormatException {
        if (!(raw instanceof Map<?, ?> m)) throw new FormatException("cannot unmarshal " + kind(raw) + " into an item");
        Item it = new Item();
        it.id = str(m, "id");
        it.role = str(m, "role");
        it.call = str(m, "call");
        it.text = str(m, "text");
        Object ps = m.get("parts");
        if (ps != null) {
            if (!(ps instanceof List<?> l)) throw new FormatException("parts: cannot unmarshal " + kind(ps) + " into a list");
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> pm)) throw new FormatException("parts: cannot unmarshal " + kind(o) + " into a part");
                Part p = new Part();
                p.type = str(pm, "type");
                p.text = str(pm, "text");
                p.mimeType = str(pm, "mimeType");
                p.name = str(pm, "name");
                p.blob = str(pm, "blob");
                p.url = str(pm, "url");
                Object b = pm.get("bytes");
                if (b != null) {
                    if (!(b instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
                        throw new FormatException("bytes: cannot unmarshal " + kind(b) + " into an integer");
                    }
                    p.bytes = n.longValue();
                }
                it.parts.add(p);
            }
        }
        Object cs = m.get("calls");
        if (cs != null) {
            if (!(cs instanceof List<?> l)) throw new FormatException("calls: cannot unmarshal " + kind(cs) + " into a list");
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> cm)) throw new FormatException("calls: cannot unmarshal " + kind(o) + " into a call");
                Call c = new Call();
                c.id = str(cm, "id");
                c.name = str(cm, "name");
                Object a = cm.get("args");
                if (a != null && !(a instanceof Map)) throw new FormatException("args: cannot unmarshal " + kind(a) + " into an object");
                c.args = (Map<String, Object>) a;
                it.calls.add(c);
            }
        }
        return it;
    }

    private static String str(Map<?, ?> m, String k) throws FormatException {
        Object v = m.get(k);
        if (v == null) return "";
        if (!(v instanceof String s)) throw new FormatException(k + ": cannot unmarshal " + kind(v) + " into a string");
        return s;
    }

    private static String kind(Object o) {
        if (o == null) return "null";
        if (o instanceof String) return "string";
        if (o instanceof Number) return "number";
        if (o instanceof Boolean) return "bool";
        if (o instanceof List) return "array";
        return "object";
    }
}

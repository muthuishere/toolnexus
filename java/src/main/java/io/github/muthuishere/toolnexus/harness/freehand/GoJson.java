package io.github.muthuishere.toolnexus.harness.freehand;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * JSON encoding that matches Go's {@code encoding/json} byte for byte where the fixtures pin it: sorted keys
 * (optional), {@code <>&} escaping (optional), {@code \u2028}/{@code \u2029} always escaped, integral numbers
 * without a fraction, floats in the shortest form with Go's exponent rule. Parsing is Jackson's.
 */
final class GoJson {
    private GoJson() {}

    /** Code-point order, the order Go sorts strings in (byte-wise UTF-8). */
    static int compareCodePoints(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i), y = b.codePointAt(j);
            if (x != y) return Integer.compare(x, y);
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    /** Compact encoding. */
    /** Go-side compactJSON: sorted keys, no HTML escaping. */
    static String compactJSON(Object v) {
        return compact(v, true, false);
    }

    /** The JSON string body of s (no surrounding quotes), escaped as Go's encoder does without HTML escaping. */
    static String escaped(String s) {
        StringBuilder sb = new StringBuilder();
        string(sb, s, false);
        return sb.substring(1, sb.length() - 1);
    }

    static String compact(Object v, boolean sortKeys, boolean escapeHtml) {
        StringBuilder sb = new StringBuilder();
        write(sb, v, sortKeys, escapeHtml, null, 0);
        return sb.toString();
    }

    /** Encoding with a two-space indent, as Go's {@code SetIndent("", "  ")}. */
    static String indented(Object v, boolean sortKeys, boolean escapeHtml) {
        StringBuilder sb = new StringBuilder();
        write(sb, v, sortKeys, escapeHtml, "  ", 0);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder sb, Object v, boolean sort, boolean html, String indent, int depth) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            string(sb, s, html);
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Number n) {
            sb.append(number(n));
        } else if (v instanceof Map<?, ?> m) {
            List<Map.Entry<String, Object>> es = new ArrayList<>();
            for (Map.Entry<?, ?> e : m.entrySet()) es.add(Map.entry(String.valueOf(e.getKey()), e.getValue() == null ? NULL : e.getValue()));
            if (sort) es.sort((x, y) -> compareCodePoints(x.getKey(), y.getKey()));
            if (es.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : es) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, indent, depth + 1);
                string(sb, e.getKey(), html);
                sb.append(indent == null ? ":" : ": ");
                write(sb, e.getValue() == NULL ? null : e.getValue(), sort, html, indent, depth + 1);
            }
            newline(sb, indent, depth);
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            List<Object> l = new ArrayList<>();
            for (Object o : it) l.add(o);
            writeList(sb, l, sort, html, indent, depth);
        } else if (v instanceof Object[] arr) {
            writeList(sb, java.util.Arrays.asList(arr), sort, html, indent, depth);
        } else {
            string(sb, String.valueOf(v), html);
        }
    }

    private static final Object NULL = new Object();

    private static void writeList(StringBuilder sb, List<Object> l, boolean sort, boolean html, String indent, int depth) {
        if (l.isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        boolean first = true;
        for (Object o : l) {
            if (!first) sb.append(',');
            first = false;
            newline(sb, indent, depth + 1);
            write(sb, o, sort, html, indent, depth + 1);
        }
        newline(sb, indent, depth);
        sb.append(']');
    }

    private static void newline(StringBuilder sb, String indent, int depth) {
        if (indent == null) return;
        sb.append('\n');
        for (int i = 0; i < depth; i++) sb.append(indent);
    }

    static void string(StringBuilder sb, String s, boolean html) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\u2028' -> sb.append("\\u2028");
                case '\u2029' -> sb.append("\\u2029");
                case '<', '>', '&' -> {
                    if (html) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    /** A number as Go's float64 marshal prints it (integral values without a fraction). */
    static String number(Number n) {
        if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte
                || n instanceof java.math.BigInteger) {
            return n.toString();
        }
        double d = n.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
        if (d == 0) return "0";
        double abs = Math.abs(d);
        BigDecimal bd = new BigDecimal(Double.toString(d)).stripTrailingZeros();
        if (abs < 1e-6 || abs >= 1e21) {
            String digits = bd.unscaledValue().abs().toString();
            int exp = digits.length() - 1 - bd.scale();
            StringBuilder sb = new StringBuilder();
            if (d < 0) sb.append('-');
            sb.append(digits.charAt(0));
            if (digits.length() > 1) sb.append('.').append(digits, 1, digits.length());
            sb.append('e').append(exp < 0 ? '-' : '+');
            int ae = Math.abs(exp);
            if (ae < 10) sb.append('0');
            sb.append(ae);
            return sb.toString();
        }
        return bd.toPlainString();
    }

    /** printf("%.Nf") of {@code v}: the exact binary value, an exact tie going to even. */
    static String fixed(double v, int decimals) {
        BigDecimal bd = new BigDecimal(v).setScale(decimals, RoundingMode.HALF_EVEN);
        String s = bd.toPlainString();
        if (bd.signum() == 0 && (Double.doubleToRawLongBits(v) < 0) && !s.startsWith("-")) s = "-" + s;
        return s;
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** Parses JSON text into maps, lists, strings, numbers, booleans and null. */
    static Object parse(String text) {
        return MAPPER.readValue(text, Object.class);
    }
}

using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;

namespace Toolnexus.Harness;

/// <summary>Small helpers freehand shares: Go-compatible JSON text, printf-exact fixed formatting, code-point order.</summary>
internal static class FreehandUtil
{
    /// <summary>Orders strings by Unicode code point (UTF-8 byte order), not by UTF-16 unit.</summary>
    internal sealed class CodePointComparer : IComparer<string>
    {
        internal static readonly CodePointComparer Instance = new();

        public int Compare(string? x, string? y)
        {
            var a = (x ?? "").EnumerateRunes().GetEnumerator();
            var b = (y ?? "").EnumerateRunes().GetEnumerator();
            while (true)
            {
                var ha = a.MoveNext();
                var hb = b.MoveNext();
                if (!ha || !hb) return ha == hb ? 0 : ha ? 1 : -1;
                var c = a.Current.Value.CompareTo(b.Current.Value);
                if (c != 0) return c;
            }
        }
    }

    /// <summary>printf <c>%.Nf</c> of <paramref name="v"/>: the exact binary value rounded half to even, so 0.125 is
    /// "0.12" and 0.375 "0.38" (JavaScript toFixed and decimal casts round ties up).</summary>
    internal static string Fixed(double v, int decimals)
    {
        if (double.IsNaN(v)) return "NaN";
        if (double.IsInfinity(v)) return v > 0 ? "+Inf" : "-Inf";
        var bits = BitConverter.DoubleToInt64Bits(v);
        var neg = bits < 0;
        var exp = (int)((bits >> 52) & 0x7FF);
        var frac = bits & ((1L << 52) - 1);
        BigInteger m;
        int e;
        if (exp == 0) { m = frac; e = -1074; }
        else { m = frac | (1L << 52); e = exp - 1075; }
        var num = m * BigInteger.Pow(10, decimals);
        var den = BigInteger.One;
        if (e >= 0) num <<= e; else den <<= -e;
        var q = BigInteger.DivRem(num, den, out var r);
        var twice = r * 2;
        var cmp = twice.CompareTo(den);
        if (cmp > 0 || (cmp == 0 && !q.IsEven)) q += 1;
        var digits = q.ToString(CultureInfo.InvariantCulture).PadLeft(decimals + 1, '0');
        var s = decimals == 0 ? digits : digits[..^decimals] + "." + digits[^decimals..];
        return neg && q != 0 ? "-" + s : (neg ? "-" + s : s);
    }

    /// <summary>Go <c>Duration.Seconds()</c> of a duration in nanoseconds.</summary>
    internal static double Seconds(long ns) => (double)(ns / 1_000_000_000L) + (double)(ns % 1_000_000_000L) / 1e9;

    /// <summary>Go <c>Duration.Minutes()</c> of a duration in nanoseconds.</summary>
    internal static double Minutes(long ns)
    {
        const long minute = 60L * 1_000_000_000L;
        return (double)(ns / minute) + (double)(ns % minute) / (60 * 1e9);
    }

    internal static string Hex(byte[] b) => Convert.ToHexString(b).ToLowerInvariant();

    /// <summary>1234567 becomes "1,234,567".</summary>
    internal static string Thousands(long n)
    {
        var s = n.ToString(CultureInfo.InvariantCulture);
        var neg = s.StartsWith('-');
        if (neg) s = s[1..];
        var sb = new StringBuilder();
        for (var i = 0; i < s.Length; i++)
        {
            if (i > 0 && (s.Length - i) % 3 == 0) sb.Append(',');
            sb.Append(s[i]);
        }
        return neg ? "-" + sb : sb.ToString();
    }

    internal static string Str(object? v) => v switch
    {
        string s => s,
        JsonElement { ValueKind: JsonValueKind.String } je => je.GetString() ?? "",
        _ => "",
    };

    /// <summary>The string under <paramref name="key"/>, or "" when absent or not a string.</summary>
    internal static string Str(IDictionary<string, object?>? d, string key) => d != null && d.TryGetValue(key, out var v) ? Str(v) : "";

    internal static object? Get(IDictionary<string, object?>? d, string key) => d != null && d.TryGetValue(key, out var v) ? v : null;

    // ---------------------------------------------------------------- Go encoding/json compatible text

    /// <summary>Go <c>json.Indent(compact, "", "  ")</c>: two-space indent, ": " after keys, empty containers stay "{}" and "[]".</summary>
    internal static string Indent(string compact)
    {
        var sb = new StringBuilder();
        var depth = 0;
        var inStr = false;
        for (var i = 0; i < compact.Length; i++)
        {
            var c = compact[i];
            if (inStr)
            {
                sb.Append(c);
                if (c == '\\' && i + 1 < compact.Length) sb.Append(compact[++i]);
                else if (c == '"') inStr = false;
                continue;
            }
            switch (c)
            {
                case '"': inStr = true; sb.Append(c); break;
                case '{' or '[':
                    sb.Append(c);
                    var close = c == '{' ? '}' : ']';
                    if (i + 1 < compact.Length && compact[i + 1] == close) { sb.Append(close); i++; }
                    else { depth++; sb.Append('\n').Append(' ', depth * 2); }
                    break;
                case '}' or ']': depth--; sb.Append('\n').Append(' ', depth * 2).Append(c); break;
                case ',': sb.Append(",\n").Append(' ', depth * 2); break;
                case ':': sb.Append(": "); break;
                default: sb.Append(c); break;
            }
        }
        return sb.ToString();
    }

    /// <summary>Go <c>json.Marshal</c> of a JSON-shaped value: object keys sorted by code point, no whitespace, and (with
    /// <paramref name="escapeHtml"/>) &lt; &gt; &amp; written as \u003c \u003e \u0026 as Go does by default.</summary>
    internal static string Marshal(object? v, bool escapeHtml = true)
    {
        var sb = new StringBuilder();
        Write(sb, v, escapeHtml);
        return sb.ToString();
    }

    private static void Write(StringBuilder sb, object? v, bool html)
    {
        switch (v)
        {
            case null: sb.Append("null"); break;
            case string s: WriteString(sb, s, html); break;
            case bool b: sb.Append(b ? "true" : "false"); break;
            case int or long or short or byte or sbyte or ushort or uint or ulong:
                sb.Append(Convert.ToString(v, CultureInfo.InvariantCulture)); break;
            case double d: sb.Append(Number(d)); break;
            case float f: sb.Append(Number(f)); break;
            case decimal m: sb.Append(m.ToString(CultureInfo.InvariantCulture)); break;
            case JsonElement je: WriteElement(sb, je, html); break;
            case IDictionary<string, object?> map:
                sb.Append('{');
                var first = true;
                foreach (var k in map.Keys.OrderBy(k => k, CodePointComparer.Instance))
                {
                    if (!first) sb.Append(',');
                    first = false;
                    WriteString(sb, k, html);
                    sb.Append(':');
                    Write(sb, map[k], html);
                }
                sb.Append('}');
                break;
            case System.Collections.IEnumerable list:
                sb.Append('[');
                var firstL = true;
                foreach (var x in list)
                {
                    if (!firstL) sb.Append(',');
                    firstL = false;
                    Write(sb, x, html);
                }
                sb.Append(']');
                break;
            default: WriteString(sb, v.ToString() ?? "", html); break;
        }
    }

    private static void WriteElement(StringBuilder sb, JsonElement e, bool html)
    {
        switch (e.ValueKind)
        {
            case JsonValueKind.Object:
                var d = new Dictionary<string, object?>();
                foreach (var p in e.EnumerateObject()) d[p.Name] = p.Value;
                Write(sb, d, html);
                break;
            case JsonValueKind.Array:
                Write(sb, e.EnumerateArray().Select(x => (object?)x).ToList(), html);
                break;
            case JsonValueKind.String: WriteString(sb, e.GetString() ?? "", html); break;
            case JsonValueKind.Number: sb.Append(Number(e.GetDouble())); break;
            case JsonValueKind.True: sb.Append("true"); break;
            case JsonValueKind.False: sb.Append("false"); break;
            default: sb.Append("null"); break;
        }
    }

    /// <summary>Go float64 formatting: shortest round-trip digits, no exponent between 1e-6 and 1e21.</summary>
    internal static string Number(double d)
    {
        if (d == Math.Floor(d) && Math.Abs(d) < 1e21) return d == 0 ? "0" : ((BigInteger)d).ToString(CultureInfo.InvariantCulture);
        var r = d.ToString("R", CultureInfo.InvariantCulture);
        if (r.Contains('E'))
        {
            var abs = Math.Abs(d);
            if (abs >= 1e-6 && abs < 1e21) return ((decimal)d).ToString(CultureInfo.InvariantCulture);
            var i = r.IndexOf('E');
            var mant = r[..i];
            var ex = int.Parse(r[(i + 1)..], CultureInfo.InvariantCulture);
            return mant + "e" + (ex < 0 ? "-" : "+") + Math.Abs(ex).ToString("00", CultureInfo.InvariantCulture);
        }
        return r;
    }

    internal static void WriteString(StringBuilder sb, string s, bool html)
    {
        sb.Append('"');
        foreach (var c in s)
        {
            switch (c)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                case '\b': sb.Append("\\b"); break;
                case '\f': sb.Append("\\f"); break;
                case '<' or '>' or '&' when html:
                case '\u2028' or '\u2029':
                    sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture)); break;
                default:
                    if (c < 0x20) sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                    else sb.Append(c);
                    break;
            }
        }
        sb.Append('"');
    }
}

using System.Collections;

namespace Toolnexus.Harness;

/// <summary>Reports one batched prune: the call ids whose results were actually replaced by stubs this turn.</summary>
public sealed record PruneEvent(int Turn, IReadOnlyList<string> Stubbed);

/// <summary>
/// The shared state of the history tool and its prune hook: the call ids the model asked to drop, queued until the
/// next batch boundary, and the ids already stubbed (re-applied every turn so the prompt prefix stays stable).
/// Exported as a building block for hosts that compose their own harness.
/// </summary>
public sealed class History
{
    private readonly object _mu = new();
    private readonly int _every;
    private readonly Action<PruneEvent>? _onPrune;
    private readonly List<string> _pending = new();
    private bool _pruneAll;
    private readonly HashSet<string> _applied = new(StringComparer.Ordinal);
    private int _turn;
    private int _lastApply;

    /// <param name="every">The batch size: queued drops are applied at most once per that many model calls (counted from the first call); at most 1 applies on the next call.</param>
    /// <param name="onPrune">Told which ids were actually stubbed when a batch applies; may be null.</param>
    public History(int every, Action<PruneEvent>? onPrune = null)
    {
        _every = every < 1 ? 1 : every;
        _onPrune = onPrune;
    }

    /// <summary>The stub that replaces a dropped tool result.</summary>
    public static string StubText(string id) => "[pruned by model: call " + id + "]";

    /// <summary>The model-facing history tool. <c>{"drop":["call_1",...]}</c> queues those tool results to be replaced by
    /// stubs; the deprecated <c>{"prune":true}</c> queues every tool result outside the last two messages. The result's
    /// <c>Metadata["history"]</c> carries the queued ids so a host's AfterTool hook (which also sees the call's own
    /// id) can audit what the model dropped.</summary>
    public ITool Tool() => new CustomTool("history",
        "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
        new Dictionary<string, object?>
        {
            ["type"] = "object",
            ["properties"] = new Dictionary<string, object?>
            {
                ["drop"] = new Dictionary<string, object?> { ["type"] = "array", ["items"] = Shared.Typ("string"), ["description"] = "tool call ids whose results to stub" },
                ["prune"] = new Dictionary<string, object?> { ["type"] = "boolean", ["description"] = "deprecated: stub every tool result except the last two messages" },
            },
        }, null,
        (a, _) =>
        {
            var ids = new List<string>();
            if (a.TryGetValue("drop", out var raw) && raw is IEnumerable en && raw is not string)
                foreach (var v in en)
                {
                    var s = Shared.Str(v).Trim();
                    if (s.Length > 0) ids.Add(s);
                }
            var prune = a.TryGetValue("prune", out var pv) && Shared.IsTrue(pv);
            if (ids.Count == 0 && !prune)
                return Task.FromResult(ToolResult.Error("nothing to drop: pass drop=[call ids]"));
            lock (_mu)
            {
                _pending.AddRange(ids);
                if (prune) _pruneAll = true;
            }
            return Task.FromResult(ToolResult.Ok($"ok: {ids.Count} tool result(s) queued to be stubbed",
                new Dictionary<string, object?> { ["history"] = new Dictionary<string, object?> { ["drop"] = ids.Count == 0 ? null : ids, ["pruneAll"] = prune } }));
        });

    /// <summary>The prune hook: it rewrites the outgoing messages so applied ids carry stubs. Queued ids are applied only
    /// when at least <c>every</c> model calls have passed since the last batch, so the prefix changes rarely. Stubbing
    /// never removes a message, so no tool result is orphaned.</summary>
    public LlmClient.Hooks Hook() => new()
    {
        BeforeLLM = ev =>
        {
            lock (_mu)
            {
                _turn++;
                var stubbed = new List<string>();
                if ((_pending.Count > 0 || _pruneAll) && _turn - _lastApply >= _every)
                {
                    var present = ToolResultIds(ev.Messages);
                    var want = new HashSet<string>(_pending, StringComparer.Ordinal);
                    if (_pruneAll)
                        foreach (var id in ToolResultIds(ev.Messages.Take(Math.Max(0, ev.Messages.Count - 2)).ToList())) want.Add(id);
                    foreach (var id in present)
                        if (want.Contains(id) && _applied.Add(id)) stubbed.Add(id);
                    _pending.Clear();
                    _pruneAll = false;
                    _lastApply = _turn;
                    stubbed.Sort(StringComparer.Ordinal);
                }
                if (_applied.Count == 0) return null;
                var (outp, n) = StubMessages(ev.Messages, _applied);
                if (_onPrune != null && stubbed.Count > 0) _onPrune(new PruneEvent(_turn, stubbed));
                return n == 0 ? null : new LlmClient.LLMOverride(Messages: outp);
            }
        },
    };

    private static IEnumerable<IDictionary<string, object?>> Blocks(object? content)
    {
        if (content is string || content is not IEnumerable en) yield break;
        foreach (var x in en)
            if (x is IDictionary<string, object?> b) yield return b;
    }

    /// <summary>The call ids of tool results in transcript order, for both the OpenAI (role "tool") and Anthropic
    /// (tool_result blocks) transcript shapes.</summary>
    private static List<string> ToolResultIds(IReadOnlyList<object?> msgs)
    {
        var ids = new List<string>();
        foreach (var m in msgs)
        {
            if (m is not IDictionary<string, object?> mm) continue;
            if (mm.TryGetValue("role", out var role) && Equals(role, "tool"))
            {
                if (mm.TryGetValue("tool_call_id", out var id) && id is string s && s.Length > 0) ids.Add(s);
                continue;
            }
            foreach (var b in Blocks(Shared.Get(mm, "content")))
                if (Equals(Shared.Get(b, "type"), "tool_result") && Shared.Get(b, "tool_use_id") is string bid && bid.Length > 0) ids.Add(bid);
        }
        return ids;
    }

    /// <summary>A copy of the messages with the given ids' results replaced by stubs, and how many it replaced. The input is not mutated.</summary>
    private static (List<object?> Out, int N) StubMessages(IReadOnlyList<object?> msgs, HashSet<string> ids)
    {
        var outp = new List<object?>(msgs.Count);
        var n = 0;
        foreach (var m in msgs)
        {
            outp.Add(m);
            if (m is not IDictionary<string, object?> mm) continue;
            var idx = outp.Count - 1;
            if (mm.TryGetValue("role", out var role) && Equals(role, "tool"))
            {
                if (mm.TryGetValue("tool_call_id", out var id) && id is string s && ids.Contains(s))
                {
                    outp[idx] = new Dictionary<string, object?>(mm) { ["content"] = StubText(s) };
                    n++;
                }
                continue;
            }
            if (Shared.Get(mm, "content") is string || Shared.Get(mm, "content") is not IEnumerable en) continue;
            var nb = new List<object?>();
            var changed = false;
            foreach (var x in en)
            {
                if (x is IDictionary<string, object?> b && Equals(Shared.Get(b, "type"), "tool_result")
                    && Shared.Get(b, "tool_use_id") is string bid && ids.Contains(bid))
                {
                    nb.Add(new Dictionary<string, object?>(b) { ["content"] = StubText(bid) });
                    changed = true;
                    n++;
                    continue;
                }
                nb.Add(x);
            }
            if (changed) outp[idx] = new Dictionary<string, object?>(mm) { ["content"] = nb };
        }
        return (outp, n);
    }
}

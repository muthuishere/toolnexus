"""SPEC 8E long autonomous runs (issue #261, items 2-5): verify-and-retry, resumable
turn-atomic history, cache-hit share. Hermetic: a scripted http_transport drives every turn.
Mirrors golang/long_runs_test.go."""
from __future__ import annotations

import asyncio
import copy
import io
import json

import pytest

from toolnexus import RunCancelled, create_client, create_toolkit, define_tool
from toolnexus.agents import compactor


def _openai_json(text, usage=None, calls=None):
    msg = {"role": "assistant", "content": text}
    if calls:
        msg = {"role": "assistant", "content": None, "tool_calls": calls}
    return {"choices": [{"message": msg, "finish_reason": "stop"}], "usage": usage or {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}}


def _anthropic_json(text, usage=None, calls=None):
    content = [{"type": "text", "text": text}] if text else []
    stop = "end_turn"
    for c in calls or []:
        content.append({"type": "tool_use", "id": c["id"], "name": c["name"], "input": c["args"]})
        stop = "tool_use"
    return {"content": content, "stop_reason": stop, "usage": usage or {"input_tokens": 5, "output_tokens": 1}}


def _sse(style, text):
    t = json.dumps(text)
    if style == "anthropic":
        return (
            'data: {"type":"message_start","message":{"usage":{"input_tokens":5,"output_tokens":0}}}\n\n'
            'data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}\n\n'
            f'data: {{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":{t}}}}}\n\n'
            'data: {"type":"content_block_stop","index":0}\n\n'
            'data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}\n\n'
            'data: {"type":"message_stop"}\n\n'
        ).encode()
    return (
        f'data: {{"choices":[{{"delta":{{"content":{t}}}}}]}}\n\n'
        'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'
    ).encode()


class _T:
    """Scripted model: each request answers the next script entry (the last repeats).
    An entry is a text, or ("calls", [(id, name, args)]) for tool calls."""

    def __init__(self, style, script, usage=None):
        self.style, self.script, self.usage, self.payloads = style, script, usage, []

    def _next(self, payload):
        self.payloads.append(copy.deepcopy(payload))
        return self.script[min(len(self.payloads) - 1, len(self.script) - 1)]

    def post(self, url, headers, payload, timeout):
        s = self._next(payload)
        text, calls = (None, [{"id": i, "name": n, "args": a} for i, n, a in s[1]]) if isinstance(s, tuple) else (s, None)
        if self.style == "anthropic":
            return _anthropic_json(text, self.usage, calls)
        oc = [{"id": c["id"], "type": "function", "function": {"name": c["name"], "arguments": json.dumps(c["args"])}} for c in calls] if calls else None
        return _openai_json(text, self.usage, oc)

    def open(self, url, headers, payload, timeout):  # noqa: A003
        s = self._next(payload)
        assert isinstance(s, str), "streaming script entries are plain text"
        return io.BytesIO(_sse(self.style, s))


def _client(t, **kw):
    return create_client(base_url="http://mock.invalid/v1", style=t.style, model="m", api_key="YOUR_KEY_HERE", http_transport=t, **kw)


async def _go(client, mode, prompt="go", toolkit=None, **kw):
    if mode == "run":
        return await client.run(prompt, toolkit, **kw)
    result = None
    async for ev in client.stream(prompt, toolkit, **kw):
        if ev["type"] == "done":
            result = ev["result"]
    return result


def _user_texts(payload):
    return [m["content"] for m in payload["messages"] if m["role"] == "user" and isinstance(m["content"], str)]


COMBOS = pytest.mark.parametrize("style,mode", [("openai", "run"), ("openai", "stream"), ("anthropic", "run"), ("anthropic", "stream")])


@COMBOS
async def test_verify_fails_then_passes(style, mode):
    t = _T(style, ["draft", "fixed"])
    seen = []

    def verify(ctx):
        seen.append((ctx["text"], ctx["turn"]))
        return {"ok": ctx["text"] == "fixed", "output": "tests red"}

    r = await _go(_client(t, verify=verify), mode)
    assert r.status == "done" and r.limit is None and r.text == "fixed"
    assert r.verify == {"passed": True, "retries": 1, "output": "tests red"}
    assert seen == [("draft", 0), ("fixed", 1)]
    assert "tests red" in _user_texts(t.payloads[1])
    assert r.resumable is False


@COMBOS
async def test_verify_exhausted_is_incomplete(style, mode):
    t = _T(style, ["nope"])
    r = await _go(_client(t, verify=lambda ctx: {"ok": False, "output": "still red"}, max_verify_retries=2, max_turns=10), mode)
    assert r.status == "incomplete" and r.limit == "verify" and r.resumable is True
    assert r.verify == {"passed": False, "retries": 2, "output": "still red"}
    assert len(t.payloads) == 3


@COMBOS
async def test_verify_runs_on_last_allowed_turn(style, mode):
    t = _T(style, ["only"])
    calls = []

    def verify(ctx):
        calls.append(ctx["turn"])
        return {"ok": False, "output": "red"}

    r = await _go(_client(t, verify=verify, max_turns=1), mode)
    assert calls == [0] and len(t.payloads) == 1
    assert r.status == "incomplete" and r.limit == "verify" and r.verify["retries"] == 0 and r.verify["passed"] is False
    # and a pass on the last allowed turn is a plain done
    t2 = _T(style, ["only"])
    r2 = await _go(_client(t2, verify=lambda c: {"ok": True, "output": ""}, max_turns=1), mode)
    assert r2.status == "done" and r2.verify["passed"] is True


async def test_verify_async_and_throwing():
    t = _T("openai", ["a", "b"])

    async def verify(ctx):
        if ctx["text"] == "a":
            raise RuntimeError("boom")
        return {"ok": True, "output": ""}

    r = await _client(t, verify=verify).run("go")
    assert r.status == "done" and r.text == "b" and r.verify["retries"] == 1
    assert "boom" in _user_texts(t.payloads[1])


@COMBOS
async def test_absent_options_are_byte_identical(style, mode):
    plain, always = _T(style, ["hello"]), _T(style, ["hello"])
    r0 = await _go(_client(plain), mode)
    r1 = await _go(_client(always, verify=lambda c: {"ok": True, "output": ""}), mode)
    assert plain.payloads == always.payloads
    assert r0.messages == r1.messages and r0.text == r1.text and r0.status == r1.status == "done"
    assert r0.verify is None and r0.conversation_id == "" and r0.resumable is False


@COMBOS
async def test_resume_after_max_turns_with_same_id(style, mode):
    tool = define_tool(lambda: "ok", name="work", description="w", input_schema={"type": "object", "properties": {}})
    tk = await create_toolkit(builtins=False, extra_tools=[tool])
    try:
        # streaming transport entries must be plain text, so tool turns use the non-stream path
        t = _T(style, [("calls", [("c1", "work", {})]), ("calls", [("c2", "work", {})]), "finished"])
        client = _client(t, max_turns=2)
        r1 = await client.ask("start", tk, id="conv")
        assert r1.status == "incomplete" and r1.limit == "maxTurns" and r1.resumable and r1.conversation_id == "conv"
        stored = await client.store.get("conv")
        assert stored == r1.messages
        r2 = await client.ask("continue", tk, id="conv")
        assert r2.status == "done" and r2.text == "finished" and r2.conversation_id == "conv" and not r2.resumable
        assert any("start" == m for m in _user_texts(t.payloads[2]))  # the new run saw the first run's history
    finally:
        await tk.close()


async def test_resume_after_verify_limit_streaming():
    t = _T("openai", ["bad", "bad", "good"])
    client = _client(t, verify=lambda c: {"ok": c["text"] == "good", "output": "red"}, max_verify_retries=0)
    r1 = None
    async for ev in client.stream("go", id="v"):
        if ev["type"] == "done":
            r1 = ev["result"]
    assert r1.limit == "verify" and r1.resumable and r1.conversation_id == "v"
    t.script = ["good"]
    t.payloads.clear()
    r2 = await client.ask("again", id="v")
    assert r2.status == "done" and r2.text == "good" and "go" in _user_texts(t.payloads[0])


def _assert_turn_atomic(messages, style):
    """No assistant tool call without ALL its results."""
    calls, answered = set(), set()
    for m in messages:
        if style == "anthropic":
            if isinstance(m.get("content"), list):
                for b in m["content"]:
                    if b.get("type") == "tool_use":
                        calls.add(b["id"])
                    if b.get("type") == "tool_result":
                        answered.add(b["tool_use_id"])
        else:
            for c in m.get("tool_calls") or []:
                calls.add(c["id"])
            if m.get("role") == "tool":
                answered.add(m["tool_call_id"])
    assert calls == answered, f"orphaned tool calls: {calls - answered}"


@pytest.mark.parametrize("style", ["openai", "anthropic"])
async def test_store_is_turn_atomic_when_cancelled_mid_turn(style):
    started = asyncio.Event()

    async def slow(args=None, ctx=None):
        started.set()
        await asyncio.sleep(30)

    fast = define_tool(lambda: "fast", name="fast", description="f", input_schema={"type": "object", "properties": {}})
    slow_t = define_tool(slow, name="slow", description="s", input_schema={"type": "object", "properties": {}})
    tk = await create_toolkit(builtins=False, extra_tools=[fast, slow_t])
    try:
        t = _T(style, [("calls", [("a", "fast", {}), ("b", "slow", {})]), "unused"])
        client = _client(t)
        task = asyncio.create_task(client.ask("go", tk, id="x"))
        await asyncio.wait_for(started.wait(), 5)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        stored = await client.store.get("x")
        assert stored and any(m.get("role") == "user" for m in stored), "the interrupted prompt is kept"
        _assert_turn_atomic(stored, style)
    finally:
        await tk.close()


async def test_store_is_turn_atomic_when_the_llm_fails_mid_run():
    tool = define_tool(lambda: "ok", name="work", description="w", input_schema={"type": "object", "properties": {}})
    tk = await create_toolkit(builtins=False, extra_tools=[tool])

    class Boom(_T):
        def post(self, url, headers, payload, timeout):
            if len(self.payloads) >= 1:
                self.payloads.append(payload)
                raise ValueError("model down")
            return super().post(url, headers, payload, timeout)

    try:
        t = Boom("openai", [("calls", [("c1", "work", {})])])
        client = _client(t, retries=0)
        with pytest.raises(ValueError):
            await client.ask("go", tk, id="y")
        _assert_turn_atomic(await client.store.get("y"), "openai")
    finally:
        await tk.close()


async def _llm_event(style, usage):
    events = []
    t = _T(style, ["hi"], usage=usage)
    await _client(t, on_metric=events.append).run("x")
    return next(e for e in events if e["event"] == "llm")


async def test_cache_hit_share_anthropic_openai_and_zero():
    ev = await _llm_event("anthropic", {"input_tokens": 10, "output_tokens": 3, "cache_read_input_tokens": 700, "cache_creation_input_tokens": 40})
    assert ev["cache_hit_share"] == pytest.approx(700 / 750)
    ev = await _llm_event("openai", {"prompt_tokens": 800, "completion_tokens": 3, "total_tokens": 803, "prompt_tokens_details": {"cached_tokens": 640}})
    assert ev["cache_hit_share"] == pytest.approx(0.8)
    ev = await _llm_event("openai", {"prompt_tokens": 800, "completion_tokens": 3, "total_tokens": 803})
    assert ev["cache_hit_share"] == 0


async def test_cache_hit_share_streaming_openai():
    events = []

    class S(_T):
        def open(self, url, headers, payload, timeout):  # noqa: A003
            self.payloads.append(payload)
            body = (
                'data: {"choices":[{"delta":{"content":"hi"}}]}\n\n'
                'data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,"completion_tokens":1,"total_tokens":101,"prompt_tokens_details":{"cached_tokens":50}}}\n\n'
                "data: [DONE]\n\n"
            )
            return io.BytesIO(body.encode())

    await _go(_client(S("openai", ["x"]), on_metric=events.append), "stream")
    ev = next(e for e in events if e["event"] == "llm")
    assert ev["cache_hit_share"] == pytest.approx(0.5)


async def test_compaction_keeps_system_and_tools_prefix_byte_identical():
    pad = define_tool(lambda: "x " * 600, name="pad", description="pads", input_schema={"type": "object", "properties": {}})
    tk = await create_toolkit(builtins=False, extra_tools=[pad])

    async def summarize(msgs):
        return "short summary"

    try:
        script = [("calls", [(f"c{i}", "pad", {})]) for i in range(6)] + ["final"]
        t = _T("openai", script)
        client = _client(
            t,
            max_turns=20,
            system_prompt="You are Ava. SOUL.",
            hooks={"before_llm": compactor(max_tokens=600, keep_tail=250, summarize=summarize)},
        )
        r = await client.run("start", tk)
        assert r.status == "done"
        assert any(str(m.get("content") or "").startswith("[Summary") for m in t.payloads[-1]["messages"]), "compaction fired"
        first = t.payloads[0]
        for p in t.payloads:
            assert p["messages"][0] == first["messages"][0]
            assert json.dumps(p["tools"], sort_keys=False) == json.dumps(first["tools"], sort_keys=False)
        # only whole turns are compacted: no orphaned tool message in any request
        for p in t.payloads:
            _assert_turn_atomic([m for m in p["messages"]], "openai")
    finally:
        await tk.close()

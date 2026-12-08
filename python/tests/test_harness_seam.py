"""The harness seam (SPEC 8D.1): chain_hooks, registry, client wiring, no-harness identity.
Ports golang/harness_seam_test.go."""
from __future__ import annotations

import asyncio

import pytest

from toolnexus import (
    HARNESS_API,
    ClientOverrides,
    HarnessAPIError,
    Tool,
    UnknownHarnessError,
    chain_hooks,
    create_client,
    create_in_process_client,
    create_toolkit,
    harnesses,
    lookup_harness,
    register_harness,
    unregister_harness,
)


class FakeHarness:
    def __init__(self, hooks=None, over=None, prompt=None, tools=None):
        self._hooks, self._over, self._prompt, self._tools = hooks, over, prompt, tools
        self.closed = 0
        self.tool_calls = 0

    def tools(self, base):
        self.tool_calls += 1
        return self._tools(base) if self._tools else base

    def prompt(self, base):
        return self._prompt(base) if self._prompt else base

    def hooks(self):
        return self._hooks

    def client_overrides(self):
        return self._over

    def close(self):
        self.closed += 1


@pytest.fixture(autouse=True)
def clean_registry():
    before = {h.name for h in harnesses()}
    yield
    for h in harnesses():
        if h.name not in before:
            unregister_harness(h.name)


def mk(order, n):
    def before_llm(ev):
        order.append(n + ".before_llm")
        return {"messages": [*ev["messages"], n]}

    async def before_tool(ev):
        order.append(n + ".before_tool")

    def after_tool(ev):
        order.append(n + ".after_tool")

    def after_llm(ev):
        order.append(n + ".after_llm")

    return {"before_llm": before_llm, "before_tool": before_tool, "after_tool": after_tool, "after_llm": after_llm,
            "after_round": lambda ev: {"inject": [n]}}


async def test_chain_hooks_runs_in_order_host_first():
    order = []
    h = chain_hooks(mk(order, "host"), None, mk(order, "harness"))
    ov = await h["before_llm"]({"messages": ["m"], "tools": [], "model": "x", "turn": 0})
    assert ov["messages"] == ["m", "host", "harness"], "the second hook sees the first's rewrite"
    await h["before_tool"]({"name": "t", "args": {}})
    await h["after_tool"]({"name": "t"})
    await h["after_llm"]({"response": {}})
    inj = await h["after_round"]({"turn": 0})
    assert order == ["host.before_llm", "harness.before_llm", "host.before_tool", "harness.before_tool",
                     "host.after_tool", "harness.after_tool", "host.after_llm", "harness.after_llm"]
    assert inj == {"inject": ["host", "harness"]}


async def test_chain_hooks_deny_short_circuits_and_nil_cases():
    assert chain_hooks() is None and chain_hooks(None, None) is None
    only = {}
    assert chain_hooks(None, only) is only, "a single set passes through unchanged"

    class Attr:  # attribute-style hook sets work too
        def before_tool(self, ev):
            return {"result": "denied"}

    ran = []
    h = chain_hooks(Attr(), {"before_tool": lambda ev: ran.append(1)})
    assert (await h["before_tool"]({"name": "t"})) == {"result": "denied"} and not ran
    boom = RuntimeError("boom")

    def bad(ev):
        raise boom

    h = chain_hooks({"after_llm": bad}, {"after_llm": lambda ev: ran.append(2)})
    with pytest.raises(RuntimeError):
        await h["after_llm"]({})
    assert not ran, "an error aborts the chain"


async def test_chain_hooks_args_rewrite_and_event_not_mutated():
    seen = []
    h = chain_hooks({"before_tool": lambda ev: {"args": {"a": 2}}},
                    {"before_tool": lambda ev: seen.append(ev["args"])})
    ev = {"name": "t", "args": {"a": 1}}
    ov = await h["before_tool"](ev)
    assert seen == [{"a": 2}] and ov == {"args": {"a": 2}} and ev["args"] == {"a": 1}


def test_registry_unknown_api_and_listing():
    with pytest.raises(UnknownHarnessError, match="nope"):
        lookup_harness("nope")
    with pytest.raises(UnknownHarnessError, match="nope"):
        create_client(base_url="http://x.invalid", style="openai", model="m", api_key="YOUR_KEY_HERE", harness_name="nope")
    with pytest.raises(HarnessAPIError):
        register_harness("future", HARNESS_API + 1, lambda cfg: FakeHarness())
    assert "future" not in {h.name for h in harnesses()}
    register_harness("zeta", HARNESS_API, lambda cfg: FakeHarness())
    register_harness("alpha", HARNESS_API, lambda cfg: FakeHarness())
    names = [h.name for h in harnesses()]
    assert names == sorted(names) and {"alpha", "zeta"} <= set(names)
    assert all(h.api == HARNESS_API for h in harnesses())
    c = create_client(base_url="http://x.invalid", style="openai", model="m", api_key="YOUR_KEY_HERE", harness_name="alpha")
    assert len(c.harnesses) == 1


def test_builtin_styles_register_on_first_lookup():
    h = lookup_harness("freehand", None)
    assert any(i.name == "freehand" and i.api == HARNESS_API for i in harnesses())
    h.close()
    with pytest.raises(TypeError):
        lookup_harness("freehand", 42)


def test_overrides_host_budgets_win():
    seen = []
    h = FakeHarness(over=ClientOverrides(disable_compaction=True, disable_stop_recovery=True, max_turns=7,
                                         on_metric=lambda ev: seen.append("harness")))
    c = create_in_process_client(model="m", generate=lambda r: {"content": "x"}, max_turns=3, stop_recovery=True,
                                 compact_on_overflow=lambda ev: None, on_metric=lambda ev: seen.append("host")).with_harness(h)
    assert c.max_turns == 3, "a host max_turns must win"
    assert c.compact_on_overflow is None and c.stop_recovery is False
    c.on_metric({})
    assert seen == ["host", "harness"], "metrics chain host first"
    unset = create_in_process_client(model="m", generate=lambda r: {"content": "x"}).with_harness(h)
    assert unset.max_turns == 7, "the suggested cap applies when the host set none"
    assert create_in_process_client(model="m", generate=lambda r: {"content": "x"}).max_turns == 10


async def test_prompt_layering_close_and_receiver_untouched():
    h = FakeHarness(prompt=lambda b: b + "+H")
    c = create_in_process_client(model="m", generate=lambda r: {"content": "x"}, system_prompt="HOST", harness=h)
    assert c.system_prompt == "HOST+H"
    g = FakeHarness(prompt=lambda b: b + "+G")
    d = c.with_harness(g)
    assert d.system_prompt == "HOST+H+G" and len(d.harnesses) == 2 and len(c.harnesses) == 1
    assert c.system_prompt == "HOST+H", "layering must not touch the receiver"
    await d.close()
    await d.close()
    assert h.closed == 2 and g.closed == 2, "close reaches every layered harness (idempotent harnesses make it idempotent)"
    assert c.with_harness(None) is c


async def test_close_runs_all_then_raises_first_failure():
    class Bad(FakeHarness):
        def close(self):
            super().close()
            raise RuntimeError("bad close")

    a, b = Bad(), FakeHarness()
    c = create_in_process_client(model="m", generate=lambda r: {"content": "x"}, harness=a).with_harness(b)
    with pytest.raises(RuntimeError, match="bad close"):
        await c.close()
    assert a.closed == 1 and b.closed == 1


async def test_map_tools_does_not_mutate_base():
    tk = await create_toolkit(builtins=False)
    mk_tool = lambda n: Tool(name=n, description=n, input_schema={"type": "object"}, source="custom", execute=None)  # noqa: E731
    tk.register(mk_tool("a"), mk_tool("b"))
    m = tk.map_tools(lambda t: None if t.name == "a" else t)
    assert [t.name for t in tk.tools()] == ["a", "b"] and [t.name for t in m.tools()] == ["b"]
    from toolnexus import map_tools

    assert map_tools(None, lambda t: t).tools() == [], "a None base maps to an empty toolkit"


async def test_no_harness_is_byte_identical():
    bodies = []

    def gen(req):
        bodies.append(req["body"])
        return {"content": "ok"}

    hooks = {"before_llm": lambda ev: None}
    tk = await create_toolkit(builtins=False)
    tk.register(Tool(name="t", description="d", input_schema={"type": "object", "properties": {}}, source="custom", execute=None))
    a = create_in_process_client(model="m", generate=gen, system_prompt="HOST", hooks=hooks)
    b = create_in_process_client(model="m", generate=gen, system_prompt="HOST", hooks=hooks, harness=None)
    assert a.hooks is hooks and b.hooks is hooks and b.system_prompt == "HOST" and b.harnesses == []
    assert b._harness_tools(tk) is tk, "no harness => the very same toolkit object"
    await a.run("hi", tk)
    await b.run("hi", tk)
    assert bodies[0] == bodies[1]


async def test_tools_projected_exactly_once_per_public_entry():
    tk = await create_toolkit(builtins=False)

    def marked(base):
        from toolnexus import map_tools

        out = map_tools(base, lambda t: t)
        out.register(Tool(name="extra", description="d", input_schema={"type": "object"}, source="custom", execute=None))
        return out

    seen = []

    def gen(req):
        seen.append([t["function"]["name"] for t in req.get("tools") or []])
        return {"content": "ok"}

    def gen_stream(req, emit):
        seen.append([t["function"]["name"] for t in req.get("tools") or []])
        emit({"type": "text", "delta": "ok"})
        return {"content": "ok"}

    h = FakeHarness(tools=marked)
    c = create_in_process_client(model="m", generate=gen, generate_stream=gen_stream, harness=h)
    await c.run("x", tk)
    assert h.tool_calls == 1 and seen[-1] == ["extra"]
    await c.ask("x", tk)
    assert h.tool_calls == 2
    await c.ask("x", tk, id="conv-1")
    assert h.tool_calls == 3 and seen[-1] == ["extra"]
    await c.ask("x", tk, on_text=lambda d: None)
    assert h.tool_calls == 4
    async for _ in c.stream("x", tk):
        pass
    assert h.tool_calls == 5 and seen[-1] == ["extra"]
    # a toolkit-less run still projects the harness's tools (kit property: tools(None) works)
    await c.run("x")
    assert h.tool_calls == 6

"""codemode as a harness adapter over a code runtime (SPEC 8D.1, protocol v1).
Ports golang/harness/codemode/codemode_test.go. Hermetic: local node/bun, scripted models."""
from __future__ import annotations

import asyncio
import shutil
import time

import pytest

import toolnexus.coderuntime as cr
import toolnexus.harness.codemode as cm
from toolnexus import (
    HARNESS_API,
    Tool,
    ToolContext,
    ToolHints,
    ToolResult,
    create_client,
    create_in_process_client,
    create_toolkit,
    lookup_harness,
)
from toolnexus.coderuntime import ledger
from toolnexus.harness.codemode import Codemode, CodemodeOptions
from toolnexus.harnesstest import run_kit

needs_node = pytest.mark.skipif(shutil.which("node") is None, reason="node not installed")


@pytest.fixture(autouse=True)
def isolated(tmp_path, monkeypatch):
    monkeypatch.setenv("TOOLNEXUS_STATE_DIR", str(tmp_path / "default-state"))
    cm._adapter_warned = False


async def host_toolkit():
    async def read(a, ctx=None):
        return ToolResult(output="content:" + str(a.get("path")), is_error=False)

    async def echo(a, ctx=None):
        return ToolResult(output="echoed", is_error=False)

    async def boom(a, ctx=None):
        return ToolResult(output="it broke", is_error=True)

    tk = await create_toolkit(builtins=False)
    tk.register(
        Tool(name="read", description="read a file\nsecond line", source="custom", execute=read, hints=ToolHints(read_only=True),
             input_schema={"type": "object", "required": ["path"], "properties": {"path": {"type": "string"}, "limit": {"type": "number"}}}),
        Tool(name="host_echo", description="echo", input_schema={"type": "object"}, source="custom", execute=echo),
        Tool(name="boom", description="fails", input_schema={"type": "object"}, source="custom", execute=boom),
    )
    return tk


async def new_adapter(tmp_path, **kw):
    kw.setdefault("runtime", "node")
    kw.setdefault("acknowledge_trusted", True)
    a = Codemode(CodemodeOptions(state_dir=str(tmp_path / "state"), **kw))
    return a, a.tools(await host_toolkit())


async def repl(tk, call_id, code, cancel=None, **extra):
    return await tk.get("REPL").execute({"code": code, **extra}, ToolContext(call_id=call_id, signal=cancel))


@needs_node
async def test_harness_kit(tmp_path):
    await run_kit(lambda: Codemode(CodemodeOptions(runtime="node", state_dir=str(tmp_path / "s"), acknowledge_trusted=True)),
                  cancel_tool="REPL", cancel_args={"code": "await new Promise(() => {})"})


@needs_node
async def test_model_sees_only_repl_and_poll(tmp_path):
    a, tk = await new_adapter(tmp_path)
    try:
        assert [t.name for t in tk.tools()] == ["REPL", "Poll"]
        d = tk.get("REPL").description
        assert "ops.read({path, limit?}) - read a file" in d and "second line" not in d
    finally:
        await a.close()


@needs_node
async def test_prompt_lists_ops_and_appends(tmp_path):
    a = Codemode(CodemodeOptions(runtime="node", state_dir=str(tmp_path), acknowledge_trusted=True, tools=await host_toolkit()))
    try:
        p = a.prompt("HOST")
        assert p.startswith("HOST\n\n") and "ops.read({path, limit?})" in p and "ops.host_echo(" in p
        assert a.prompt("") and a.hooks() is None and a.client_overrides() is not None
    finally:
        await a.close()


@needs_node
async def test_scope_persists_and_ops_work(tmp_path):
    a, tk = await new_adapter(tmp_path)
    try:
        r = await repl(tk, "c1", "const a = await ops.read({path:'/x'})\nprint('got', a)")
        assert r.output == "got content:/x" and not r.is_error
        assert (await repl(tk, "c2", "a.toUpperCase()")).output == "CONTENT:/X"
        r = await repl(tk, "c3", "try { await ops.boom({}) } catch (e) { print('caught', e.message) }")
        assert r.output == "caught it broke", "a tool error surfaces as a catchable exception"
        r = await repl(tk, "c4", "await ops.raed({path:'x'})")
        assert r.is_error and "check failed" in r.output and "did you mean read" in r.output
        r = await repl(tk, "c5", "throw new Error('nope')")
        assert r.output == "error: nope" and r.is_error
        r = await repl(tk, "c6", "({b: 2, a: [1, '<x>']})")
        assert r.output == '{"a":[1,"\\u003cx\\u003e"],"b":2}', "non-string values print as compact sorted JSON"
    finally:
        await a.close()


@needs_node
async def test_detach_and_poll(tmp_path):
    a, tk = await new_adapter(tmp_path)
    try:
        r = await repl(tk, "c1", "await new Promise(r => setTimeout(r, 300))\nprint('later')\n42", detach=True)
        assert "detached; call Poll" in r.output
        p = await tk.get("Poll").execute({}, ToolContext())
        assert p.output.startswith("script ") and p.output.endswith("later\n42")
        assert (await tk.get("Poll").execute({}, ToolContext())).output == "(no pending events)"
        # a detached run that finished before the engine could hand back a handle is delivered by Poll too
        r = await repl(tk, "c2", "1 + 1", detach=True)
        assert (await tk.get("Poll").execute({}, ToolContext())).output.endswith(": 2")
        # wait=false peeks at a script still running
        await repl(tk, "c3", "print('p1')\nawait new Promise(r => setTimeout(r, 400))\nprint('p2')", detach=True)
        await asyncio.sleep(0.15)
        peek = await tk.get("Poll").execute({"wait": False}, ToolContext())
        assert "(running): p1" in peek.output
        assert "p2" in (await tk.get("Poll").execute({}, ToolContext())).output
    finally:
        await a.close()


class HookLog:
    def __init__(self, deny=""):
        self.before, self.after, self.deny = [], [], deny

    def hooks(self):
        def before_tool(ev):
            self.before.append(ev)
            if ev["name"] == self.deny:
                return {"result": ToolResult(output="denied by policy", is_error=True)}

        def after_tool(ev):
            self.after.append(ev)
            return {"result": ToolResult(output=ev["result"].output + "+after", is_error=False)}

        return {"before_tool": before_tool, "after_tool": after_tool}


@needs_node
async def test_inner_hooks_on(tmp_path):
    hl = HookLog("boom")
    a, tk = await new_adapter(tmp_path, inner_hooks=True, hooks=hl.hooks())
    try:
        r = await repl(tk, "call_7", "const a = await ops.read({path:'/p'})\nlet d = 'none'\n"
                                     "try { await ops.boom({}) } catch (e) { d = e.message }\nprint(a, '|', d)")
        assert r.output == "content:/p+after | denied by policy", "hooks rewrite results and gate"
        assert len(hl.before) == 2 and hl.before[0]["name"] == "read" and hl.before[0]["parent_id"] == "call_7"
        assert hl.before[0]["id"].startswith("call_7.") and hl.before[0]["hints"].read_only
        assert len(hl.after) == 1 and hl.after[0]["name"] == "read" and hl.after[0]["parent_id"] == "call_7"
        assert hl.after[0]["id"] == hl.before[0]["id"], "a denied call skips after_tool"
    finally:
        await a.close()


@needs_node
async def test_inner_hooks_off_by_default(tmp_path):
    hl = HookLog()
    a, tk = await new_adapter(tmp_path, hooks=hl.hooks())
    try:
        assert (await repl(tk, "call_1", "print(await ops.read({path:'/p'}))")).output == "content:/p"
        assert not hl.before and not hl.after, "hooks fired with inner_hooks off"
    finally:
        await a.close()


@needs_node
async def test_inner_hooks_args_rewrite(tmp_path):
    a, tk = await new_adapter(tmp_path, inner_hooks=True, hooks={"before_tool": lambda ev: {"args": {"path": "/rewritten"}}})
    try:
        assert (await repl(tk, "c", "await ops.read({path:'/orig'})")).output == "content:/rewritten"
    finally:
        await a.close()


@needs_node
async def test_turn_cancel_and_session_recovery(tmp_path):
    a, tk = await new_adapter(tmp_path, script_timeout=0.4)
    try:
        cancel = asyncio.Event()
        asyncio.get_running_loop().call_later(0.15, cancel.set)
        r = await repl(tk, "c1", "const keep = 3\nawait new Promise(() => {})", cancel)
        assert r.output == "[cancelled]" and r.is_error
        # a synchronous infinite loop: the host watchdog kills the child, the next call gets a fresh session
        t0 = time.monotonic()
        r = await repl(tk, "c2", "while(true){}")
        assert "timed out" in r.output and r.is_error and "state was lost" in r.output
        assert time.monotonic() - t0 < 10, "watchdog too slow"
        assert (await repl(tk, "c3", "1 + 1")).output == "2", "the session did not come back"
    finally:
        await a.close()


@needs_node
async def test_close_kills_children_and_is_idempotent(tmp_path):
    a, tk = await new_adapter(tmp_path)
    state = str(tmp_path / "state")
    await repl(tk, "c", "1")
    lst = cr.list_procs(state)
    assert len(lst) == 1 and lst[0].childAlive
    await a.close()
    assert cr.list_procs(state) == [], "ledger not cleaned"
    await a.close()
    r = await repl(tk, "c", "1")
    assert r.is_error and "closed" in r.output


async def test_creation_time_runtime_check(tmp_path, monkeypatch):
    empty = tmp_path / "empty"
    empty.mkdir()
    monkeypatch.setenv("PATH", str(empty))  # no node, no bun
    for rt in ("node", "bun", "auto", ""):
        with pytest.raises(cr.RuntimeUnavailableError):
            Codemode(CodemodeOptions(runtime=rt, state_dir=str(tmp_path / "s"), acknowledge_trusted=True))
    # and through the registry, so client creation fails before any script runs
    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        create_client(base_url="http://x.invalid", style="openai", model="m", api_key="YOUR_KEY_HERE", harness_name="codemode",
                      harness_config=CodemodeOptions(runtime="bun", state_dir=str(tmp_path / "s")))
    assert ei.value.runtime == "bun"


async def test_too_old_runtime_fails_at_creation(tmp_path):
    cfg = cr.Config(look_path=lambda s: "/x/" + s, exec=lambda *a: b"v16.20.0\n")
    cr.register("old-node-test", lambda c: cr.EngineRuntime(cr.resolve_engine("node", cfg), cfg))
    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        Codemode(CodemodeOptions(runtime="old-node-test", acknowledge_trusted=True))
    assert ei.value.reason == "too-old"


@needs_node
async def test_registered_as_codemode(tmp_path):
    h = lookup_harness("codemode", CodemodeOptions(runtime="node", state_dir=str(tmp_path), acknowledge_trusted=True))
    assert isinstance(h, Codemode)
    await h.close()
    h2 = lookup_harness("codemode", {"runtime": "node", "state_dir": str(tmp_path), "acknowledge_trusted": True})
    await h2.close()
    with pytest.raises(TypeError):
        lookup_harness("codemode", 42)


@pytest.mark.skipif(shutil.which("bun") is None, reason="bun not installed")
async def test_bun_when_present(tmp_path):
    try:
        a, tk = await new_adapter(tmp_path, runtime="bun")
    except cr.RuntimeUnavailableError as e:
        pytest.skip("bun unusable here: %s" % e)
    try:
        assert (await repl(tk, "c", "const x = await ops.read({path:'/b'})\nx")).output == "content:/b"
        assert a.runtime.name == "bun"
    finally:
        await a.close()


@needs_node
async def test_end_to_end_through_the_client_loop(tmp_path):
    steps = [{"tool_calls": [{"id": "r1", "name": "REPL", "arguments": {"code": "const a = await ops.read({path:'/x'})\nprint('got', a)"}}]},
             {"content": "done"}]
    reqs = []

    def gen(req):
        reqs.append(req)
        return steps[min(len(reqs) - 1, len(steps) - 1)]

    a = Codemode(CodemodeOptions(runtime="node", state_dir=str(tmp_path), acknowledge_trusted=True))
    c = create_in_process_client(model="m", generate=gen, system_prompt="HOST").with_harness(a)
    try:
        res = await c.run("go", await host_toolkit())
        assert res.status == "done"
        assert [t["function"]["name"] for t in reqs[0]["tools"]] == ["REPL", "Poll"]
        assert [m["content"] for m in reqs[1]["messages"] if m.get("role") == "tool"] == ["got content:/x"]
        assert reqs[0]["messages"][0]["content"].startswith("HOST\n\n")
    finally:
        await c.close()
    assert cr.list_procs(str(tmp_path)) == []


@needs_node
def test_session_survives_a_new_event_loop(tmp_path):
    """A sync host calling asyncio.run per request: the session is bound to the loop that opened
    it, so the adapter reopens one (scope is lost) and leaves no stray child behind."""
    a = Codemode(CodemodeOptions(runtime="node", state_dir=str(tmp_path / "s"), acknowledge_trusted=True))
    tk = None

    async def first():
        nonlocal tk
        tk = a.tools(await host_toolkit())
        return (await repl(tk, "c", "const keep = 1\nkeep")).output

    async def second():
        old_pid = cr.list_procs(str(tmp_path / "s"))[0].pid
        r = await repl(tk, "c", "typeof keep")
        assert not ledger.pid_alive(old_pid), "the abandoned child must be killed, not just its pipe closed"
        n = len(cr.list_procs(str(tmp_path / "s")))
        await a.close()
        return r.output, n

    assert asyncio.run(first()) == "1"
    out, n = asyncio.run(second())
    assert out != "number" and n == 1, "the old child must be abandoned, the new one tracked"
    assert cr.list_procs(str(tmp_path / "s")) == []


@needs_node
async def test_trusted_warning_once_and_acknowledge(tmp_path, capsys):
    kw = dict(runtime="node", state_dir=str(tmp_path))
    Codemode(CodemodeOptions(acknowledge_trusted=True, **kw))
    assert capsys.readouterr().err == ""
    Codemode(CodemodeOptions(**kw))
    assert "trusted mode" in capsys.readouterr().err
    Codemode(CodemodeOptions(**kw))
    assert capsys.readouterr().err == ""

"""freehand as a harness adapter over the host's client and toolkit (SPEC 8D.1).
Ports golang/harness/freehand/adapter_test.go. Hermetic: in-process scripted models."""
from __future__ import annotations

import asyncio
import copy
import os
import shutil
import subprocess
import time
from pathlib import Path

import pytest

import toolnexus.harness.freehand as fh
from toolnexus import (
    HARNESS_API,
    RunCancelled,
    ToolContext,
    create_client,
    create_in_process_client,
    create_toolkit,
    harnesses,
    lookup_harness,
)
from toolnexus.harness.freehand import (
    Freehand,
    FreehandOptions,
    History,
    MeterOptions,
    MeterUsage,
    PruneEvent,
    ShellMissingError,
    attach,
    freehand_tools,
    history_hook,
)
from toolnexus.harnesstest import run_kit

EXAMPLES = Path(__file__).resolve().parents[2] / "examples"


class Script:
    """An in-process model: request i gets steps[i] (the last repeats); every request is kept."""

    def __init__(self, steps, usage=None):
        self.steps, self.reqs, self.usage = steps, [], usage

    def gen(self, req):
        n = len(self.reqs)
        self.reqs.append({"messages": copy.deepcopy(req["messages"]), "tools": req.get("tools")})
        r = dict(self.steps[min(n, len(self.steps) - 1)])
        if self.usage:
            r["usage"] = self.usage
        return r


def bash(cid, cmd):
    return {"tool_calls": [{"id": cid, "name": "bash", "arguments": {"command": cmd}}]}


def history(cid, *drop):
    return {"tool_calls": [{"id": cid, "name": "history", "arguments": {"drop": list(drop)}}]}


def say(s):
    return {"content": s}


def new_fh(**kw):
    kw.setdefault("acknowledge_trusted", True)
    return Freehand(FreehandOptions(**kw))


def tool_msg(req, cid):
    for m in req["messages"]:
        if m.get("role") == "tool" and m.get("tool_call_id") == cid:
            return m["content"]
    return "<absent>"


@pytest.fixture(autouse=True)
def reset_warning():
    fh._adapter_warned = False
    fh._hooks_warned = False
    yield


async def test_harness_kit():
    await run_kit(lambda: new_fh(), cancel_tool="bash", cancel_args={"command": "sleep 30"})


@pytest.mark.skipif(shutil.which("node") is None, reason="node not installed")
async def test_mcp_tool_and_skill_stay_reachable():
    tk = await create_toolkit(
        mcp_config={"mcpServers": {"fx": {"type": "local", "command": ["node", str(EXAMPLES / "mcp-progress-server.mjs")], "timeout": 5000}}},
        skills_dir=[str(EXAMPLES / "skills")])
    try:
        mcp_tool = next((t.name for t in tk.tools() if t.source == "mcp" and t.name.endswith("slow")), "")
        assert mcp_tool, [t.name for t in tk.tools()]
        s = Script([{"tool_calls": [{"id": "m1", "name": mcp_tool, "arguments": {"ms": 1}}]},
                    {"tool_calls": [{"id": "s1", "name": "skill", "arguments": {"name": "hello-world"}}]}, say("ok")])
        c = attach(create_in_process_client(model="m", generate=s.gen, system_prompt="HOST"),
                   FreehandOptions(acknowledge_trusted=True, keep_tools=True, hide_other_builtins=True))
        res = await c.run("go", tk)
        assert res.status == "done"
        last = s.reqs[-1]
        assert not tool_msg(last, "m1").startswith("Unknown tool") and tool_msg(last, "m1") != "<absent>"
        sk = tool_msg(last, "s1")
        assert not sk.startswith("Unknown tool") and "hello" in sk.lower()
        assert tk.get("history") is None, "the host toolkit must not be mutated"
    finally:
        await tk.close()


async def test_in_process_client_runs_bash_through_same_loop():
    s = Script([bash("c1", "echo hi-from-shell"), say("the shell said hi")])
    c = attach(create_in_process_client(model="m", generate=s.gen, system_prompt="HOST-PROMPT"), acknowledge_trusted=True)
    res = await c.run("go", await create_toolkit(builtins=False))
    assert res.text == "the shell said hi"
    assert "hi-from-shell" in tool_msg(s.reqs[1], "c1")
    sys_prompt = s.reqs[0]["messages"][0]["content"]
    assert sys_prompt.startswith("HOST-PROMPT\n\n") and "bash" in sys_prompt, "the freehand prompt appends to the host's"


async def test_deny_rule_blocks_bash_and_cancel_kills_sleep(tmp_path):
    marker = tmp_path / "marker"
    seen = []

    def before_tool(ev):
        seen.append(ev["name"])
        if ev["name"] == "bash" and "touch" in str(ev["args"].get("command")):
            from toolnexus import ToolResult

            return {"result": ToolResult(output="denied by policy", is_error=True)}

    # builtins ON: the host toolkit already has its own bash; freehand's replaces it and the
    # same name-keyed rule gates it
    tk = await create_toolkit()
    s = Script([bash("d1", "touch %s" % marker), say("ok")])
    c = attach(create_in_process_client(model="m", generate=s.gen, hooks={"before_tool": before_tool}), acknowledge_trusted=True)
    await c.run("go", tk)
    assert not marker.exists(), "deny rule did not stop the command"
    assert tool_msg(s.reqs[1], "d1") == "denied by policy"
    assert seen == ["bash"], "before_tool must see bash"
    # cancelling the turn kills a running sleep (and its process group) promptly
    s2 = Script([bash("z1", "sleep 31.77; echo late"), say("ok")])
    c2 = attach(create_in_process_client(model="m", generate=s2.gen), acknowledge_trusted=True)
    cancel = asyncio.Event()
    asyncio.get_running_loop().call_later(0.5, cancel.set)
    t0 = time.monotonic()
    with pytest.raises(RunCancelled):
        await c2.run("go", await create_toolkit(builtins=False), cancel=cancel)
    assert time.monotonic() - t0 < 8
    await asyncio.sleep(0.2)
    left = subprocess.run(["pgrep", "-f", "sleep 31.77"], capture_output=True, text=True).stdout.strip()
    assert left == "", "the shell's children outlived the cancelled turn: %s" % left


async def test_bash_tool_exit_timeout_and_cancel_result():
    hist = History(1)
    tool = freehand_tools(FreehandOptions(), hist)[0]
    assert (await tool.execute({"command": "echo hi"}, None)).output.strip() == "hi"
    bad = await tool.execute({"command": "echo x; exit 3"}, None)
    assert "x" in bad.output and "[exit: exit status 3]" in bad.output and not bad.is_error
    slow = await tool.execute({"command": "sleep 5", "timeout_seconds": 0.3}, None)
    assert "[exit: signal: killed]" in slow.output
    ev = asyncio.Event()
    asyncio.get_running_loop().call_later(0.3, ev.set)
    r = await tool.execute({"command": "echo partial; sleep 30"}, ToolContext(signal=ev))
    assert r.is_error and r.output.endswith("[cancelled]") and "partial" in r.output
    pre = asyncio.Event()
    pre.set()
    assert (await tool.execute({"command": "echo never"}, ToolContext(signal=pre))).output == "\n[cancelled]"
    d = await freehand_tools(FreehandOptions(dir="/tmp"), hist)[0].execute({"command": "pwd"}, None)
    assert os.path.realpath(d.output.strip()) == os.path.realpath("/tmp")


async def test_bash_replaces_builtin_and_hide_other_builtins():
    from toolnexus import Tool

    tk = await create_toolkit()
    tk.register(Tool(name="srv_ping", description="d", input_schema={"type": "object"}, source="mcp", execute=None))
    builtin_bash = tk.get("bash")
    n_builtin = sum(1 for t in tk.tools() if t.source == "builtin")
    assert builtin_bash is not None and n_builtin >= 2
    count = lambda k, name: sum(1 for t in k.tools() if t.name == name)  # noqa: E731
    keep = new_fh(keep_tools=True).tools(tk)
    assert count(keep, "bash") == 1 and count(keep, "history") == 1 and count(keep, "srv_ping") == 1
    assert len(keep.tools()) == len(tk.tools()) + 1, "bash replaces the builtin one-for-one"
    got = keep.get("bash")
    assert got.source != "builtin" and got.hints == builtin_bash.hints, "keeps the builtin's hints but is a freehand tool"
    hide = new_fh(keep_tools=True, hide_other_builtins=True).tools(tk)
    assert not [t for t in hide.tools() if t.source == "builtin"]
    assert count(hide, "bash") == 1 and count(hide, "srv_ping") == 1
    assert len(tk.tools()) == n_builtin + 1, "the base toolkit was mutated"
    assert new_fh(keep_tools=True).tools(None).get("bash") is not None, "a None base works"


async def test_history_drop_by_id_stubs_only_chosen_and_batches():
    async def run(every):
        evs = []
        s = Script([bash("c1", "echo one"), bash("c2", "echo two"), history("h1", "c1"), bash("c3", "echo three"),
                    bash("c4", "echo four"), say("done")])
        c = attach(create_in_process_client(model="m", generate=s.gen),
                   FreehandOptions(acknowledge_trusted=True, keep_tools=True, prune_every_turns=every, on_prune=evs.append))
        res = await c.run("go", await create_toolkit(builtins=False))
        assert res.status == "done"
        return s, evs

    s, evs = await run(1)
    r = s.reqs[3]  # the first request after the history call
    assert tool_msg(r, "c1") == "[pruned by model: call c1]"
    assert "two" in tool_msg(r, "c2"), "c2 must be intact"
    assert len(evs) == 1 and evs[0].stubbed == ["c1"] and isinstance(evs[0], PruneEvent)
    assert tool_msg(s.reqs[5], "c1") == "[pruned by model: call c1]", "the stub persists on every later request"
    s, _ = await run(5)
    assert "one" in tool_msg(s.reqs[3], "c1"), "a batched prune must wait"
    assert tool_msg(s.reqs[4], "c1") == "[pruned by model: call c1]", "the batch was never applied"


async def test_after_tool_sees_history_call_id_and_dropped_ids():
    got = {}

    def after_tool(ev):
        if ev["name"] == "history":
            got.update(ev)

    s = Script([bash("c1", "echo one"), history("h9", "c1", "c0"), say("ok")])
    c = attach(create_in_process_client(model="m", generate=s.gen, hooks={"after_tool": after_tool}),
               acknowledge_trusted=True, keep_tools=True)
    await c.run("go", await create_toolkit(builtins=False))
    assert got["id"] == "h9"
    assert got["result"].metadata["history"]["drop"] == ["c1", "c0"]


async def test_history_tool_empty_call_is_a_tool_error():
    r = await History(1).tool().execute({}, None)
    assert r.is_error and "nothing to drop" in r.output


async def test_history_prune_all_and_anthropic_blocks():
    h = History(1)
    hook = history_hook(h)["before_llm"]
    await h.tool().execute({"prune": True}, None)
    msgs = [
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "a1", "content": "AAA"}]},
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "a2", "content": "BBB"}]},
        {"role": "assistant", "content": "x"},
        {"role": "user", "content": "go on"},
    ]
    out = hook({"messages": msgs})["messages"]
    assert out[0]["content"][0]["content"] == "[pruned by model: call a1]"
    assert out[1]["content"][0]["content"] == "[pruned by model: call a2]"
    assert msgs[0]["content"][0]["content"] == "AAA", "the input is not mutated"


def test_prompt_modes():
    p = lambda m, base: new_fh(prompt="FH", prompt_mode=m).prompt(base)  # noqa: E731
    assert p("append", "HOST") == "HOST\n\nFH"
    assert p("prepend", "HOST") == "FH\n\nHOST" and p("replace", "HOST") == "FH" and p("append", "") == "FH"
    assert fh.ONE_TOOL_PROMPT == new_fh(keep_tools=True, hide_other_builtins=True).prompt("")
    assert fh.ADAPTER_PROMPT == new_fh(keep_tools=True).prompt("")
    assert new_fh().prompt("") == fh.SYSTEM_PROMPT, "the default surface places the pinned prompt"


async def test_meter_line_n_a_when_fields_missing_cost_when_known_one_line_per_request():
    async def run(meter, steps=None):
        s = Script(steps or [bash("c1", "echo x"), bash("c2", "echo y"), say("done")],
                   usage={"prompt_tokens": 1500, "completion_tokens": 10, "total_tokens": 1510})
        c = attach(create_in_process_client(model="m", generate=s.gen),
                   FreehandOptions(acknowledge_trusted=True, keep_tools=True, meter=meter))
        await c.run("go", await create_toolkit(builtins=False))
        assert "[meter]" not in str(s.reqs[0]["messages"]), "no usage yet on the first call, so no meter line"
        return s

    s = await run(MeterOptions())
    last = s.reqs[1]["messages"][-1]
    assert last["content"] == "[meter] context 1.5k tokens | cache hit n/a | cost n/a", "missing cache/price prints n/a, not 0"
    for req in s.reqs[1:]:
        assert sum(1 for m in req["messages"] if str(m.get("content")).startswith("[meter]")) == 1, "exactly one meter line per request"
    s = await run(MeterOptions(cost=lambda u: u.prompt_tokens * 1e-6))
    assert s.reqs[1]["messages"][-1]["content"].endswith("cost $0.0015")
    s = await run(MeterOptions(cost=lambda u: None))
    assert s.reqs[1]["messages"][-1]["content"].endswith("cost n/a")
    s = await run(None)  # off by default
    assert "[meter]" not in str(s.reqs[1]["messages"])


def test_meter_cache_share_and_context():
    m = fh._Meter(None)
    m.observe({"event": "llm", "status": "ok", "model": "m", "prompt_tokens": 100, "cache_read_tokens": 900,
               "cache_write_tokens": 0, "cache_hit_share": 0.9})
    assert m.line() == "[meter] context 1k tokens | cache hit 90% | cost n/a"
    m.observe({"event": "llm", "status": "error", "prompt_tokens": 5})
    assert m.last.cache_hit_share == 0.9, "an errored call does not replace the last usage"


async def test_streaming_still_emits_text_and_tool_events_with_prune_and_meter():
    n = [0]

    def gen_stream(req, emit):
        n[0] += 1
        if n[0] == 1:
            return {"tool_calls": [{"id": "c1", "name": "bash", "arguments": {"command": "echo hi"}}], "usage": {"prompt_tokens": 10}}
        emit({"type": "text", "delta": "all "})
        emit({"type": "text", "delta": "done"})
        return {"content": "all done", "usage": {"prompt_tokens": 20}}

    c = attach(create_in_process_client(model="m", generate_stream=gen_stream),
               FreehandOptions(acknowledge_trusted=True, keep_tools=True, meter=MeterOptions(), prune_every_turns=1))
    text, types = [], set()
    async for ev in c.stream("go", await create_toolkit(builtins=False)):
        types.add(ev["type"])
        if ev["type"] == "text":
            text.append(ev["delta"])
    assert "".join(text) == "all done" and {"tool_call", "tool_result"} <= types and "error" not in types


def test_shell_missing_is_typed_at_creation():
    with pytest.raises(ShellMissingError) as ei:
        Freehand(FreehandOptions(shell=["definitely-not-a-shell-xyz", "-c"], acknowledge_trusted=True))
    assert ei.value.shell == "definitely-not-a-shell-xyz"


def test_registered_for_doctor_and_lookup():
    h = lookup_harness("freehand", FreehandOptions(acknowledge_trusted=True))
    assert isinstance(h, Freehand)
    assert any(i.name == "freehand" and i.api == HARNESS_API for i in harnesses())
    c = create_client(base_url="http://x.invalid", style="openai", model="m", api_key="YOUR_KEY_HERE",
                      harness_name="freehand", harness_config={"acknowledge_trusted": True})
    assert len(c.harnesses) == 1 and isinstance(c.harnesses[0], Freehand)
    with pytest.raises(TypeError):
        lookup_harness("freehand", 42)


async def test_host_budgets_win_and_compaction_off():
    a = new_fh(max_turns=50)
    ov = a.client_overrides()
    assert not ov.disable_compaction, "the host's reactive overflow compaction stays on the default surface"
    assert ov.disable_stop_recovery and ov.max_turns == 50 and ov.on_rejected is not None
    assert new_fh(keep_host_compaction=True).client_overrides().disable_stop_recovery is False
    legacy = new_fh(keep_tools=True, max_turns=50).client_overrides()
    assert legacy.disable_compaction and legacy.disable_stop_recovery and legacy.max_turns == 50 and legacy.on_rejected is None
    keep = new_fh(keep_tools=True, keep_host_compaction=True).client_overrides()
    assert not keep.disable_compaction and not keep.disable_stop_recovery
    # a host max_turns of 2 stops a model that would loop forever, despite the suggested 50
    s = Script([bash("c", "echo x")])
    c = attach(create_in_process_client(model="m", generate=s.gen, max_turns=2), FreehandOptions(acknowledge_trusted=True, max_turns=50))
    await c.run("go", await create_toolkit(builtins=False))
    assert len(s.reqs) <= 3, "the host's max_turns must win, the model was called %d times" % len(s.reqs)
    c3 = attach(create_in_process_client(model="m", generate=s.gen), FreehandOptions(acknowledge_trusted=True, max_turns=50))
    assert c3.max_turns == 50


def test_trusted_warning_once_and_acknowledge(capsys):
    new_fh(keep_tools=True)
    assert capsys.readouterr().err == ""
    Freehand(FreehandOptions(keep_tools=True))
    first = capsys.readouterr().err
    assert "trusted mode" in first and "freehand" in first
    Freehand(FreehandOptions(keep_tools=True))
    assert capsys.readouterr().err == ""


def test_hooks_notice_once_from_bare_creation_only(capsys):
    new_fh()  # acknowledge_trusted does not silence the hooks notice
    assert capsys.readouterr().err == fh.HOOKS_NOTICE + "\n"
    new_fh()
    assert capsys.readouterr().err == "", "once per process"
    fh._hooks_warned = False
    attach(create_in_process_client(model="m", generate=lambda r: {"content": "x"}), acknowledge_trusted=True)
    assert capsys.readouterr().err == "", "attach does not print it"
    new_fh(hooks={})  # an explicit hooks object (even an empty one) is a decision
    assert capsys.readouterr().err == ""

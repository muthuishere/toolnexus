"""freehand default surface (SPEC 8D freehand): one bash tool, the tn-tool bridge, transcript.json,
the meter, attachments, resume. Ports the Go e2e tests. Hermetic: in-process scripted models."""
from __future__ import annotations

import asyncio
import base64
import copy
import json
import os
import re
import shutil
import threading
import time
from pathlib import Path

import pytest

import toolnexus.harness.freehand as fh
from toolnexus import (
    ClientOverrides,
    RunInfo,
    Tool,
    ToolResult,
    create_in_process_client,
    create_toolkit,
    part_supported,
    run_info,
)
from toolnexus.client import ProviderError
from toolnexus.harness.freehand import Freehand, FreehandOptions, attach

EXAMPLES = Path(__file__).resolve().parents[2] / "examples"

pytestmark = pytest.mark.skipif(shutil.which("bash") is None or shutil.which("mkfifo") is None, reason="needs bash and mkfifo")

PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==")


class Script:
    """An in-process model: request i gets steps[i] (the last repeats); every request is kept."""

    def __init__(self, steps, usage=None):
        self.steps, self.reqs, self.usage = steps, [], usage

    def gen(self, req):
        n = len(self.reqs)
        self.reqs.append({"messages": copy.deepcopy(req["messages"]), "tools": req.get("tools")})
        step = self.steps[min(n, len(self.steps) - 1)]
        if callable(step):
            step = step(req)
        r = dict(step)
        if self.usage:
            r["usage"] = self.usage
        return r


def bash(cid, cmd, **kw):
    return {"tool_calls": [{"id": cid, "name": "bash", "arguments": {"command": cmd, **kw}}]}


def say(s):
    return {"content": s}


def tool_msg(req, cid):
    for m in req["messages"]:
        if m.get("role") == "tool" and m.get("tool_call_id") == cid:
            return m["content"]
    return "<absent>"


def tool_names(req):
    return [t["function"]["name"] for t in req.get("tools") or []]


def mk(**opts):
    opts.setdefault("acknowledge_trusted", True)
    return Freehand(FreehandOptions(**opts), _notice=False)


async def kit(*tools):
    tk = await create_toolkit(builtins=False)
    tk.register(*tools)
    return tk


def tool(name, fn, desc="a tool", schema=None, source="custom"):
    async def execute(args, ctx=None):
        r = fn(args, ctx)
        return await r if asyncio.iscoroutine(r) else r

    return Tool(name=name, description=desc, input_schema=schema or {"type": "object"}, source=source, execute=execute)


def transcript_path(req):
    m = re.search(r"Your context is the file (\S+), written", req["messages"][0]["content"])
    assert m, req["messages"][0]["content"]
    return m.group(1)


async def test_one_model_tool_bash_and_bridge_end_to_end():
    seen = []
    echo = tool("echo_tool", lambda a, c: (seen.append((a, c.call_id)), ToolResult(output="echo:" + json.dumps(a), is_error=False))[1],
                desc="Echo the args\nsecond line")
    tk = await kit(echo)
    s = Script([bash("b1", "tn-tool list"), bash("b2", "tn-tool help echo_tool"), bash("b3", "tn-tool call echo_tool '{\"x\":1}'"),
                bash("b4", "tn-tool call nope '{}'; echo rc=$?"), say("done")])
    a = mk()
    c = create_in_process_client(model="m", generate=s.gen, system_prompt="HOST").with_harness(a)
    res = await c.run("go", tk)
    assert res.status == "done"
    assert tool_names(s.reqs[0]) == ["bash"], "one model tool"
    last = s.reqs[-1]
    assert tool_msg(last, "b1").startswith("echo_tool - Echo the args\n\n[exit 0, ")
    assert tool_msg(last, "b2").startswith('echo_tool\nEcho the args\nsecond line\n{"type":"object"}\n\n[exit 0, ')
    assert tool_msg(last, "b3").startswith('echo:{"x": 1}\n[exit 0, '), "exactly one newline after an output without one"
    assert "tn-tool: unknown tool nope" in tool_msg(last, "b4") and "rc=2" in tool_msg(last, "b4")
    assert seen == [({"x": 1}, "b3.1")], "the bridged id is <bash call id>.<n>"
    d = a.bridge_dir()
    assert d != ""
    await c.close()
    assert not os.path.exists(d) and a.bridge_dir() == "", "close removes the bridge directory"


async def test_no_bridge_without_bridged_tools_and_system_prompt():
    s = Script([say("hi")])
    a = mk()
    c = create_in_process_client(model="m", generate=s.gen, system_prompt="HOST").with_harness(a)
    await c.run("go", await create_toolkit(builtins=False))
    assert a.bridge_dir() == ""
    sysm = s.reqs[0]["messages"][0]["content"]
    assert sysm.startswith("HOST\n\n" + fh.SYSTEM_PROMPT.split("{transcript_path}")[0])
    assert "{transcript_path}" not in sysm
    first = s.reqs[0]["messages"][1]
    assert first["role"] == "user" and first["content"].startswith("Environment: cwd ")
    await c.close()


async def test_hooks_gate_bridged_calls_host_hooks_and_options_hooks():
    events = []
    ran = []
    t = tool("danger", lambda a, c: (ran.append(1), ToolResult(output="ran", is_error=False))[1])

    def before(ev):
        events.append(("before", ev["name"], ev["id"], ev.get("parent_id")))
        if ev["name"] == "danger":
            return {"result": ToolResult(output="denied by host", is_error=True)}

    def after(ev):
        events.append(("after", ev["name"], ev["id"], ev.get("parent_id")))

    # host hooks (the client's own) gate bridged calls by default
    s = Script([bash("b1", "tn-tool call danger '{}'; echo rc=$?"), say("ok")])
    c = attach(create_in_process_client(model="m", generate=s.gen, hooks={"before_tool": before, "after_tool": after}),
               acknowledge_trusted=True)
    await c.run("go", await kit(t))
    assert not ran
    out = tool_msg(s.reqs[1], "b1")
    assert "denied by host" in out and "rc=1" in out
    assert ("before", "danger", "b1.1", "b1") in events
    assert not [e for e in events if e[0] == "after" and e[1] == "danger"], "a denied call does not reach after_tool"
    await c.close()
    # Options.hooks overrides the host hooks
    mine = []
    s = Script([bash("b1", "tn-tool call danger '{}'"), say("ok")])
    c = attach(create_in_process_client(model="m", generate=s.gen, hooks={"before_tool": before}), acknowledge_trusted=True,
               hooks={"before_tool": lambda ev: mine.append(ev["id"])})
    await c.run("go", await kit(t))
    assert ran and mine == ["b1.1"]
    await c.close()


async def test_close_does_not_hang_with_a_call_in_flight():
    started = threading.Event()

    async def slow(args, ctx=None):
        started.set()
        await asyncio.sleep(30)
        return ToolResult(output="late", is_error=False)

    t = Tool(name="slow", description="d", input_schema={"type": "object"}, source="custom", execute=slow)
    s = Script([bash("b1", "tn-tool call slow '{}'"), say("ok")])
    a = mk()
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    cancel = asyncio.Event()
    task = asyncio.ensure_future(c.run("go", await kit(t), cancel=cancel))
    for _ in range(100):
        if started.is_set():
            break
        await asyncio.sleep(0.05)
    assert started.is_set()
    t0 = time.monotonic()
    await asyncio.wait_for(c.close(), 10)  # close with the call still running must not hang
    assert time.monotonic() - t0 < 8
    cancel.set()
    try:
        await asyncio.wait_for(task, 15)
    except BaseException:  # noqa: BLE001 - the run is cancelled
        pass


async def test_bash_tail_output_file_cap_and_exclude_env(tmp_path, monkeypatch):
    monkeypatch.setenv("TN_SECRET_KEY_X", "hunter2")
    state = tmp_path / "state"
    s = Script([bash("b1", "echo hello; exit 3"), bash("b2", "printf abcdefghijklmnopqrstuvwxyz"),
                bash("b3", "echo \"[$TN_SECRET_KEY_X]\""), say("ok")])
    a = mk(state_dir=str(state), tool_output_max_chars=10, exclude_env=["TN_SECRET_*"])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    await c.run("go", await create_toolkit(builtins=False))
    last = s.reqs[-1]
    assert re.fullmatch(r"hello\n\n\[exit 3, \d+\.\ds\]", tool_msg(last, "b1"))
    m2 = tool_msg(last, "b2")
    assert m2.startswith("abcde\n…[16 chars truncated; full output: ") and "]…\nvwxyz\n[exit 0, " in m2
    full = re.search(r"full output: (\S+?)\]", m2).group(1)
    assert Path(full).read_text() == "abcdefghijklmnopqrstuvwxyz"
    assert "[]" in tool_msg(last, "b3") and "hunter2" not in tool_msg(last, "b3")
    await c.close()
    assert any(state.iterdir()), "a host state_dir is kept on close"


async def test_meter_note_and_transcript_file(tmp_path):
    s = Script([bash("b1", "echo x"), say("done")], usage={"prompt_tokens": 1500, "completion_tokens": 10})
    a = mk(state_dir=str(tmp_path), context_window=8000, cost=lambda u: 0.5)
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    await c.run("go", await create_toolkit(builtins=False))
    msgs = s.reqs[1]["messages"]
    note = [m for m in msgs if m["role"] == "user" and str(m["content"]).startswith("[harness] turn 1 | context 1,500 / 8,000 tokens")]
    assert len(note) == 1 and "| $0.50 |" in note[0]["content"] and "min elapsed" in note[0]["content"]
    await c.close()
    tf = json.loads(next(tmp_path.rglob("transcript.json")).read_text())
    roles = [i["role"] for i in tf["items"]]
    assert roles[0] == "user" and tf["items"][0]["id"] == "c0" and "assistant" in roles and "tool" in roles and "note" in roles


async def test_model_edit_adopted_then_rolled_back_on_provider_rejection(tmp_path):
    edit_cmd = ("python3 -c \"import json,sys;p=sys.argv[1];d=json.load(open(p));"
                "d['items'][0]['parts'][0]['text']='EDITED';json.dump(d,open(p,'w'))\" {path}")

    def gen(req):
        s.reqs.append({"messages": copy.deepcopy(req["messages"]), "tools": req.get("tools")})
        n = len(s.reqs)
        if n == 1:
            return bash("b1", edit_cmd.replace("{path}", transcript_path(req)))
        if n == 2:
            raise ProviderError(400, "invalid messages", None)
        return {"content": "done"}

    s = Script([])
    edits = []
    a = mk(state_dir=str(tmp_path), on_transcript_edit=edits.append)
    c = create_in_process_client(model="m", generate=gen).with_harness(a)
    res = await c.run("go", await create_toolkit(builtins=False))
    assert res.status == "done"
    assert len(s.reqs) == 3, "the rejected call is retried once"
    assert s.reqs[1]["messages"][1]["content"] == "EDITED", "the edit is what is sent next"
    retry = s.reqs[2]["messages"]
    assert retry[1]["content"].startswith("Environment: cwd "), "rolled back to the last accepted transcript"
    assert any("restored the last accepted version" in str(m.get("content")) for m in retry)
    assert [e.result for e in edits] == ["adopted", "rolled back"]
    assert res.messages[1]["content"] == "go", "the host's history keeps the unedited messages"
    await c.close()


async def test_refused_edit_note_and_resume_from_state_dir(tmp_path):
    holder = {}

    def first(req):
        holder["p"] = transcript_path(req)
        return bash("b1", "echo 'not json' > " + holder["p"])

    s = Script([first, say("one")])
    a = mk(state_dir=str(tmp_path))
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    res = await c.ask("go", await create_toolkit(builtins=False), id="conv/1")
    assert res.status == "done"
    assert any("could not be loaded (not valid JSON: " in str(m.get("content")) for m in s.reqs[1]["messages"])
    assert "conv_1" in holder["p"], "one subdirectory per conversation id"
    # a second ask continues the stored transcript
    s2 = Script([say("two")])
    c2 = create_in_process_client(model="m", generate=s2.gen, store=c.conversation_store).with_harness(
        mk(state_dir=str(tmp_path)))
    await c2.ask("again", await create_toolkit(builtins=False), id="conv/1")
    msgs = s2.reqs[0]["messages"]
    assert msgs[1]["content"].startswith("Environment: cwd ") and msgs[1]["role"] == "user"
    texts = [str(m.get("content")) for m in msgs]
    assert sum(1 for t in texts if t == "go") == 1 and texts[-1] == "again"
    await c.close()
    await c2.close()


async def test_image_added_by_path_is_sent(tmp_path):
    img = tmp_path / "pic.png"
    img.write_bytes(PNG)
    edit_cmd = ("python3 -c \"import json,sys;p=sys.argv[1];d=json.load(open(p));"
                "d['items'][0]['parts'].append({'type':'image','url':'file://%s'});json.dump(d,open(p,'w'))\" {path}") % img

    def first(req):
        return bash("b1", edit_cmd.replace("{path}", transcript_path(req)))

    s = Script([first, say("seen")])
    a = mk(state_dir=str(tmp_path / "st"), dir=str(tmp_path))
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    await c.run("go", await create_toolkit(builtins=False))
    content = s.reqs[1]["messages"][1]["content"]
    assert isinstance(content, list) and any(b.get("type") == "image_url" for b in content)
    assert list((tmp_path / "st").rglob("blobs/*.png")), "the image is stored as a blob"
    await c.close()


async def test_model_tools_keep_named_tools_builtins_dropped_relays_kept():
    t1 = tool("keepme", lambda a, c: ToolResult(output="k", is_error=False))
    t2 = tool("bridged", lambda a, c: ToolResult(output="b", is_error=False))
    relay = tool("relay_x", lambda a, c: ToolResult(output="r", is_error=False), source="relay")
    tk = await create_toolkit()  # with builtins
    tk.register(t1, t2, relay)
    s = Script([say("ok")])
    a = mk(model_tools=["keepme"])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    await c.run("go", tk)
    assert sorted(tool_names(s.reqs[0])) == ["bash", "keepme", "relay_x"]
    a2 = mk(keep_history_tool=True)
    s = Script([say("ok")])
    c2 = create_in_process_client(model="m", generate=s.gen).with_harness(a2)
    await c2.run("go", tk)
    assert sorted(tool_names(s.reqs[0])) == ["bash", "history", "relay_x"]
    assert "history tool" in s.reqs[0]["messages"][0]["content"]
    await c.close()
    await c2.close()
    await tk.close()


async def test_cancel_kills_bash_and_children():
    s = Script([bash("b1", "sleep 30")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk())
    cancel = asyncio.Event()
    asyncio.get_running_loop().call_later(0.4, cancel.set)
    t0 = time.monotonic()
    try:
        await asyncio.wait_for(c.run("go", await create_toolkit(builtins=False), cancel=cancel), 10)
    except BaseException:  # noqa: BLE001
        pass
    assert time.monotonic() - t0 < 8
    await c.close()


async def test_timeout_tail_and_default_timeout():
    s = Script([bash("b1", "sleep 5", timeout_s=1), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk())
    await c.run("go", await create_toolkit(builtins=False))
    assert tool_msg(s.reqs[1], "b1") == "[killed after 1s timeout]"
    s = Script([bash("b1", "sleep 5"), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk(default_timeout_s=1))
    await c.run("go", await create_toolkit(builtins=False))
    assert tool_msg(s.reqs[1], "b1") == "[killed after 1s timeout]"


async def test_streaming_runs_on_the_default_surface():
    n = [0]

    def gen_stream(req, emit):
        n[0] += 1
        if n[0] == 1:
            return {"tool_calls": [{"id": "c1", "name": "bash", "arguments": {"command": "echo hi"}}], "usage": {"prompt_tokens": 10}}
        emit({"type": "text", "delta": "all done"})
        return {"content": "all done", "usage": {"prompt_tokens": 20}}

    c = create_in_process_client(model="m", generate_stream=gen_stream).with_harness(mk())
    types = set()
    async for ev in c.stream("go", await create_toolkit(builtins=False)):
        types.add(ev["type"])
    assert {"text", "tool_call", "tool_result"} <= types and "error" not in types
    await c.close()


# ------------------------------------------------------------------------------------ the client seam (SPEC 8D.1)
class SeamHarness:
    def __init__(self, hooks=None, **kw):
        self.kw, self.ended, self.infos, self._hooks = kw, [], [], hooks

    def tools(self, base):
        return base

    def prompt(self, base):
        return base

    def hooks(self):
        if self._hooks is not None:
            return self._hooks

        def before_llm(ev):
            self.infos.append(run_info())
            return {"send": [*ev["messages"], {"role": "user", "content": "SENT-ONCE"}]}

        return {"before_llm": before_llm}

    def client_overrides(self):
        return ClientOverrides(**self.kw)

    def end_run(self, info):
        self.ended.append(info)

    def close(self):
        pass


async def test_seam_send_is_not_stored_and_run_info_and_end_run():
    h = SeamHarness()
    seen = []
    s = Script([say("ok")], usage={"prompt_tokens": 7, "completion_tokens": 3, "total_tokens": 10})
    host_hooks = {"after_llm": lambda ev: seen.append(ev.get("usage"))}
    c = create_in_process_client(model="m", generate=s.gen, hooks=host_hooks).with_harness(h)
    res = await c.run("go", await create_toolkit(builtins=False))
    assert any(m.get("content") == "SENT-ONCE" for m in s.reqs[0]["messages"]), "the override is sent"
    assert not any(m.get("content") == "SENT-ONCE" for m in res.messages), "and never stored"
    assert seen and seen[0]["prompt_tokens"] == 7 and seen[0]["completion_tokens"] == 3
    assert isinstance(h.infos[0], RunInfo) and h.infos[0].host_hooks is host_hooks and h.infos[0].style == "openai"
    assert len(h.ended) == 1 and h.ended[0] is h.infos[0] and h.ended[0].ended.is_set()
    assert run_info() is None, "no run info outside a run"


async def test_seam_on_rejected_offered_once_never_for_overflow():
    offers = []

    def on_rejected(ev):
        offers.append((ev.status, ev.body))
        return {"send": [{"role": "user", "content": "retry"}]} if len(offers) == 1 else None

    n = [0]

    def gen(req):
        n[0] += 1
        if n[0] <= limit[0]:
            raise ProviderError(400, "bad request", None)
        return {"content": "ok"}

    limit = [1]
    c = create_in_process_client(model="m", generate=gen).with_harness(SeamHarness(hooks={}, on_rejected=on_rejected))
    res = await c.run("go", await create_toolkit(builtins=False))
    assert res.text == "ok" and [o[0] for o in offers] == [400], "the offered override is retried"
    offers.clear()
    n[0], limit[0] = 0, 99  # the retry fails too: it is not offered a second time in the same turn
    with pytest.raises(ProviderError):
        await c.run("go", await create_toolkit(builtins=False))
    assert [o[0] for o in offers] == [400], "offered at most once per turn"
    offers.clear()

    def overflow(req):
        raise ProviderError(400, "context_length_exceeded: too many tokens", None)

    c2 = create_in_process_client(model="m", generate=overflow).with_harness(SeamHarness(hooks={}, on_rejected=on_rejected))
    with pytest.raises(Exception):
        await c2.run("go", await create_toolkit(builtins=False))
    assert offers == [], "never for a context overflow"


def test_part_supported():
    png = {"type": "image", "mimeType": "image/png", "data": "AAAA"}
    assert part_supported("openai", png) and part_supported("anthropic", png)
    assert part_supported("openai", {"type": "text", "text": "x"})
    audio = {"type": "audio", "mimeType": "audio/wav", "data": "AAAA"}
    assert part_supported("openai", audio) and not part_supported("anthropic", audio)
    assert not part_supported("anthropic", {"type": "video", "mimeType": "video/mp4", "data": "AAAA"}), "an unknown kind"


async def test_plain_client_unchanged_without_a_harness():
    s = Script([say("ok")])
    c = create_in_process_client(model="m", generate=s.gen, system_prompt="SYS")
    res = await c.run("hi", await kit(tool("t", lambda a, ctx: ToolResult(output="x", is_error=False))))
    assert [m["role"] for m in s.reqs[0]["messages"]] == ["system", "user"]
    assert tool_names(s.reqs[0]) == ["t"] and res.messages[0]["content"] == "SYS"

async def test_parallel_tn_tool_calls_from_one_command(tmp_path):
    a1 = tool("a1", lambda a, c: ToolResult(output="one", is_error=False))
    a2 = tool("a2", lambda a, c: ToolResult(output="two", is_error=False))
    cmd = "tn-tool call a1 > o1.txt & tn-tool call a2 > o2.txt & wait; cat o1.txt o2.txt; rm -f o1.txt o2.txt"
    s = Script([bash("b1", cmd), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk(dir=str(tmp_path)))
    await c.run("go", await kit(a1, a2))
    assert tool_msg(s.reqs[1], "b1").startswith("onetwo\n[exit 0, ")
    await c.close()


async def test_bridge_failure_falls_back_to_the_keeptools_surface(monkeypatch, capsys):
    def boom(*a, **k):
        raise OSError("no fifo here")

    monkeypatch.setattr(fh, "start_bridge", boom)
    t = tool("hosttool", lambda a, c: ToolResult(output="x", is_error=False))
    s = Script([say("ok")])
    c = create_in_process_client(model="m", generate=s.gen, system_prompt="HOST").with_harness(mk())
    await c.run("go", await kit(t))
    assert sorted(tool_names(s.reqs[0])) == ["bash", "history", "hosttool"], "the host tools stay model tools"
    assert "no fifo here" in capsys.readouterr().err
    sysm = s.reqs[0]["messages"][0]["content"]
    assert sysm.endswith(fh.KEEP_TOOLS_ADAPTER_PROMPT) and "{transcript_path}" not in sysm
    await c.close()


async def test_keep_tools_keeps_the_032_surface():
    t = tool("hosttool", lambda a, c: ToolResult(output="x", is_error=False))
    s = Script([bash("b1", "echo hi"), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk(keep_tools=True))
    await c.run("go", await kit(t))
    assert sorted(tool_names(s.reqs[0])) == ["bash", "history", "hosttool"]
    assert tool_msg(s.reqs[1], "b1") == "hi\n", "the 0.32 bash result has no tail line"
    assert c.harnesses[0].bridge_dir() == ""
    await c.close()

async def test_resume_without_state_dir_points_at_the_current_transcript():
    from toolnexus.client import InMemoryConversationStore

    store = InMemoryConversationStore()
    paths, existed = [], []
    for _ in range(2):
        s = Script([say("ok")])

        def probe(req, s=s):
            m = re.search(r"(/\S+/transcript\.json)", req["messages"][0]["content"])
            paths.append(m.group(1))
            existed.append(os.path.exists(m.group(1)))
            return s.gen(req)

        c = attach(create_in_process_client(model="m", generate=probe, system_prompt="HOST", store=store), acknowledge_trusted=True)
        await c.ask("turn", await create_toolkit(builtins=False), id="conv-1")
        await c.close()  # the private state directory goes with the "process"
    assert len(paths) == 2 and paths[0] != paths[1], "the resumed run must name its own transcript"
    assert existed[1], "and it exists"


async def test_host_rewind_rebuilds_the_transcript_from_the_host_history(tmp_path):
    from toolnexus.client import InMemoryConversationStore

    store = InMemoryConversationStore()

    async def ask(prompt, reply):
        s = Script([say(reply)])
        c = create_in_process_client(model="m", generate=s.gen, system_prompt="HOST", store=store).with_harness(
            mk(state_dir=str(tmp_path)))
        await c.ask(prompt, await create_toolkit(builtins=False), id="conv-r")
        await c.close()
        return s

    await ask("FIRST-QUESTION", "first answer")
    await ask("SECOND-QUESTION", "second answer")
    msgs = await store.get("conv-r")
    cut = max(i for i, m in enumerate(msgs) if "SECOND-QUESTION" in str(m.get("content")))
    await store.save("conv-r", msgs[:cut])  # the host drops the second exchange
    s = await ask("THIRD-QUESTION", "third answer")
    sent = json.dumps(s.reqs[0]["messages"])
    assert "SECOND-QUESTION" not in sent and "second answer" not in sent, "a rewound turn must not come back"
    assert "FIRST-QUESTION" in sent and "THIRD-QUESTION" in sent


async def test_sequential_runs_reuse_the_host_state_dir_and_concurrent_runs_get_their_own(tmp_path):
    a = mk(state_dir=str(tmp_path))
    for prompt in ("first task", "second task"):
        s = Script([bash("c1", "echo hi"), say("done")])
        c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
        await c.run(prompt, await create_toolkit(builtins=False))
        assert transcript_path(s.reqs[0]) == str(tmp_path / "transcript.json")
        assert prompt in json.dumps(s.reqs[0]["messages"])
    # two runs at once on one adapter: separate directories under the state dir
    seen = []

    def step(req):
        seen.append(transcript_path(req))
        return bash("c1", "sleep 0.3")

    c1 = create_in_process_client(model="m", generate=Script([step, say("ok")]).gen).with_harness(a)
    c2 = create_in_process_client(model="m", generate=Script([step, say("ok")]).gen).with_harness(a)
    await asyncio.gather(c1.run("x", await create_toolkit(builtins=False)), c2.run("y", await create_toolkit(builtins=False)))
    assert len(set(seen)) == 2 and all(p.startswith(str(tmp_path)) and os.path.exists(p) for p in seen)
    a.close()


async def test_host_hooks_reach_tn_tool_under_every_layering():
    t = tool("gated", lambda a, c: ToolResult(output="ran", is_error=False))

    async def run_with(make):
        ids = []
        hooks = {"before_tool": lambda ev: ids.append(ev["id"])}
        s = Script([bash("b1", "tn-tool call gated"), say("ok")])
        c = make(s, hooks)
        await c.run("go", await kit(t))
        await c.close()
        return ids

    assert await run_with(lambda s, h: attach(create_in_process_client(model="m", generate=s.gen, hooks=h),
                                              acknowledge_trusted=True)) == ["b1", "b1.1"]
    assert await run_with(lambda s, h: create_in_process_client(model="m", generate=s.gen, hooks=h).with_harness(mk())) == ["b1", "b1.1"]
    assert await run_with(lambda s, h: create_in_process_client(
        model="m", generate=s.gen, hooks=h, harness_name="freehand", harness_config={"acknowledge_trusted": True})) == ["b1", "b1.1"]


async def test_large_args_take_the_file_fallback_and_parts_are_saved_as_blobs(tmp_path):
    seen = []

    def big(args, ctx):
        seen.append(len(args["blob"]))
        return ToolResult(output="big ok", is_error=False)

    def img(args, ctx):
        return ToolResult(output="caption", is_error=False, parts=[
            {"type": "image", "mimeType": "image/png", "data": base64.b64encode(PNG).decode(), "name": "p.png"}])

    cmd = "tn-tool call big '{\"blob\":\"" + "x" * 2000 + "\"}'; tn-tool call img"
    s = Script([bash("b1", cmd), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk(state_dir=str(tmp_path)))
    await c.run("go", await kit(tool("big", big), tool("img", img)))
    out = tool_msg(s.reqs[1], "b1")
    assert seen == [2000] and out.startswith("big okcaption\n[image saved: ") and "add it to transcript.json to view it]" in out
    assert list(tmp_path.rglob("blobs/*.png"))
    await c.close()


async def test_skills_are_listed_in_the_context_block_and_callable_through_tn_tool():
    tk = await create_toolkit(builtins=False, skills_dir=[str(EXAMPLES / "skills")])
    s = Script([bash("b1", "tn-tool call skill '{\"name\":\"hello-world\"}'"), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(mk())
    await c.run("go", tk)
    first = s.reqs[0]["messages"][1]["content"]
    assert "\n" + fh.SKILLS_HEADER + "\n- hello-world: " in first and "more tools are reachable from bash" in first
    assert "hello" in tool_msg(s.reqs[1], "b1").lower()
    await c.close()
    await tk.close()


async def test_tn_tool_after_close_exits_nonzero_promptly():
    a = mk()
    t = tool("x", lambda a, c: ToolResult(output="x", is_error=False))
    s = Script([bash("b1", "sleep 0.6; tn-tool list; echo rc=$?"), say("ok")])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    task = asyncio.ensure_future(c.run("go", await kit(t)))
    await asyncio.sleep(0.3)
    await asyncio.wait_for(c.close(), 10)
    await asyncio.wait_for(task, 20)
    out = tool_msg(s.reqs[1], "b1")
    assert "rc=" in out and "rc=0" not in out, out


async def test_streamed_meter_note(tmp_path):
    n = [0]
    seen = []

    def gen_stream(req, emit):
        n[0] += 1
        seen.append(copy.deepcopy(req["messages"]))
        if n[0] == 1:
            return {"tool_calls": [{"id": "c1", "name": "bash", "arguments": {"command": "echo hi"}}],
                    "usage": {"prompt_tokens": 100, "completion_tokens": 3}}
        emit({"type": "text", "delta": "ok"})
        return {"content": "ok", "usage": {"prompt_tokens": 120, "completion_tokens": 1}}

    c = create_in_process_client(model="m", generate_stream=gen_stream).with_harness(mk(state_dir=str(tmp_path)))
    async for _ in c.stream("go", await create_toolkit(builtins=False)):
        pass
    notes = [m["content"] for m in seen[1] if m["role"] == "user" and str(m["content"]).startswith("[harness] turn 1 | context 100 tokens")]
    assert len(notes) == 1 and "out 3" in notes[0]
    await c.close()

async def test_host_hooks_deny_through_client_harness_option_and_with_harness():
    ran = []
    t = tool("guarded", lambda a, c: (ran.append(1), ToolResult(output="ran", is_error=False))[1])

    def deny(ev):
        if ev["name"] == "guarded":
            return {"result": ToolResult(output="denied by host policy", is_error=True)}

    for how in ("harness=", "with_harness"):
        del ran[:]
        s = Script([bash("c1", 'tn-tool call guarded 2>&1; echo "rc=$?"'), say("done")])
        a = mk()
        if how == "with_harness":
            c = create_in_process_client(model="m", generate=s.gen, hooks={"before_tool": deny}).with_harness(a)
        else:
            c = create_in_process_client(model="m", generate=s.gen, hooks={"before_tool": deny}, harness=a)
        await c.run("go", await kit(t))
        await c.close()
        out = tool_msg(s.reqs[-1], "c1")
        assert "denied by host policy" in out and "rc=1" in out, f"{how}: the host before_tool must gate the bridged call: {out!r}"
        assert not ran, f"{how}: a denied tool ran"


async def test_host_hooks_are_per_client_for_one_adapter():
    ran = []
    t = tool("guarded", lambda a, c: (ran.append(1), ToolResult(output="ran", is_error=False))[1])

    def deny(ev):
        if ev["name"] == "guarded":
            return {"result": ToolResult(output="client A denies", is_error=True)}

    a = mk()
    sa = Script([bash("c1", 'tn-tool call guarded 2>&1; echo "rc=$?"'), say("done")])
    sb = Script([bash("c1", 'tn-tool call guarded 2>&1; echo "rc=$?"'), say("done")])
    ca = create_in_process_client(model="m", generate=sa.gen, hooks={"before_tool": deny}, harness=a)
    cb = create_in_process_client(model="m", generate=sb.gen).with_harness(a)  # layered last, no hooks
    for c in (ca, cb):
        await c.run("go", await kit(t))
    out_a, out_b = tool_msg(sa.reqs[-1], "c1"), tool_msg(sb.reqs[-1], "c1")
    assert "client A denies" in out_a and "rc=1" in out_a, f"client A's run must pass client A's hooks: {out_a!r}"
    assert out_b.startswith("ranrc=0\n"), f"client B's run must not pass client A's hooks: {out_b!r}"
    assert len(ran) == 1, "guarded runs once (client B only)"
    a.close()


async def test_model_tools_stay_model_tools_beside_bash_and_bash_history_are_ignored():
    tk = await kit()
    for n in ("write_plan", "other_a", "other_b"):
        tk.register(tool(n, lambda a, c, n=n: ToolResult(output=n + " ran", is_error=False), desc=n))
    s = Script([{"tool_calls": [{"id": "c1", "name": "write_plan", "arguments": {}}]}, bash("c2", "tn-tool list"), say("done")])
    a = mk(model_tools=["write_plan", "bash", "history", "missing"])
    c = create_in_process_client(model="m", generate=s.gen).with_harness(a)
    res = await c.run("go", tk)
    await c.close()
    assert res.status == "done"
    assert ",".join(sorted(tool_names(s.reqs[0]))) == "bash,write_plan"
    first = json.dumps(s.reqs[0]["messages"])
    assert "2 more tools are reachable from bash" in first, "the tools line counts only the bridged tools"
    assert tool_msg(s.reqs[-1], "c1") == "write_plan ran"
    listed = tool_msg(s.reqs[-1], "c2")
    assert "write_plan" not in listed and "other_a" in listed

"""Opt-in client styles: FreehandClient + CodeModeClient (hermetic, mock LLM, no network)."""
from __future__ import annotations

import asyncio
import json
import os
import shutil
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from toolnexus import Tool, ToolResult, create_client, create_toolkit
from toolnexus.harness import codemode as cm_mod
from toolnexus.harness import freehand as fh_mod
from toolnexus.harness.codemode import create_code_mode_client
from toolnexus.harness.freehand import create_freehand_client

needs_node = pytest.mark.skipif(shutil.which("node") is None, reason="node not installed")


def call(cid, name, args):
    return {"role": "assistant", "content": None, "tool_calls": [
        {"id": cid, "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]}


def say(t):
    return {"role": "assistant", "content": t}


class Mock:
    def __init__(self, steps):
        self.steps, self.reqs, self.sizes, self.i, self.lock = steps, [], [], 0, threading.Lock()
        outer = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                req = json.loads(body)
                with outer.lock:
                    n = outer.i
                    outer.i += 1
                    outer.reqs.append(req)
                    outer.sizes.append(len(body))
                msg = outer.steps[n](req)
                out = json.dumps({"choices": [{"message": msg, "finish_reason": "tool_calls" if msg.get("tool_calls") else "stop"}],
                                  "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.url = "http://127.0.0.1:%d" % self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


def opts(m, **o):
    return dict(base_url=m.url, style="openai", model="mock", api_key="YOUR_KEY_HERE", **o)


def tool_msgs(res):
    return [str(x["content"]).strip() for x in res.messages if x.get("role") == "tool"]


@pytest.fixture(autouse=True)
def reset_warned():
    fh_mod._adapter_warned = False
    fh_mod._hooks_warned = False
    cm_mod._warned = False
    yield


def req_tool_names(req):
    return [t["function"]["name"] for t in req.get("tools", [])]


# ---------------- freehand (the deprecated stand-alone client, now over the adapter) ----------------
async def test_freehand_exposes_bash_and_history_only(capsys):
    m = Mock([lambda r: say("done")])
    try:
        c = await create_freehand_client(acknowledge_trusted=True, **opts(m))
        res = await c.run("hi")
    finally:
        m.close()
        await c.close()
    assert res.status == "done"
    assert req_tool_names(m.reqs[0]) == ["bash", "history"]
    sysmsg = m.reqs[0]["messages"][0]
    assert sysmsg["role"] == "system"
    head = fh_mod.SYSTEM_PROMPT_WITH_HISTORY.split("{transcript_path}")[0]
    assert sysmsg["content"].startswith(head) and "{transcript_path}" not in sysmsg["content"]
    assert "transcript.json" in sysmsg["content"]
    bash = next(t for t in m.reqs[0]["tools"] if t["function"]["name"] == "bash")
    assert bash["function"]["parameters"]["required"] == ["command"]
    assert set(bash["function"]["parameters"]["properties"]) == {"command", "timeout_s"}


async def test_freehand_warning_once_and_acknowledge(capsys):
    a = await create_freehand_client(acknowledge_trusted=True, **opts(Mock([])))
    assert "trusted mode" not in capsys.readouterr().err
    b = await create_freehand_client(**opts(Mock([])))
    first = capsys.readouterr().err
    assert "trusted mode" in first and "freehand" in first
    c = await create_freehand_client(**opts(Mock([])))
    assert "trusted mode" not in capsys.readouterr().err
    for x in (a, b, c):
        await x.close()


async def test_freehand_bash_runs_and_reports_exit():
    c = await create_freehand_client(acknowledge_trusted=True, **opts(Mock([])))
    tk = c._client.harnesses[0].tools_for_run(c.toolkit)
    try:
        ok = await tk.execute("bash", {"command": "echo hi"})
        assert ok.output.startswith("hi\n\n[exit 0, ")
        bad = await tk.execute("bash", {"command": "echo x; exit 3"})
        assert bad.output.startswith("x\n\n[exit 3, ")
        slow = await tk.execute("bash", {"command": "sleep 5", "timeout_s": 1})
        assert slow.output == "[killed after 1s timeout]"
    finally:
        await c.close()


async def test_freehand_prune_shrinks_request_keeps_prefix_no_orphans():
    noisy = "yes noisy-build-log-line | head -n 400"
    m = Mock([
        lambda r: call("c1", "bash", {"command": noisy}),
        lambda r: call("c2", "bash", {"command": noisy}),
        lambda r: call("c3", "history", {"drop": ["c1", "c2"]}),
        lambda r: call("c4", "bash", {"command": "echo tail"}),
        lambda r: say("done"),
    ])
    try:
        c = await create_freehand_client(acknowledge_trusted=True, **opts(m))
        res = await c.run("go")
    finally:
        m.close()
        await c.close()
    assert res.status == "done"
    s = m.sizes
    # request 4 (index 3) is right after history ran (prune_every_turns=1): old outputs stubbed, so it is far smaller
    assert s[2] > 15000 and s[3] < s[2] / 3
    prefix = lambda r: (r["messages"][0], r.get("tools"))  # noqa: E731
    assert json.dumps(prefix(m.reqs[3]), sort_keys=True) == json.dumps(prefix(m.reqs[0]), sort_keys=True)
    after = m.reqs[3]["messages"]
    assert [x["content"] for x in after if x["role"] == "tool"][:2] == ["[pruned by model: call c1]", "[pruned by model: call c2]"]
    # every tool call still has its tool result (no orphans)
    for req in m.reqs:
        msgs = req["messages"]
        ids = {tc["id"] for x in msgs if x.get("tool_calls") for tc in x["tool_calls"]}
        got = {x["tool_call_id"] for x in msgs if x["role"] == "tool"}
        assert ids == got
    last = m.reqs[4]["messages"]
    assert [x for x in last if x["role"] == "tool"][-1]["content"].startswith("tail\n\n[exit 0, ")


async def test_freehand_no_prune_without_history_call():
    m = Mock([lambda r: call("c1", "bash", {"command": "echo a"}), lambda r: call("c2", "bash", {"command": "echo b"}),
              lambda r: say("done")])
    try:
        c = await create_freehand_client(acknowledge_trusted=True, **opts(m))
        await c.run("go")
    finally:
        m.close()
        await c.close()
    assert "[pruned by model" not in json.dumps(m.reqs[2])


async def test_default_client_unchanged():
    """create_client with no style: system prompt/hook/tools exactly as given; harness not imported by core."""
    import subprocess, sys
    out = subprocess.run([sys.executable, "-c", "import sys, toolnexus; print(any(k.startswith('toolnexus.harness') for k in sys.modules))"],
                         capture_output=True, text=True)
    assert out.stdout.strip() == "False"
    m = Mock([lambda r: say("ok")])
    try:
        tk = await create_toolkit(builtins=False)
        tk.register(Tool(name="t", description="d", input_schema={"type": "object", "properties": {}}, source="custom",
                         execute=lambda a, c=None: None))
        res = await create_client(**opts(m)).run("hi", tk)
    finally:
        m.close()
    assert res.status == "done"
    assert req_tool_names(m.reqs[0]) == ["t"]
    assert [x["role"] for x in m.reqs[0]["messages"]] == ["user"]


# ---------------- codemode ----------------
async def inner_toolkit():
    async def add(args, ctx=None):
        return ToolResult(output=str(args["a"] + args["b"]), is_error=False)

    async def boom(args, ctx=None):
        raise RuntimeError("kaboom")

    tk = await create_toolkit(builtins=False)
    return tk.register(
        Tool(name="add", description="add", input_schema={"type": "object", "properties": {"a": {"type": "number"}, "b": {"type": "number"}}},
             source="custom", execute=add),
        Tool(name="boom", description="boom", input_schema={"type": "object", "properties": {}}, source="custom", execute=boom))


@needs_node
async def test_codemode_exposes_only_repl_and_poll_and_fan_out():
    js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
    m = Mock([lambda r: call("c1", "REPL", {"code": js}), lambda r: say("done")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), acknowledge_trusted=True, **opts(m))
        res = await c.run("add")
    finally:
        m.close()
    assert req_tool_names(m.reqs[0]) == ["REPL", "Poll"]
    sysmsg = m.reqs[0]["messages"][0]["content"]
    assert sysmsg.endswith("Available tools: add, boom")
    assert tool_msgs(res) == ["sum 3,30"]
    # RPC calls ran concurrently: both requested before either reply is needed
    assert res.status == "done"


@needs_node
async def test_codemode_detach_and_poll():
    js = "await new Promise(r=>setTimeout(r,100));log('sum',await tools.add({a:2,b:3}))"
    m = Mock([lambda r: call("c1", "REPL", {"code": js, "detach": True}), lambda r: call("c2", "Poll", {}),
              lambda r: call("c3", "Poll", {}), lambda r: say("done")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), acknowledge_trusted=True, **opts(m))
        res = await c.run("go")
    finally:
        m.close()
    assert tool_msgs(res) == ["script 1 detached; call Poll", "script 1: sum 5", "(no pending events)"]


@needs_node
async def test_codemode_throwing_script_and_throwing_tool():
    m = Mock([lambda r: call("c1", "REPL", {"code": "log('before'); throw new Error('bad')"}),
              lambda r: call("c2", "REPL", {"code": "log(await tools.boom({}))"}),
              lambda r: call("c3", "REPL", {"code": "log(await tools.nope({}))"}),
              lambda r: say("done")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), acknowledge_trusted=True, **opts(m))
        res = await c.run("go")
    finally:
        m.close()
    out = tool_msgs(res)
    assert out[0] == "before\nerror: bad"
    assert out[1] == "error: kaboom"
    assert out[2].startswith("Unknown tool")


def pid_alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return True


@needs_node
async def test_codemode_hanging_script_times_out_and_child_killed():
    m = Mock([lambda r: say("unused")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), script_timeout=0.8, acknowledge_trusted=True, **opts(m))
        res = await c.toolkit.execute("REPL", {"code": "log(process.pid); await new Promise(()=>{})"})
    finally:
        m.close()
    lines = res.output.split("\n")
    assert lines[-1] == "error: script timed out"
    pid = int(lines[0])
    for _ in range(20):
        if not pid_alive(pid):
            break
        await asyncio.sleep(0.1)
    assert not pid_alive(pid), "node child survived the timeout"


@needs_node
async def test_codemode_hanging_detached_script_killed_on_poll():
    m = Mock([lambda r: say("unused")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), script_timeout=0.5, acknowledge_trusted=True, **opts(m))
        d = await c.toolkit.execute("REPL", {"code": "log(process.pid); await new Promise(()=>{})", "detach": True})
        assert d.output == "script 1 detached; call Poll"
        p = await c.toolkit.execute("Poll", {})
    finally:
        m.close()
    assert p.output.startswith("script 1: ") and p.output.endswith("error: script timed out")
    pid = int(p.output.split("\n")[0].split(": ")[1])
    await asyncio.sleep(0.2)
    assert not pid_alive(pid)


async def test_codemode_missing_runtime_error():
    with pytest.raises(RuntimeError, match="runtime 'no-such-node-binary' not found"):
        await create_code_mode_client(tools=await inner_toolkit(), node="no-such-node-binary", acknowledge_trusted=True,
                                      **opts(Mock([])))


@needs_node
async def test_codemode_warning_once_and_acknowledge(capsys):
    await create_code_mode_client(tools=await inner_toolkit(), acknowledge_trusted=True, **opts(Mock([])))
    assert capsys.readouterr().err == ""
    await create_code_mode_client(tools=await inner_toolkit(), **opts(Mock([])))
    assert "trusted mode" in capsys.readouterr().err
    await create_code_mode_client(tools=await inner_toolkit(), **opts(Mock([])))
    assert capsys.readouterr().err == ""


@needs_node
async def test_codemode_inner_calls_skip_hooks():
    seen = []
    m = Mock([lambda r: call("c1", "REPL", {"code": "log(await tools.add({a:1,b:1}))"}), lambda r: say("done")])
    try:
        c = await create_code_mode_client(tools=await inner_toolkit(), acknowledge_trusted=True,
                                          hooks={"before_tool": lambda ev: seen.append(ev["name"])}, **opts(m))
        await c.run("go")
    finally:
        m.close()
    # style owns the client wiring; an inner tools.add never reaches a tool hook
    assert "add" not in seen


@needs_node
async def test_codemode_promise_all_calls_are_truly_concurrent():
    """Two RPCs must be in flight at once: each waits for the other (serial handling deadlocks)."""
    arrived = []
    both = asyncio.Event()

    async def meet(args, ctx=None):
        arrived.append(1)
        if len(arrived) == 2:
            both.set()
        await asyncio.wait_for(both.wait(), timeout=3)
        return ToolResult(output="met", is_error=False)

    inner = await create_toolkit(builtins=False)
    inner.register(Tool(name="meet", description="m", input_schema={"type": "object", "properties": {}}, source="custom", execute=meet))
    c = await create_code_mode_client(tools=inner, acknowledge_trusted=True, **opts(Mock([])))
    res = await c.toolkit.execute("REPL", {"code": "log((await Promise.all([tools.meet({}),tools.meet({})])).join(','))"})
    assert res.output == "met,met"
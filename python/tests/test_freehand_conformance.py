"""Conformance of the freehand harness: every case of conformance/freehand/*.json, byte for byte
(OpenSpec freehand-minimal-default task 3.8). Go generates the fixtures; this port only reads them."""
from __future__ import annotations

import asyncio
import base64
import json
import os
import re
import subprocess
import tempfile
import threading
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import pytest

from toolnexus.adapters import to_anthropic, to_openai
from toolnexus.harness import freehand as fh
from toolnexus.harness import freehand_core as core
from toolnexus.harness.freehand_bridge import (
    TN_TOOL_SCRIPT,
    USAGE_LINE,
    Bridge,
    BridgeRun,
    ToolSet,
)
from toolnexus.harness.freehand_core import FreehandOptions, RunState
from toolnexus.seam import _RUN_INFO, RejectedEvent, RunInfo
from toolnexus.toolkit import create_toolkit
from toolnexus.types import Tool, ToolResult, pending

CONF = Path(__file__).resolve().parents[2] / "conformance" / "freehand"
COUNTS = {"prompts": 54, "context_block": 13, "bash_result": 46, "tn_tool": 64, "transcript": 61, "meter": 29}

DETAIL = re.compile(r"(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*")


def norm(v: Any) -> Any:
    """The fixtures hide the JSON parser's error text, which no two runtimes share (<DETAIL>)."""
    if isinstance(v, str):
        def sub(m: "re.Match[str]") -> str:
            s = m.group(0)
            if s.endswith("not a JSON object"):
                return s
            return s[: s.index(": ") + 2] + "<DETAIL>"

        return DETAIL.sub(sub, v)
    if isinstance(v, list):
        return [norm(x) for x in v]
    if isinstance(v, dict):
        return {k: norm(x) for k, x in v.items()}
    return v


def load(name: str) -> list[dict]:
    doc = json.loads((CONF / (name + ".json")).read_text(encoding="utf-8"))
    assert doc["file"] == name + ".json"
    assert len(doc["cases"]) == COUNTS[name], "%s: expected %d cases" % (name, COUNTS[name])
    return doc["cases"]


def rt(v: Any) -> Any:
    return json.loads(json.dumps(v))


def stub_adapter(**opts: Any) -> fh.Freehand:
    """An adapter shell for the pure functions (no shell lookup, nothing started)."""
    a = object.__new__(fh.Freehand)
    a.o = FreehandOptions(**opts)
    a.options = a.o
    a.shell = ["bash", "-lc"]
    return a


def conf_options(m: dict) -> dict:
    return {"keep_tools": bool(m.get("keepTools")), "hide_other_builtins": bool(m.get("hideOtherBuiltins")),
            "keep_history_tool": bool(m.get("keepHistoryTool")), "prompt": m.get("prompt", ""),
            "prompt_mode": m.get("promptMode") or ""}


def conf_date(s: str) -> datetime:
    return datetime.strptime(s or "2026-01-02", "%Y-%m-%d") + timedelta(hours=12)


class Pin:
    """Pins the clock, the OS name and the git root of freehand_core for one case."""

    def __init__(self, osn: str, now: datetime, git_root: str) -> None:
        self.new = (lambda: now, osn, lambda _d: git_root)

    def __enter__(self) -> None:
        self.old = (core.now_func, core.os_name, core.git_root_func)
        core.now_func, core.os_name, core.git_root_func = self.new

    def __exit__(self, *a: Any) -> None:
        core.now_func, core.os_name, core.git_root_func = self.old


# ------------------------------------------------------------------------------------------ prompts
def run_prompts(op: str, inp: dict) -> Any:
    if op == "const":
        consts = {
            "SystemPrompt": core.SYSTEM_PROMPT, "SystemPromptWithHistory": core.SYSTEM_PROMPT_WITH_HISTORY,
            "HistorySentence": core.HISTORY_SENTENCE, "KeepToolsPrompt": core.KEEP_TOOLS_PROMPT,
            "KeepToolsAdapterPrompt": core.KEEP_TOOLS_ADAPTER_PROMPT, "BashDescription": core.BASH_DESCRIPTION,
            "SkillsHeader": core.SKILLS_HEADER, "AttachmentsHeader": core.ATTACHMENTS_HEADER,
            "TranscriptPlaceholder": core.TRANSCRIPT_PLACEHOLDER, "HooksNotice": core.HOOKS_NOTICE,
            "BashLegacyDescription": fh.bash_tool("", ["sh"]).description,
        }
        return consts[inp["name"]]
    if op == "tools_line":
        return core.tools_line(inp["n"], inp.get("servers") or [])
    if op == "core_text":
        return stub_adapter(**conf_options(inp)).core_text()
    if op == "compose":
        o = conf_options(inp["options"])
        a = stub_adapter(**o)
        system = a.prompt(inp["base"])
        path = inp.get("transcriptPath") or ""
        if path and not o["keep_tools"]:
            system = system.replace(core.TRANSCRIPT_PLACEHOLDER, path)
        return system
    if op == "swap_core":
        return core.swap_core(inp["system"], inp["core"], inp["repl"], inp["mode"])
    if op == "tool_definition":
        name = inp["name"]
        if name == "bash":
            t = stub_adapter()._bash_tool(None, None)
        elif name == "history":
            t = fh.History(4, None).tool()
        else:
            t = fh.bash_tool("", ["bash", "-lc"])
        return {"name": t.name, "description": t.description, "inputSchema": rt(t.input_schema),
                "openai": rt(to_openai([t])[0]), "anthropic": rt(to_anthropic([t])[0])}
    if op == "history_tool":
        t = fh.History(4, None).tool()
        res = asyncio.run(t.execute(inp.get("args") or {}, None))
        return {"output": res.output, "isError": res.is_error, "metadata": rt(res.metadata)}
    if op == "history_stub":
        return fh._stub_text(inp["id"])
    raise AssertionError("unknown op " + op)


def run_context(inp: dict) -> Any:
    now = conf_date(inp.get("date", ""))
    with Pin(inp.get("os", ""), now, inp.get("gitRoot", "")):
        a = stub_adapter(dir=inp["cwd"])
        a.shell = [inp["shell"]]
        st = RunState(a, inp["stateDir"], "openai", now)
        st.info = ctx_info(inp)
        return st.context_block(inp.get("attachments") or [])


def ctx_info(c: dict) -> core.CtxInfo:
    return core.CtxInfo(skills=core.skill_lines(c.get("skills") or []), bridged=c.get("bridgedTools", 0),
                        servers=list(c.get("servers") or []))


# ------------------------------------------------------------------------------------------ bash
ELAPSED = re.compile(r"\[exit (-?\d+), \d+\.\ds\]$")


def run_bash(op: str, inp: dict) -> Any:
    if op == "result":
        a = stub_adapter(tool_output_max_chars=inp.get("toolOutputMaxChars", 0))
        out = inp.get("output", "")
        r = inp.get("outputRepeat")
        if r:
            out = r["text"] * r["count"] + r.get("suffix", "")
        ms = inp.get("elapsedMs", 0)
        elapsed = ms // 1000 + (ms % 1000) * 1_000_000 / 1e9  # Duration.Seconds()
        return core.bash_result(out, a.max_chars(), inp.get("outputFile", ""), inp.get("timedOut", False),
                                inp.get("timeoutSeconds", 0), inp.get("exitCode", 0), elapsed)
    if op == "output_file":
        d = tempfile.mkdtemp(prefix="fh-conf-out-")
        try:
            st = RunState(stub_adapter(), d, "openai", datetime.now())
            out = []
            for turn in inp["turns"]:
                st.meta["calls"] = turn
                out.append(os.path.relpath(st.save_output("x"), d))
            return out
        finally:
            import shutil

            shutil.rmtree(d, ignore_errors=True)
    if op == "run":
        a = stub_adapter(tool_output_max_chars=inp.get("toolOutputMaxChars", 0), default_timeout_s=inp.get("defaultTimeoutS", 0))
        a.shell = ["sh", "-c"]
        res = asyncio.run(a._bash_tool(None, None).execute(inp.get("args") or {}, None))
        return {"output": ELAPSED.sub(r"[exit \1, <S>s]", res.output), "isError": res.is_error}
    raise AssertionError("unknown op " + op)


# ------------------------------------------------------------------------------------------ tn-tool
def conf_tool(m: dict) -> Tool:
    res = m.get("result") or {}

    async def execute(args: dict, ctx: Any = None) -> ToolResult:
        if res.get("panic"):
            raise RuntimeError("boom")
        if res.get("pending"):
            return pending(kind="approval", prompt="Need approval", id="req-1")
        out = ToolResult(output=res.get("output", ""), is_error=bool(res.get("isError")))
        if res.get("echoArgs"):
            out.output = core.compact_json(args)
        if res.get("echoCallId"):
            out.output = ctx.call_id
        if res.get("parts"):
            out.parts = [{"type": p["type"], "mimeType": p.get("mimeType"), "data": p.get("dataBase64"), "name": p.get("name")}
                         for p in res["parts"]]
        return out

    return Tool(name=m["name"], description=m.get("description", ""), input_schema=m.get("inputSchema"),
                source=m.get("source") or "custom", execute=execute)


def conf_hooks(h: dict | None) -> Any:
    if h is None:
        return None
    hooks: dict[str, Any] = {}
    bt = h.get("beforeTool")
    if bt is not None:
        def before_tool(ev: dict) -> Any:
            if bt.get("error"):
                raise RuntimeError(bt["error"])
            if bt.get("describe"):
                return {"result": ToolResult(output="BeforeTool name=%s id=%s parent=%s args=%s" % (
                    ev["name"], ev["id"], ev["parent_id"], core.compact_json(ev["args"])), is_error=False)}
            if bt.get("result"):
                return {"result": ToolResult(output=bt["result"].get("output", ""), is_error=bool(bt["result"].get("isError")))}
            if bt.get("args") is not None:
                return {"args": bt["args"]}
            return None

        hooks["before_tool"] = before_tool
    at = h.get("afterTool")
    if at is not None:
        def after_tool(ev: dict) -> Any:
            if at.get("error"):
                raise RuntimeError(at["error"])
            if at.get("output"):
                return {"result": ToolResult(output=at["output"], is_error=False)}
            return None

        hooks["after_tool"] = after_tool
    return hooks


RUN_TOKEN = "abcdef01"


async def conf_dispatch(inp: dict) -> Any:
    tk = await create_toolkit(builtins=False)
    tools = [conf_tool(m) for m in inp.get("tools") or []]
    tk.register(*tools)
    state = os.path.normpath(tempfile.mkdtemp(prefix="fh-conf-state-"))
    try:
        st = RunState(stub_adapter(), state, "openai", datetime.now())
        hooks = conf_hooks(inp.get("hooks"))
        b = Bridge(state, lambda _info: hooks)
        b.runs[RUN_TOKEN] = BridgeRun(info=None, set=ToolSet(tk, tools), parent=inp["parent"],
                                      loop=asyncio.get_running_loop(), save=st.save_tool_parts)
        if inp.get("bridgeClosed"):
            b.closing.set()
        body = inp.get("bodyRaw") or ""
        if not body:
            req = inp["request"]
            run = req.get("run") or RUN_TOKEN
            body = '{"op":"%s","parent":"%s","run":"%s"' % (req["op"], inp["parent"], run)
            body += ',"name":"%s"' % req.get("name", "")
            if isinstance(req.get("args"), str):
                body += ',"args":' + req["args"]
            body += "}"
        _run, status, out = await asyncio.to_thread(b.dispatch, body.encode("utf-8"))
    finally:
        import shutil

        shutil.rmtree(state, ignore_errors=True)
    code, stream = 0, "stdout"
    if status == "ok":
        pass
    elif status == "err":
        code = 1
    elif status.startswith("exit "):
        code, stream = int(status[5:]), "stderr"
    return norm({"status": status, "exitCode": code, "stream": stream, "output": out.replace(state, "{STATE}")})


def conf_script_run(inp: dict) -> Any:
    d = tempfile.mkdtemp(prefix="fh-conf-sh-")
    try:
        script = os.path.join(d, "tn-tool")
        with open(script, "w", encoding="utf-8", newline="") as f:
            f.write(TN_TOOL_SCRIPT)
        os.chmod(script, 0o700)
        bridge_dir = os.path.join(d, "bridge")
        os.mkdir(bridge_dir, 0o700)
        env = {"PATH": os.environ["PATH"]}
        kind = inp.get("bridge")
        if kind == "fifo":
            os.mkfifo(os.path.join(bridge_dir, "req"), 0o600)
            env["TOOLNEXUS_BRIDGE"] = bridge_dir
        elif kind == "nofifo":
            env["TOOLNEXUS_BRIDGE"] = bridge_dir
        p = subprocess.run(["sh", script, *(inp.get("args") or [])], env=env, capture_output=True, timeout=30)
        return {"exitCode": p.returncode, "stdout": p.stdout.decode(), "stderr": p.stderr.decode()}
    finally:
        import shutil

        shutil.rmtree(d, ignore_errors=True)


def run_tn(op: str, inp: dict) -> Any:
    if op == "script":
        return TN_TOOL_SCRIPT
    if op == "usage":
        return USAGE_LINE
    if op == "list_desc":
        return core.list_desc(inp.get("description", ""))
    if op == "dispatch":
        return asyncio.run(conf_dispatch(inp))
    if op == "script_run":
        return conf_script_run(inp)
    raise AssertionError("unknown op " + op)


# ------------------------------------------------------------------------------------------ sessions
def run_session(inp: dict) -> Any:
    import shutil

    c = inp.get("context") or {}
    with Pin(c.get("os", ""), conf_date(c.get("date", "")), c.get("gitRoot", "")):
        cwd = os.path.normpath(tempfile.mkdtemp(prefix="fh-conf-cwd-"))
        state = os.path.normpath(tempfile.mkdtemp(prefix="fh-conf-state-"))
        try:
            return _session(inp, cwd, state)
        finally:
            _RUN_INFO.set(None)  # do not leak the scripted run into the next test's context
            core.now_func = datetime.now
            shutil.rmtree(cwd, ignore_errors=True)
            shutil.rmtree(state, ignore_errors=True)


def _session(inp: dict, cwd: str, state: str) -> Any:
    def subst(v: Any) -> Any:
        return json.loads(json.dumps(v).replace("{CWD}", json.dumps(cwd)[1:-1]).replace("{STATE}", json.dumps(state)[1:-1]))

    def unsubst(v: Any) -> Any:
        return json.loads(json.dumps(v).replace(json.dumps(cwd)[1:-1], "{CWD}").replace(json.dumps(state)[1:-1], "{STATE}"))

    inp = subst(inp)
    for name, v in (inp.get("files") or {}).items():
        with open(os.path.join(cwd, name), "wb") as f:
            f.write(base64.b64decode(v["base64"]))
    style = inp.get("style") or "openai"
    ov = inp.get("options") or {}
    cur_cost: list = [None]
    edits: list = []

    def on_edit(e: core.TranscriptEdit) -> None:
        edits.append({"turn": e.turn, "when": e.when, "itemsBefore": e.items_before, "itemsAfter": e.items_after,
                      "result": e.result, "reason": e.reason})

    o = FreehandOptions(state_dir=state, dir=cwd, no_meter=bool(ov.get("noMeter")), context_window=ov.get("contextWindow", 0),
                        image_max_bytes=ov.get("imageMaxBytes", 0), keep_history_tool=bool(ov.get("keepHistoryTool")),
                        on_transcript_edit=on_edit, acknowledge_trusted=True,
                        cost=(lambda _u: cur_cost[0]) if ov.get("cost") else None)
    a = fh.Freehand(o, _notice=False)
    a.shell = [(inp.get("context") or {}).get("shell") or "bash", "-lc"]
    hooks = a.transcript_hooks()
    t0 = conf_date((inp.get("context") or {}).get("date", ""))

    def attach() -> tuple[RunInfo, RunState]:
        info = RunInfo(id="run-%d" % threading.get_ident() + "-%d" % len(a.runs) + "-%d" % id(object()), style=style)
        _RUN_INFO.set(info)
        st = a.attach_run(info, None, None, False)
        assert st is not None
        st.info = ctx_info(inp.get("context") or {})
        st.start = t0
        return info, st

    info, st = attach()
    results: list = []
    lines: list = []
    for step in inp.get("steps") or []:
        edits.clear()
        res: dict[str, Any] = {}
        ms = step.get("elapsedMs", 0)
        core.now_func = (lambda ms=ms: t0 + timedelta(milliseconds=ms))
        do = step["do"]
        if do == "sync":
            ev = {"messages": step.get("messages"), "turn": step.get("turn", 0)}
            if step.get("when") == "after-round":
                hooks["after_round"](ev)
            else:
                out = hooks["before_llm"](ev)
                if out is not None:
                    res["send"] = rt(out["send"])
        elif do == "usage":
            u = step["usage"]
            cur_cost[0] = step.get("cost")
            hooks["after_llm"]({"model": "m", "usage": {
                "prompt_tokens": u.get("prompt", 0), "completion_tokens": u.get("completion", 0),
                "cache_read_tokens": u.get("cacheRead", 0), "cache_write_tokens": u.get("cacheWrite", 0)}})
            line = st.pending.line if st.pending is not None else ""
            res["line"] = line
            lines.append(line)
        elif do == "edit":
            f = step.get("file")
            raw = f if isinstance(f, str) else json.dumps(f, indent=2, ensure_ascii=False)
            with open(os.path.join(state, "transcript.json"), "wb") as fo:
                fo.write(raw.encode("utf-8"))
        elif do == "rejected":
            out = a.on_rejected(RejectedEvent(turn=0, status=step.get("status", 0), body=step.get("body", ""), messages=[]))
            res["retried"] = out is not None
            if out is not None:
                res["send"] = rt(out["send"])
        elif do == "newrun":
            a._end_run(info.id, st)
            info, st = attach()
        else:
            raise AssertionError("unknown step " + do)
        tpath = os.path.join(state, "transcript.json")
        if os.path.exists(tpath):
            try:
                with open(tpath, "rb") as fo:
                    res["items"] = json.loads(fo.read().decode("utf-8")).get("items")
            except ValueError:
                res["items"] = "<not JSON>"
        bdir = os.path.join(state, "blobs")
        if os.path.isdir(bdir):
            blobs = [{"name": n, "bytes": os.path.getsize(os.path.join(bdir, n))} for n in sorted(os.listdir(bdir))
                     if os.path.isfile(os.path.join(bdir, n))]
            if blobs:
                res["blobs"] = blobs
        if edits:
            res["edits"] = list(edits)
        results.append(unsubst(norm(rt(res))))
    a._end_run(info.id, st)
    return lines if inp.get("project") == "lines" else results


def run_keep_meter(inp: dict) -> Any:
    cost = None
    if isinstance(inp.get("cost"), (int, float)):
        c = inp["cost"]
        cost = lambda _u: c  # noqa: E731
    elif inp.get("costUnknown"):
        cost = lambda _u: None  # noqa: E731
    m = fh._Meter(cost)
    ev = inp.get("event")
    if ev is not None:
        m.observe({"event": "llm", "status": "ok", "prompt_tokens": ev.get("prompt", 0),
                   "completion_tokens": ev.get("completion", 0), "cache_read_tokens": ev.get("cacheRead", 0),
                   "cache_write_tokens": ev.get("cacheWrite", 0), "cache_hit_share": ev.get("cacheHitShare", 0)})
    return m.line()


def _drive(name: str, c: dict) -> Any:
    inp = c.get("input") or {}
    if name == "prompts":
        return run_prompts(c["op"], inp)
    if name == "context_block":
        return run_context(inp)
    if name == "bash_result":
        return run_bash(c["op"], inp)
    if name == "tn_tool":
        return run_tn(c["op"], inp)
    if name == "transcript":
        return run_session(inp)
    if c.get("op") == "keeptools_line":
        return run_keep_meter(inp)
    return run_session(inp)


def _cases() -> list:
    out = []
    for name in COUNTS:
        for i, c in enumerate(json.loads((CONF / (name + ".json")).read_text(encoding="utf-8"))["cases"]):
            out.append(pytest.param(name, i, id="%s/%s" % (name, c["name"])))
    return out


@pytest.mark.parametrize("name", list(COUNTS))
def test_fixture_file_case_counts(name: str) -> None:
    assert len(load(name)) == COUNTS[name]


@pytest.mark.parametrize("name,idx", _cases())
def test_conformance_case(name: str, idx: int) -> None:
    c = json.loads((CONF / (name + ".json")).read_text(encoding="utf-8"))["cases"][idx]
    got = rt(_drive(name, c))
    assert got == c["expected"]

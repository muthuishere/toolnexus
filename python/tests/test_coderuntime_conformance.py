"""Replay conformance/code-runtime/cases/*.json (protocol v1) against the driver this port
embeds, over a raw JSON-lines host written in Python (a port of run.mjs' matcher and step
player), on node and bun when present. Each case starts a fresh driver child."""
from __future__ import annotations

import asyncio
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

import toolnexus.coderuntime as cr
from toolnexus.coderuntime import ledger

CASES_DIR = Path(__file__).resolve().parents[2] / "conformance" / "code-runtime" / "cases"
CASES = sorted(CASES_DIR.glob("*.json")) if CASES_DIR.is_dir() else []
MISSING = object()


def _js_type(v):
    if v is MISSING:
        return "undefined"
    if isinstance(v, bool):
        return "boolean"
    if isinstance(v, (int, float)):
        return "number"
    if isinstance(v, str):
        return "string"
    return "object"


def _norm(v):
    if isinstance(v, float) and v == int(v):
        return int(v)
    if isinstance(v, list):
        return [_norm(x) for x in v]
    if isinstance(v, dict):
        return {k: _norm(x) for k, x in v.items()}
    return v


def match(exp, act, path="$"):
    """Subset match with run.mjs semantics: objects match when every expected key matches,
    arrays element-wise with equal length; operators $any, $absent, $re, $type."""
    if isinstance(exp, dict):
        if "$any" in exp:
            return path + ": expected a value" if act is MISSING else None
        if "$absent" in exp:
            return None if act is MISSING else "%s: expected absent, got %s" % (path, json.dumps(act))
        if "$re" in exp:
            return None if isinstance(act, str) and re.search(exp["$re"], act) else "%s: %s !~ /%s/" % (path, json.dumps(act), exp["$re"])
        if "$type" in exp:
            return None if _js_type(act) == exp["$type"] else "%s: type %s != %s" % (path, _js_type(act), exp["$type"])
        if act is None or act is MISSING or isinstance(act, (str, bool, int, float)):
            return "%s: expected object, got %s" % (path, json.dumps(None if act is MISSING else act))
        for k in exp:
            sub = act.get(k, MISSING) if isinstance(act, dict) else MISSING
            e = match(exp[k], sub, path + "." + k)
            if e:
                return e
        return None
    if isinstance(exp, list):
        if not isinstance(act, list) or len(act) != len(exp):
            return "%s: expected array of %d, got %s" % (path, len(exp), json.dumps(act))
        for i, x in enumerate(exp):
            e = match(x, act[i], "%s[%d]" % (path, i))
            if e:
                return e
        return None
    if act is MISSING:
        return "%s: expected %s, got undefined" % (path, json.dumps(exp))
    same = json.dumps(_norm(exp), sort_keys=True) == json.dumps(_norm(act), sort_keys=True)
    return None if same else "%s: expected %s, got %s" % (path, json.dumps(exp), json.dumps(act))


class RawHost:
    def __init__(self, engine_path, driver, stubs):
        self.engine_path, self.driver, self.stubs = engine_path, driver, stubs or {}
        self.calls, self.logs, self.waits, self.id, self.exited = [], [], {}, 1, False

    async def start(self):
        self.p = await asyncio.create_subprocess_exec(
            self.engine_path, self.driver, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, limit=1 << 26)
        self.reader = asyncio.ensure_future(self._read())
        asyncio.ensure_future(self._watch_exit())

    async def _watch_exit(self):
        await self.p.wait()
        self.exited = True

    def _write(self, msg):
        self.p.stdin.write((json.dumps(msg) + "\n").encode())

    async def _read(self):
        while True:
            line = await self.p.stdout.readline()
            if not line:
                return
            m = json.loads(line)
            if "call" in m:
                self._on_call(m["call"])
            elif "log" in m:
                self.logs.append(m["log"])
            elif "id" in m and m["id"] in self.waits:
                self.waits.pop(m["id"]).set_result(m)

    def _on_call(self, c):
        self.calls.append(c)
        st = self.stubs.get(c["name"]) or {"echo": True}

        def reply():
            if self.exited:
                return
            if "error" in st:
                msg = {"id": c["id"], "ok": False, "error": st["error"]}
            elif st.get("echo"):
                msg = {"id": c["id"], "ok": True, "result": c.get("args")}
            elif "format" in st:
                msg = {"id": c["id"], "ok": True, "result": re.sub(r"\{(\w+)\}", lambda m: str((c.get("args") or {}).get(m.group(1))), st["format"])}
            else:
                msg = {"id": c["id"], "ok": True, "result": st.get("result")}
            try:
                self._write({"callResult": msg})
            except Exception:  # noqa: BLE001
                pass

        if st.get("delay_ms"):
            asyncio.get_running_loop().call_later(st["delay_ms"] / 1000, reply)
        else:
            reply()

    def send(self, method, params, ms=4000):
        rid = self.id
        self.id += 1
        fut = asyncio.get_running_loop().create_future()
        self.waits[rid] = fut
        self._write({"id": rid, "method": method, "params": params})

        async def go():
            try:
                return await asyncio.wait_for(fut, ms / 1000)
            except asyncio.TimeoutError:
                self.waits.pop(rid, None)
                return {"noReply": True}

        return asyncio.ensure_future(go())


FAKE_HOST = """
import subprocess, sys, time
p = subprocess.Popen([sys.argv[1], sys.argv[2]], stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
print(p.pid, flush=True)
time.sleep(3600)
"""


async def play_orphan(engine_path, driver):
    host = subprocess.Popen([sys.executable, "-c", FAKE_HOST, engine_path, driver], stdout=subprocess.PIPE, text=True)
    pid = int(host.stdout.readline().strip())
    await asyncio.sleep(0.4)
    host.kill()
    host.wait()
    await asyncio.sleep(1.5)
    if ledger.pid_alive(pid):
        ledger.force_kill(pid)
        return "driver child %d survived its host being killed" % pid
    return None


async def play(kase, engine_path, driver):
    if kase.get("kind") == "orphan":
        return await play_orphan(engine_path, driver)
    h = RawHost(engine_path, driver, kase.get("stubs"))
    await h.start()
    bg = {}
    try:
        if kase.get("setup") is not False:
            await h.send("create", {"operations": kase.get("ops") or [], "limits": kase.get("limits")})
            for s in kase.get("sessions") or ["s1"]:
                await h.send("session.open", {"session": s})
        for n, st in enumerate(kase["steps"]):
            at = "step %d%s: " % (n + 1, " (%s)" % st["label"] if st.get("label") else "")
            if "req" in st:
                p = h.send(st["req"]["method"], st["req"].get("params"), st.get("timeout_ms", 4000))
                if st.get("async"):
                    bg[st["async"]] = p
                    continue
                r = await p
                if st.get("expect_no_reply"):
                    if not r.get("noReply"):
                        return at + "expected no reply, got " + json.dumps(r)
                    continue
                if r.get("noReply"):
                    return at + "no reply within %sms" % st.get("timeout_ms", 4000)
                e = match(st.get("expect"), r)
                if e:
                    return at + e + "  reply=" + json.dumps(r)[:300]
            elif "await" in st:
                r = await bg[st["await"]]
                if r.get("noReply"):
                    return at + "no reply"
                e = match(st.get("expect"), r)
                if e:
                    return at + e + "  reply=" + json.dumps(r)[:300]
            elif "sleep_ms" in st:
                await asyncio.sleep(st["sleep_ms"] / 1000)
            elif "expect_calls_include" in st:
                for c in st["expect_calls_include"]:
                    if not any(match(c, x) is None for x in h.calls):
                        return at + "no call matches %s; calls=%s" % (json.dumps(c), json.dumps(h.calls))
            elif "expect_calls_exclude" in st:
                for c in st["expect_calls_exclude"]:
                    if any(match(c, x) is None for x in h.calls):
                        return at + "unexpected call " + json.dumps(c)
            elif "expect_calls" in st:
                e = match(st["expect_calls"], h.calls)
                if e:
                    return at + e
            elif "expect_logs" in st:
                e = match(st["expect_logs"], h.logs)
                if e:
                    return at + e
            elif "expect_logs_include" in st:
                for l in st["expect_logs_include"]:
                    if l not in h.logs:
                        return at + "log %s missing; logs=%s" % (json.dumps(l), json.dumps(h.logs))
            elif "expect_logs_exclude" in st:
                for l in st["expect_logs_exclude"]:
                    if l in h.logs:
                        return at + "unexpected log " + json.dumps(l)
            elif st.get("stdin_close"):
                h.p.stdin.close()
                await asyncio.sleep(st.get("exit_within_ms", 1500) / 1000)
                if not h.exited:
                    return at + "driver still running after stdin closed"
            else:
                return at + "unknown step " + json.dumps(list(st))
        return None
    finally:
        try:
            h.p.kill()
        except ProcessLookupError:
            pass
        await h.p.wait()
        h.reader.cancel()


def test_cases_present():
    assert len(CASES) == 42, "expected the 42 shared conformance cases"


@pytest.mark.parametrize("engine", ["node", "bun"])
@pytest.mark.parametrize("case", CASES, ids=[c.stem for c in CASES])
async def test_conformance_case(engine, case, tmp_path):
    if shutil.which(engine) is None:
        pytest.skip("%s not installed" % engine)
    try:
        eng = cr.resolve_engine(engine, cr.Config())
    except cr.RuntimeUnavailableError as e:
        pytest.skip(str(e))
    driver = cr.ensure_driver(str(tmp_path))
    kase = json.loads(case.read_text())
    err = await play(kase, eng.path, driver)
    assert err is None, "%s - %s\n%s" % (case.stem, kase["name"], err)

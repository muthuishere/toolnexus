"""Code runtime (SPEC 8D, protocol v1) and process ledger: hermetic, node and bun when present.
Ports golang/coderuntime/{coderuntime,ledger}_test.go."""
from __future__ import annotations

import asyncio
import hashlib
import io
import json
import os
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

import toolnexus.coderuntime as cr
from toolnexus.coderuntime import ledger
from toolnexus.coderuntime.__main__ import main as procs_main

CANON = Path(__file__).resolve().parents[2] / "conformance" / "code-runtime" / "driver.mjs"
ENGINES = ["node", "bun"]


@pytest.fixture(autouse=True)
def isolated_state(tmp_path, monkeypatch):
    """The creation-time sweep must never see this machine's real ledger."""
    monkeypatch.setenv("TOOLNEXUS_STATE_DIR", str(tmp_path / "default-state"))


def engine(request):
    name = request.param
    if shutil.which(name) is None:
        pytest.skip("%s not installed" % name)
    return name


@pytest.fixture(params=ENGINES)
def eng(request):
    return engine(request)


def new_rt(name, tmp_path, **kw):
    cfg = cr.Config(state_dir=str(tmp_path / "state"), **kw)
    try:
        return cr.new(name, cfg), cfg
    except cr.RuntimeUnavailableError as e:
        if e.reason != "missing":
            pytest.skip("engine unusable here: %s" % e)
        raise


def std_ops(calls=None):
    calls = calls if calls is not None else []

    async def echo(c, a):
        calls.append(c)
        return a

    async def read(c, a):
        calls.append(c)
        return "content:" + str(a.get("path"))

    async def slow(c, a):
        calls.append(c)
        await asyncio.sleep(1.2)
        return "late"

    async def ask(c, a):
        calls.append(c)
        await asyncio.sleep(0.7)
        return "answer"

    def fail(c, a):
        calls.append(c)
        raise RuntimeError("boom")

    return [cr.Operation("echo", echo), cr.Operation("read", read), cr.Operation("slow", slow),
            cr.Operation("ask", ask, waiting=True), cr.Operation("fail", fail)]


# ---------------------------------------------------------------- creation-time checks
def test_runtime_unavailable():
    def missing(_n):
        raise FileNotFoundError("not on PATH")

    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        cr.new("bun", cr.Config(look_path=missing))
    assert ei.value.runtime == "bun" and ei.value.reason == "missing"
    old = cr.Config(look_path=lambda s: "/x/" + s, exec=lambda *a: b"v16.20.0\n")
    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        cr.new("node", old)
    e = ei.value
    assert (e.reason, e.version, e.min) == ("too-old", "16.20.0", cr.MIN_VERSIONS["node"])
    assert "below the minimum" in str(e)

    def segfault(*a):
        raise RuntimeError("segfault")

    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        cr.new("node", cr.Config(look_path=lambda s: "/x/" + s, exec=segfault))
    assert ei.value.reason == "broken"
    bun_only = cr.Config(
        look_path=lambda s: "/x/bun" if s == "bun" else (_ for _ in ()).throw(FileNotFoundError("no " + s)),
        exec=lambda *a: b"1.9.9\n")
    rt = cr.new("auto", bun_only)
    assert (rt.name, rt.version) == ("bun", "1.9.9")
    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        cr.new("auto", cr.Config(look_path=missing))
    assert "node" in str(ei.value) and "bun" in str(ei.value)
    with pytest.raises(ValueError, match="unknown runtime"):
        cr.new("deno")
    with pytest.raises(cr.RuntimeUnavailableError) as ei:
        cr.new("", cr.Config(look_path=missing))
    assert ei.value.runtime == "auto"


def test_version_floor_is_documented_minimums():
    assert cr.MIN_VERSIONS == {"node": "18.0.0", "bun": "1.3.14"}
    assert cr.parse_version("v26.7.0") == (26, 7, 0) and cr.parse_version("1.4.3") == (1, 4, 3)
    assert cr.parse_version("bun 1.2 (abc)") == (1, 2, 0) and cr.parse_version("garbage") is None


def test_driver_is_byte_identical_to_canonical():
    emb = cr.driver_source()
    assert hashlib.sha256(emb).hexdigest() == cr.driver_sha256()
    if CANON.exists():
        assert emb == CANON.read_bytes(), "embedded driver differs from conformance/code-runtime/driver.mjs"


# ---------------------------------------------------------------- runs
async def test_ledger_lifecycle_and_run(eng, tmp_path):
    rt, cfg = new_rt(eng, tmp_path)
    calls = []
    s = await rt.open(std_ops(calls), cr.SessionOptions(id="sess-1"))
    try:
        procs = cr.list_procs(cfg.state_dir)
        assert len(procs) == 1
        e = procs[0]
        assert e.sessionId == "sess-1" and e.hostPid == os.getpid() and e.runtime == eng and e.runtimeVersion
        assert e.procStart and e.hostStartedAt and e.startedAt and e.lastSeenAt and e.childAlive and e.current
        assert e.startedAt.endswith("Z") and time.strptime(e.startedAt, "%Y-%m-%dT%H:%M:%SZ")
        # wire format shared with the Go host
        raw = json.loads(Path(ledger.entry_path(cfg.state_dir, "sess-1")).read_text())
        assert list(raw) == ["pid", "startedAt", "procStart", "hostPid", "hostStartedAt", "runtime",
                             "runtimeVersion", "sessionId", "lastSeenAt"]
        out = subprocess.run(["ps", "-ww", "-o", "command=", "-p", str(e.pid)], capture_output=True, text=True).stdout
        assert "--toolnexus-proc=sess-1" in out
        assert (Path(cfg.state_dir) / ("driver-%s.mjs" % cr.driver_sha256())).exists()
        r = await s.run("const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]")
        assert (r.status, r.value) == ("done", [1, 2, 6])
        r = await s.run("const r = await ops.read({path:'/x'})\nprint('hi')\nr")
        assert r.value == "content:/x" and r.events == ["hi"]
        ci = calls[0]
        assert (ci.session, ci.name) == ("sess-1", "read") and ci.run
        assert (await s.run("a + b.x + f(10)")).value == 23
        r = await s.run("let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm")
        assert r.value == "caught boom"
        ds = await s.check("await ops.raed({path:'x'})")
        assert len(ds) == 1 and ds[0].hint == "read" and ds[0].line == 1
        r = await s.run("await ops.raed({})")
        assert r.status == "check" and len(r.diagnostics) == 1
        assert len(await s.vars()) >= 3
        await s.reset()
        assert (await s.run("typeof a")).value != "number"
        pid = e.pid
        t0 = time.monotonic()
    finally:
        await s.close()
    assert time.monotonic() - t0 < 1.5, "clean close should be quick (stdin EOF ends the child)"
    assert cr.list_procs(cfg.state_dir) == []
    assert not ledger.pid_alive(pid)
    await s.close()  # idempotent


async def test_detach_poll_and_cancel_by_handle(eng, tmp_path):
    rt, _ = new_rt(eng, tmp_path)
    s = await rt.open(std_ops())
    try:
        await s.run("const keep = 41")
        r = await s.run("print('start')\nconst v = await ops.slow({})\nprint('end')\nv", cr.RunOptions(detach=True, detach_after=0.05))
        assert r.detached and r.handle
        p = await s.poll(r.handle, 0)
        assert not p.done and p.status == "running" and p.events == ["start"]
        p = await s.poll(r.handle, 4)
        assert p.done and p.value == "late" and p.status == "done" and p.events == ["end"]
        r = await s.run("1+1", cr.RunOptions(detach=True, detach_after=1.0))
        assert not r.detached and r.value == 2
        r = await s.run("try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')", cr.RunOptions(detach=True))
        await asyncio.sleep(0.15)
        assert await s.cancel(r.handle) is True
        p = await s.poll(r.handle, 1)
        assert p.status == "cancelled" and p.done
        assert "caught" not in p.events and "after" not in p.events, "cancel is uncatchable"
        assert (await s.run("keep + 1")).value == 42, "session survives a cancel"
    finally:
        await s.close()


async def test_cancel_token_cancels_run_not_session(eng, tmp_path):
    rt, _ = new_rt(eng, tmp_path)
    s = await rt.open(std_ops())
    try:
        await s.run("const keep = 1")
        cancel = asyncio.Event()
        asyncio.get_running_loop().call_later(0.2, cancel.set)
        t0 = time.monotonic()
        r = await s.run("await ops.slow({})\n'unreachable'", cr.RunOptions(), cancel)
        assert r.status == "cancelled" and time.monotonic() - t0 < 2
        assert (await s.run("keep")).value == 1
    finally:
        await s.close()


async def test_task_cancellation_cancels_run(eng, tmp_path):
    rt, _ = new_rt(eng, tmp_path)
    s = await rt.open(std_ops())
    try:
        await s.run("const keep = 2")
        t = asyncio.ensure_future(s.run("await ops.slow({})"))
        await asyncio.sleep(0.2)
        t.cancel()
        with pytest.raises(asyncio.CancelledError):
            await t
        assert (await s.run("keep")).value == 2
    finally:
        await s.close()


async def test_timeout_keeps_session_and_waiting_pauses_clock(eng, tmp_path):
    rt, _ = new_rt(eng, tmp_path)
    s = await rt.open(std_ops())
    try:
        await s.run("const keep = 5")
        r = await s.run("await ops.ask({})", cr.RunOptions(timeout=0.3))
        assert (r.status, r.value) == ("done", "answer"), "a waiting operation pauses the clock"
        r = await s.run("await ops.slow({})", cr.RunOptions(timeout=0.3))
        assert r.status == "timeout"
        assert (await s.run("keep")).value == 5
    finally:
        await s.close()


async def test_host_watchdog_kills_sync_loop(eng, tmp_path):
    rt, cfg = new_rt(eng, tmp_path, watchdog_grace=0.3, reply_timeout=1.0)
    s = await rt.open(std_ops())
    pid = cr.list_procs(cfg.state_dir)[0].pid
    t0 = time.monotonic()
    with pytest.raises(cr.SessionLostError) as ei:
        await s.run("while(true){}", cr.RunOptions(timeout=0.3))
    assert ei.value.timeout is True
    assert time.monotonic() - t0 < 5
    await asyncio.sleep(0.2)
    assert not ledger.pid_alive(pid), "wedged child still alive"
    assert cr.list_procs(cfg.state_dir) == [], "ledger entry left behind"
    with pytest.raises(cr.SessionLostError):
        await s.run("1")
    await s.close()
    s2 = await rt.open(None)
    try:
        assert (await s2.run("2+2")).value == 4
    finally:
        await s2.close()


async def test_watchdog_pauses_while_waiting(eng, tmp_path):
    # limit 200ms + grace 100ms, but a waiting call takes 700ms: must NOT be killed
    rt, _ = new_rt(eng, tmp_path, watchdog_grace=0.1)
    s = await rt.open(std_ops())
    try:
        r = await s.run("await ops.ask({})", cr.RunOptions(timeout=0.2))
        assert r.value == "answer"
    finally:
        await s.close()


async def test_set_operations_keeps_scope(eng, tmp_path):
    rt, _ = new_rt(eng, tmp_path)
    s = await rt.open(None)
    try:
        await s.run("const n = 7")
        await s.set_operations([cr.Operation("now", lambda c, a: 3)])
        assert (await s.run("n + await ops.now({})")).value == 10
    finally:
        await s.close()


async def test_runtime_close_closes_sessions(eng, tmp_path):
    rt, cfg = new_rt(eng, tmp_path)
    await rt.open(None)
    await rt.open(None)
    assert len(cr.list_procs(cfg.state_dir)) == 2
    await rt.close()
    assert cr.list_procs(cfg.state_dir) == []


# ---------------------------------------------------------------- ledger / reaper
def orphan_sleep():
    out = subprocess.run(["sh", "-c", "sleep 300 >/dev/null 2>&1 & echo $!"], capture_output=True, text=True).stdout
    return int(out.strip())


def dead_pid():
    p = subprocess.Popen(["true"])
    p.wait()
    return p.pid


def seed(state, **kw):
    e = ledger.Entry(**kw)
    e.startedAt = e.startedAt or ledger.utc_now()
    e.lastSeenAt = e.lastSeenAt or e.startedAt
    e.sessionId = e.sessionId or "seed-%d" % e.pid
    ledger.write_entry(str(state), e)


def wait_dead(pid, within=3.0):
    end = time.monotonic() + within
    while time.monotonic() < end:
        if not ledger.pid_alive(pid):
            return True
        time.sleep(0.02)
    return not ledger.pid_alive(pid)


@pytest.fixture
def orphans():
    pids = []

    def make():
        pids.append(orphan_sleep())
        return pids[-1]

    yield make
    for p in pids:
        ledger.force_kill(p)


def test_reap_kills_orphan_after_host_died(tmp_path, orphans):
    pid = orphans()
    ps = ledger.proc_start_time(pid)
    seed(tmp_path, pid=pid, procStart=ps, hostPid=dead_pid(), hostStartedAt="2020-01-01T00:00:00Z", runtime="node")
    res = cr.reap_stale(str(tmp_path), 0, True, grace=0.3)
    assert len(res) == 1 and res[0].action == "would-kill"
    assert ledger.pid_alive(pid), "dry run killed the child"
    assert len(cr.list_procs(str(tmp_path))) == 1, "dry run removed the entry"
    res = cr.reap_stale(str(tmp_path), 0, False, grace=0.3)
    assert len(res) == 1 and res[0].action == "killed"
    assert wait_dead(pid), "orphan survived reap_stale"
    assert cr.list_procs(str(tmp_path)) == []


def test_reap_escalates_to_sigkill(tmp_path):
    out = subprocess.run(["sh", "-c", "(trap '' TERM; while :; do sleep 1; done) >/dev/null 2>&1 & echo $!"],
                         capture_output=True, text=True).stdout
    pid = int(out.strip())
    try:
        seed(tmp_path, pid=pid, procStart=ledger.proc_start_time(pid), hostPid=dead_pid())
        cr.reap_stale(str(tmp_path), 0, False, grace=0.4)
        assert wait_dead(pid), "SIGTERM-ignoring child not killed after grace"
    finally:
        ledger.force_kill(pid)


def test_reap_pid_reuse_kills_nothing(tmp_path, orphans):
    pid = orphans()  # a live, unrelated process now owns the recorded pid
    seed(tmp_path, pid=pid, procStart="2001-01-01T00:00:00Z", hostPid=dead_pid())
    res = cr.reap_stale(str(tmp_path), 0, False, grace=0.2)
    assert len(res) == 1 and res[0].action == "removed" and res[0].pidReused
    time.sleep(0.3)
    assert ledger.pid_alive(pid), "killed a process whose start time did not match"
    assert cr.list_procs(str(tmp_path)) == []


def test_reap_never_touches_current_host_or_live_fresh_hosts(tmp_path, orphans):
    mine = orphans()
    seed(tmp_path, pid=mine, procStart=ledger.proc_start_time(mine), hostPid=os.getpid(),
         hostStartedAt=ledger.host_started_at(), sessionId="mine",
         lastSeenAt=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 5 * 3600)))
    other = orphans()
    ppid = os.getppid()
    pps = ledger.proc_start_time(ppid)
    seed(tmp_path, pid=other, procStart=ledger.proc_start_time(other), hostPid=ppid, hostStartedAt=pps, sessionId="live-fresh")
    assert cr.reap_stale(str(tmp_path), 0, False, grace=0.2) == []
    assert ledger.pid_alive(mine) and ledger.pid_alive(other)
    assert cr.reap_stale(str(tmp_path), 3600, False, grace=0.2) == [], "a fresh entry is not older than 1h"
    seed(tmp_path, pid=other, procStart=ledger.proc_start_time(other), hostPid=ppid, hostStartedAt=pps, sessionId="live-stale",
         lastSeenAt=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 3 * 3600)))
    res = cr.reap_stale(str(tmp_path), 3600, False, grace=0.2)
    assert len(res) == 1 and res[0].sessionId == "live-stale" and res[0].action == "killed"
    assert wait_dead(other) and ledger.pid_alive(mine)


def test_reap_host_pid_reuse(tmp_path, orphans):
    # the host pid is alive (it is us) but its recorded start time is not ours: that host is dead
    pid = orphans()
    seed(tmp_path, pid=pid, procStart=ledger.proc_start_time(pid), hostPid=os.getpid(), hostStartedAt="1999-01-01T00:00:00Z")
    res = cr.reap_stale(str(tmp_path), 0, False, grace=0.2)
    assert len(res) == 1 and res[0].action == "killed"


def test_quiet_sweep(tmp_path, orphans):
    pid = orphans()
    seed(tmp_path, pid=pid, procStart=ledger.proc_start_time(pid), hostPid=dead_pid())
    cr.sweep_quiet(str(tmp_path))
    assert wait_dead(pid), "quiet sweep left an orphan"


FAKE_HOST = """
import asyncio, os, sys
import toolnexus.coderuntime as cr
async def main():
    rt = cr.new(os.environ["FAKE_HOST_ENGINE"], cr.Config(state_dir=os.environ["FAKE_HOST_DIR"]))
    await rt.open(None, cr.SessionOptions(id="fake-host-session"))
    print(cr.list_procs(os.environ["FAKE_HOST_DIR"])[0].pid, flush=True)
    await asyncio.sleep(3600)
asyncio.run(main())
"""


def test_killed_host_child_exits_and_entry_is_reaped(eng, tmp_path):
    env = dict(os.environ, FAKE_HOST_DIR=str(tmp_path), FAKE_HOST_ENGINE=eng)
    host = subprocess.Popen([sys.executable, "-c", FAKE_HOST], env=env, stdout=subprocess.PIPE, text=True)
    line = host.stdout.readline()
    pid = int(line.strip())
    try:
        host.kill()  # SIGKILL: no clean close
        host.wait()
        assert wait_dead(pid, 5), "child outlived its SIGKILLed host"  # primary defence: stdin EOF
        lst = cr.list_procs(str(tmp_path))  # backstop: the entry is still there, marked stale
        assert len(lst) == 1 and not lst[0].hostAlive and not lst[0].childAlive
        res = cr.reap_stale(str(tmp_path))
        assert len(res) == 1 and res[0].action == "removed"
    finally:
        ledger.force_kill(pid)


def test_state_dir_resolution(monkeypatch):
    monkeypatch.setenv("TOOLNEXUS_STATE_DIR", "/x/state")
    assert cr.state_dir() == "/x/state" and cr.procs_dir() == "/x/state/procs"
    monkeypatch.delenv("TOOLNEXUS_STATE_DIR")
    monkeypatch.setenv("XDG_STATE_HOME", "/xdg")
    assert "toolnexus" in cr.state_dir()


def test_procs_cli_list_and_reap(tmp_path, orphans):
    pid = orphans()
    seed(tmp_path, pid=pid, procStart=ledger.proc_start_time(pid), hostPid=dead_pid(), runtime="node", sessionId="cli-1")
    out = io.StringIO()
    assert procs_main(["procs", "list", "--state-dir", str(tmp_path)], out, io.StringIO()) == 0
    assert "cli-1" in out.getvalue() and "dead" in out.getvalue()
    out = io.StringIO()
    procs_main(["procs", "list", "--json", "--state-dir", str(tmp_path)], out, io.StringIO())
    assert json.loads(out.getvalue())[0]["sessionId"] == "cli-1"
    out = io.StringIO()
    procs_main(["procs", "reap", "--dry-run", "--state-dir", str(tmp_path)], out, io.StringIO())
    assert "would-kill" in out.getvalue() and ledger.pid_alive(pid)
    out = io.StringIO()
    procs_main(["procs", "reap", "--state-dir", str(tmp_path)], out, io.StringIO())
    assert "killed" in out.getvalue() and wait_dead(pid)
    out = io.StringIO()
    procs_main(["procs", "list", "--state-dir", str(tmp_path)], out, io.StringIO())
    assert "no tracked processes" in out.getvalue()
    assert procs_main([], io.StringIO(), io.StringIO()) == 2

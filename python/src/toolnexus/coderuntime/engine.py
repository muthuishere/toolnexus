"""node/bun engine runtime: one long-lived child per session speaking protocol v1."""
from __future__ import annotations

import asyncio
import hashlib
import inspect
import json
import os
import time
from typing import Any, Optional

from . import ledger
from .config import Config, Engine
from .state import state_dir
from .types import (
    PROTOCOL_VERSION,
    CallInfo,
    Diagnostic,
    Operation,
    RunOptions,
    RunResult,
    SessionLostError,
    SessionOptions,
    Var,
)

_DRIVER_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "driver.mjs")


def driver_source() -> bytes:
    """The embedded shared driver, byte-identical to conformance/code-runtime/driver.mjs."""
    with open(_DRIVER_FILE, "rb") as f:
        return f.read()


def driver_sha256() -> str:
    return hashlib.sha256(driver_source()).hexdigest()


def ensure_driver(state: str = "") -> str:
    """Write the embedded driver to <state>/driver-<sha256>.mjs (atomically, once) and
    return its path. The engine is run by path so stdin stays free for the protocol."""
    src = driver_source()
    sha = hashlib.sha256(src).hexdigest()
    d = state or state_dir()
    os.makedirs(d, exist_ok=True)
    path = os.path.join(d, "driver-%s.mjs" % sha)
    try:
        with open(path, "rb") as f:
            if hashlib.sha256(f.read()).hexdigest() == sha:
                return path
    except OSError:
        pass
    ledger.atomic_write(path, src, 0o644)
    return path


class _RunState:
    def __init__(self, id: str, limit: float, context: Any) -> None:  # noqa: A002
        self.id = id
        self.limit = limit
        self.context = context
        self.waiting = 0  # outstanding waiting calls
        self.detached = False
        self.done = False
        self.tasks: set[asyncio.Task] = set()
        self.watch: Optional[asyncio.Task] = None


def _ops_wire(ops: list[Operation]) -> list[dict[str, Any]]:
    out = []
    for o in ops:
        w: dict[str, Any] = {"name": o.name}
        if o.description:
            w["description"] = o.description
        if o.schema is not None:
            w["schema"] = o.schema
        if o.waiting:
            w["waiting"] = True
        out.append(w)
    return out


def _diags(ds: Any) -> list[Diagnostic]:
    out = []
    for d in ds or []:
        if not isinstance(d, dict):
            continue
        out.append(Diagnostic(line=int(d.get("line") or 0), col=int(d.get("col") or 0),
                              message=d.get("message") or "", hint=d.get("hint") or ""))
    return out


def _strs(v: Any) -> list[str]:
    return [x for x in (v or []) if isinstance(x, str)]


def _parse_run(m: dict[str, Any]) -> RunResult:
    r = RunResult()
    if m.get("detached") is True:
        r.detached, r.status = True, "running"
        return r
    r.status = m.get("status") or ""
    r.error = m.get("error") if isinstance(m.get("error"), str) else ""
    r.limit = m.get("limit") if isinstance(m.get("limit"), str) else ""
    r.events = _strs(m.get("events"))
    if isinstance(m.get("diagnostics"), list):
        r.status = "check"
        r.diagnostics = _diags(m["diagnostics"])
    if m.get("ok") is True:
        r.status, r.done, r.value = "done", True, m.get("result")
        return r
    if not r.status:
        r.status = "error"
    r.done = True
    return r


class EngineRuntime:
    """A resolved node or bun engine. Sessions are opened with open()."""

    def __init__(self, engine: Engine, cfg: Config) -> None:
        self.engine = engine
        self.name = engine.name
        self.version = engine.version
        self.cfg = cfg
        self.sessions: set[EngineSession] = set()
        self._n = 0
        self._shut = False

    async def open(self, ops: Optional[list[Operation]] = None, options: Optional[SessionOptions] = None) -> "EngineSession":
        """Spawn one engine child for the session, complete the protocol handshake
        (version, create, session.open) and record the child in the process ledger before
        any script runs."""
        o = options or SessionOptions()
        if self._shut:
            raise RuntimeError("coderuntime: runtime is closed")
        self._n += 1
        sid = o.id or "s%d-%d-%d" % (os.getpid(), int(time.time() * 1000), self._n)
        driver = self.cfg.driver_path or ensure_driver(self.cfg.state_dir)
        env = dict(os.environ, TOOLNEXUS_PROC=sid)
        try:
            proc = await asyncio.create_subprocess_exec(
                self.engine.path, driver, "--toolnexus-proc=" + sid,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
                env=env, limit=1 << 26,
            )
        except OSError as e:
            raise RuntimeError("coderuntime: starting %s: %s" % (self.name, e)) from e
        started = ledger.utc_now()
        s = EngineSession(self, sid, proc, ops or [], o)
        s._start()
        try:
            await asyncio.wait_for(s._handshake(), 15)
        except BaseException as e:
            s._kill()
            try:
                await asyncio.wait_for(s.exited.wait(), 5)
            except asyncio.TimeoutError:
                pass
            s._stop.set()
            if isinstance(e, asyncio.TimeoutError):
                raise s._with_tail(RuntimeError("coderuntime: engine handshake timed out")) from None
            raise
        try:
            pstart = await asyncio.to_thread(ledger.proc_start_time, proc.pid)
        except OSError:
            pstart = ""
        s.entry = ledger.Entry(
            pid=proc.pid, startedAt=started, procStart=pstart, hostPid=os.getpid(),
            hostStartedAt=ledger.host_started_at(), runtime=self.name, runtimeVersion=self.version,
            sessionId=sid, lastSeenAt=started,
        )
        try:
            ledger.write_entry(self.cfg.state_dir, s.entry)
        except OSError as e:
            s._kill()
            await s.exited.wait()
            raise RuntimeError("coderuntime: writing ledger entry: %s" % e) from e
        self.sessions.add(s)
        s._beat = asyncio.ensure_future(s._heartbeat())
        return s

    async def close(self) -> None:
        """End every session this runtime opened. Idempotent."""
        self._shut = True
        for s in list(self.sessions):
            await s.close()


class EngineSession:
    """One persistent script scope backed by one engine child (protocol v1)."""

    def __init__(self, rt: EngineRuntime, sid: str, proc: asyncio.subprocess.Process, ops: list[Operation], o: SessionOptions) -> None:
        self.rt = rt
        self.id = sid
        self.proc = proc
        self.loop = asyncio.get_running_loop()
        self.on_log = o.on_log
        self.limits = o.limits
        self.ops: dict[str, Operation] = {op.name: op for op in ops}
        self.entry = ledger.Entry()
        self.waits: dict[int, asyncio.Future] = {}
        self.runs: dict[str, _RunState] = {}
        self.lost: Optional[SessionLostError] = None
        self.closed = False
        self.exited = asyncio.Event()
        self._stop = asyncio.Event()
        self._next_id = 0
        self._next_run = 0
        self._tail = b""
        self._tasks: list[asyncio.Future] = []
        self._beat: Optional[asyncio.Future] = None

    # ------------------------------------------------------------------ plumbing
    def _start(self) -> None:
        self._reader = asyncio.ensure_future(self._read_loop())
        self._tasks = [self._reader, asyncio.ensure_future(self._drain_stderr()), asyncio.ensure_future(self._reap())]

    async def _drain_stderr(self) -> None:
        try:
            while True:
                chunk = await self.proc.stderr.read(4096)
                if not chunk:
                    return
                self._tail = (self._tail + chunk)[-4096:]
        except Exception:  # noqa: BLE001
            return

    async def _reap(self) -> None:
        await self.proc.wait()
        try:  # let the reader deliver anything the child wrote before it exited
            await asyncio.wait_for(asyncio.shield(self._reader), 1)
        except Exception:  # noqa: BLE001
            pass
        self.exited.set()
        self._lose("engine process exited", False)
        ledger.remove_entry(self.rt.cfg.state_dir, self.id)

    def _with_tail(self, err: BaseException) -> BaseException:
        t = self._tail.decode(errors="replace").strip()
        return type(err)("%s (engine stderr: %s)" % (err, t)) if t and type(err) in (RuntimeError, Exception) else err

    async def _read_loop(self) -> None:
        try:
            while True:
                line = await self.proc.stdout.readline()
                if not line:
                    return
                try:
                    m = json.loads(line)
                except ValueError:
                    continue
                if isinstance(m, dict):
                    self._dispatch(m)
        except (ValueError, asyncio.LimitOverrunError) as e:
            self._lose("engine sent an unreadable message: %s" % e, False)
        except Exception:  # noqa: BLE001
            return

    def _dispatch(self, m: dict[str, Any]) -> None:
        c = m.get("call")
        if isinstance(c, dict):
            self._on_call(c)
            return
        if isinstance(m.get("log"), str):
            if self.on_log is not None:
                try:
                    self.on_log(m.get("run") or "", m["log"])
                except Exception:  # noqa: BLE001
                    pass
            return
        if "id" in m:
            fut = self.waits.pop(m["id"], None)
            if fut is not None and not fut.done():
                fut.set_result(m)

    def _write(self, msg: dict[str, Any]) -> None:
        if self.proc.stdin is None or self.proc.stdin.is_closing():
            raise self._lost_err()
        self.proc.stdin.write((json.dumps(msg, separators=(",", ":"), default=str) + "\n").encode())

    def _lost_err(self) -> BaseException:
        return self.lost if self.lost is not None else RuntimeError("coderuntime: session is closed")

    def _send(self, method: str, params: Optional[dict[str, Any]]) -> tuple[asyncio.Future, int]:
        if self.lost is not None:
            raise self.lost
        if self.closed:
            raise RuntimeError("coderuntime: session is closed")
        self._next_id += 1
        rid = self._next_id
        fut: asyncio.Future = self.loop.create_future()
        fut.add_done_callback(lambda f: f.cancelled() or f.exception())  # mark retrieved
        self.waits[rid] = fut
        msg: dict[str, Any] = {"id": rid, "method": method}
        if params is not None:
            msg["params"] = params
        try:
            self._write(msg)
        except BaseException:
            self.waits.pop(rid, None)
            raise
        return fut, rid

    async def _await(self, fut: asyncio.Future, rid: int, method: str, reply_timeout: float = 0.0) -> dict[str, Any]:
        t = reply_timeout or self.rt.cfg.reply_timeout
        try:
            return await asyncio.wait_for(asyncio.shield(fut), t)
        except asyncio.TimeoutError:
            self.waits.pop(rid, None)
            raise self._lose('no reply to %r within %gs (engine wedged)' % (method, t), True) from None

    async def _request(self, method: str, params: Optional[dict[str, Any]] = None, reply_timeout: float = 0.0) -> dict[str, Any]:
        fut, rid = self._send(method, params)
        return await self._await(fut, rid, method, reply_timeout)

    async def _must_ok(self, method: str, params: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        m = await self._request(method, params)
        if m.get("ok") is not True:
            raise RuntimeError("coderuntime: %s: %s" % (method, m.get("error")))
        r = m.get("result")
        return r if isinstance(r, dict) else {}

    async def _handshake(self) -> None:
        try:
            r = await self._request("version")
            res = r.get("result")
            if not isinstance(res, dict) or res.get("protocol") != PROTOCOL_VERSION:
                raise RuntimeError("coderuntime: engine driver speaks protocol %r, host speaks %d" % (r.get("result"), PROTOCOL_VERSION))
            p: dict[str, Any] = {"operations": _ops_wire(list(self.ops.values()))}
            if self.limits:
                p["limits"] = self.limits
            await self._must_ok("create", p)
            await self._must_ok("session.open", {"session": self.id})
        except SessionLostError as e:
            raise self._with_tail(RuntimeError(str(e))) from e
        except RuntimeError as e:
            raise self._with_tail(e) from e

    def _lose(self, reason: str, timeout: bool) -> BaseException:
        """Mark the session lost, kill the child and fail everything in flight. The first
        reason wins. Returns the typed error."""
        if self.lost is None and not self.closed:
            self.lost = SessionLostError(self.id, reason, timeout)
        e = self.lost
        waits, self.waits = self.waits, {}
        for st in list(self.runs.values()):
            for t in list(st.tasks):
                t.cancel()
        if e is not None:
            self._kill()
        for fut in waits.values():
            if not fut.done():
                fut.set_exception(e or RuntimeError("coderuntime: session is closed"))
        self._stop.set()
        return e or RuntimeError("coderuntime: session is closed")

    def _kill(self) -> None:
        try:
            self.proc.kill()
        except ProcessLookupError:
            pass

    async def _heartbeat(self) -> None:
        while True:
            try:
                await asyncio.wait_for(self._stop.wait(), self.rt.cfg.heartbeat)
                return
            except asyncio.TimeoutError:
                pass
            if self.exited.is_set():
                return
            self.entry.lastSeenAt = ledger.utc_now()
            try:
                ledger.write_entry_if_present(self.rt.cfg.state_dir, self.entry)
            except OSError:
                return

    # ------------------------------------------------------------------ calls
    def _on_call(self, c: dict[str, Any]) -> None:
        cid = c.get("id")
        run = c.get("run") or ""
        name = c.get("name") or ""
        args = c.get("args") if isinstance(c.get("args"), dict) else {}
        waiting = c.get("waiting") is True
        st = self.runs.get(run)
        op = self.ops.get(name)
        if st is not None and st.done:
            st = None
        if op is not None and op.waiting:
            waiting = True
        if st is not None and waiting:
            st.waiting += 1
        replied = []

        def reply(ok: bool, val: Any) -> None:
            if replied:
                return
            replied.append(1)
            if st is not None and waiting:
                st.waiting -= 1
            msg: dict[str, Any] = {"id": cid}
            if ok:
                msg["ok"], msg["result"] = True, val
            else:
                msg["ok"], msg["error"] = False, val
            try:
                self._write({"callResult": msg})
            except Exception:  # noqa: BLE001
                pass

        if st is None or op is None or op.handler is None:
            reply(False, "operation %r unavailable (run %r finished or unknown)" % (name, run))
            return
        info = CallInfo(id=cid, run=run, session=self.id, name=name, context=st.context)

        async def go() -> None:
            try:
                r = op.handler(info, args)
                if inspect.isawaitable(r):
                    r = await r
                json.dumps(r, default=str)  # fail here, not in the writer, when unserialisable
                reply(True, r)
            except asyncio.CancelledError:
                reply(False, "cancelled")
                raise
            except Exception as e:  # noqa: BLE001
                reply(False, str(e) or type(e).__name__)

        t = asyncio.ensure_future(go())
        st.tasks.add(t)
        t.add_done_callback(st.tasks.discard)

    # ------------------------------------------------------------------ runs
    def _new_run(self, o: RunOptions) -> _RunState:
        limit = o.timeout if o.timeout and o.timeout > 0 else self.rt.cfg.default_timeout
        self._next_run += 1
        st = _RunState(str(self._next_run), limit, o.context)
        self.runs[st.id] = st
        return st

    def _finish_run(self, st: _RunState) -> None:
        st.done = True
        for t in list(st.tasks):
            t.cancel()
        if st.watch is not None and st.watch is not asyncio.current_task():
            st.watch.cancel()
        self.runs.pop(st.id, None)

    async def run(self, src: str, options: Optional[RunOptions] = None, cancel: Optional[asyncio.Event] = None) -> RunResult:
        """Execute src. Setting `cancel` (or cancelling the awaiting task) cancels the run,
        not the session; the returned result then has status "cancelled"."""
        o = options or RunOptions()
        st = self._new_run(o)
        params: dict[str, Any] = {"session": self.id, "run": st.id, "src": src, "timeout_ms": int(st.limit * 1000)}
        if o.input is not None:
            params["input"] = o.input
        if o.limits:
            params["limits"] = o.limits
        if o.detach:
            params["detach_ms"] = int(o.detach_after * 1000)
        try:
            fut, rid = self._send("run", params)
        except BaseException:
            self._finish_run(st)
            raise
        st.watch = asyncio.ensure_future(self._watch(st))
        cancelled = False
        try:
            if cancel is None:
                m = await fut
            else:
                ctask = asyncio.ensure_future(cancel.wait())
                try:
                    await asyncio.wait({fut, ctask}, return_when=asyncio.FIRST_COMPLETED)
                finally:
                    ctask.cancel()
                if fut.done():
                    m = fut.result()
                else:
                    # The turn was cancelled: stop this run (not the session), then
                    # collect its final reply.
                    cancelled = True
                    try:
                        await self._request("cancel", {"run": st.id}, 3.0)
                    except SessionLostError:
                        raise
                    except Exception:  # noqa: BLE001
                        pass
                    m = await self._await(fut, rid, "run", 3.0)
        except asyncio.CancelledError:
            try:
                await asyncio.wait_for(self._request("cancel", {"run": st.id}, 3.0), 3.5)
            except BaseException:  # noqa: BLE001
                pass
            self._finish_run(st)
            raise
        except BaseException:
            self._finish_run(st)
            raise
        res = _parse_run(m)
        res.handle = st.id
        if res.detached:
            st.detached = True
            return res
        self._finish_run(st)
        if cancelled and res.status == "done":
            pass  # the run finished before the cancel reached it; report what happened
        return res

    async def _watch(self, st: _RunState) -> None:
        """Host-side watchdog for one run. A synchronous infinite loop cannot be interrupted
        inside the engine and silences the driver entirely, so the host enforces the limit
        too: limit plus a grace period (the engine's own timer fires first on a healthy
        child), the clock paused while a waiting call is outstanding. On expiry it probes
        the run with a poll: no reply means the child is wedged, so it is killed and the
        session marked lost; a reply means the engine is alive and its own timer wins."""
        tick = 0.025
        grace = self.rt.cfg.watchdog_grace
        elapsed = 0.0
        last = time.monotonic()
        deadline = st.limit + grace
        while True:
            try:
                await asyncio.wait_for(self._stop.wait(), tick)
                return
            except asyncio.TimeoutError:
                pass
            now = time.monotonic()
            if st.done:
                return
            if st.waiting <= 0:
                elapsed += now - last
            last = now
            if elapsed < deadline:
                continue
            try:
                m = await self._request("poll", {"handle": st.id}, 2.0)
            except BaseException:  # noqa: BLE001
                return  # the session was lost (killed) or is closed
            res = m.get("result")
            if isinstance(res, dict):
                if res.get("done") is True:
                    return
            elif m.get("ok") is not True:
                return  # the engine no longer knows the run
            elapsed = st.limit  # alive and not finished: give the engine another grace

    async def check(self, src: str) -> list[Diagnostic]:
        res = await self._must_ok("check", {"src": src})
        return _diags(res.get("diagnostics"))

    async def poll(self, handle: str, wait: float = 0.0) -> RunResult:
        p: dict[str, Any] = {"handle": handle}
        if wait > 0:
            p["wait_ms"] = int(wait * 1000)
        m = await self._request("poll", p, wait + self.rt.cfg.reply_timeout)
        if m.get("ok") is not True:
            raise RuntimeError("coderuntime: poll %s: %s" % (handle, m.get("error")))
        v = m.get("result") if isinstance(m.get("result"), dict) else {}
        r = RunResult(handle=handle)
        r.status = v.get("status") or ""
        r.done = v.get("done") is True
        r.error = v.get("error") if isinstance(v.get("error"), str) else ""
        r.value = v.get("value")
        r.events = _strs(v.get("events"))
        if r.done:
            st = self.runs.get(handle)
            if st is not None:
                self._finish_run(st)
        return r

    async def cancel(self, handle: str) -> bool:
        """Stop a run by handle; the session keeps its scope."""
        st = self.runs.get(handle)
        try:
            res = await self._must_ok("cancel", {"run": handle})
        finally:
            if st is not None:
                for t in list(st.tasks):
                    t.cancel()
        return res.get("cancelled") is True

    async def vars(self) -> list[Var]:
        res = await self._must_ok("session.vars", {"session": self.id})
        out = [Var(name=v.get("name") or "", info=v) for v in res.get("vars") or [] if isinstance(v, dict)]
        out.sort(key=lambda v: v.name)
        return out

    async def reset(self) -> None:
        await self._must_ok("session.reset", {"session": self.id})

    async def set_operations(self, ops: list[Operation]) -> None:
        """The engine learns the new names; the scope stays."""
        self.ops = {o.name: o for o in ops}
        p: dict[str, Any] = {"operations": _ops_wire(ops)}
        if self.limits:
            p["limits"] = self.limits
        await self._must_ok("create", p)

    # ------------------------------------------------------------------ close
    def abandon(self) -> None:
        """Synchronous best-effort teardown for a session whose event loop is gone: kill
        the child and drop its ledger entry. Nothing is awaited."""
        self.closed = True
        try:
            os.kill(self.proc.pid, 9)
        except OSError:
            pass
        try:  # the loop that would reap it is gone: collect it here, or it stays a zombie
            self.proc._transport.get_extra_info("subprocess").wait(timeout=2)  # type: ignore[attr-defined]
        except Exception:  # noqa: BLE001
            pass
        ledger.remove_entry(self.rt.cfg.state_dir, self.id)
        self.rt.sessions.discard(self)
        try:  # mark the dead loop's transport closed so its finaliser stays quiet
            self.proc._transport.close()  # type: ignore[attr-defined]
        except Exception:  # noqa: BLE001
            pass

    async def close(self) -> None:
        """End the child cleanly: stdin EOF (the driver exits on it), a short wait, then
        kill; the ledger entry is removed. Idempotent."""
        if self.closed:
            if self.loop is asyncio.get_running_loop():
                await self.exited.wait()
            return
        self.closed = True
        waits, self.waits = self.waits, {}
        for fut in waits.values():
            if not fut.done():
                fut.set_exception(RuntimeError("coderuntime: session is closed"))
        for st in list(self.runs.values()):
            for t in list(st.tasks):
                t.cancel()
            if st.watch is not None:
                st.watch.cancel()
        self._stop.set()
        try:
            self.proc.stdin.close()
        except Exception:  # noqa: BLE001
            pass
        try:
            await asyncio.wait_for(self.exited.wait(), 2)
        except asyncio.TimeoutError:
            self._kill()
            await self.exited.wait()
        ledger.remove_entry(self.rt.cfg.state_dir, self.id)
        self.rt.sessions.discard(self)
        if self._beat is not None:
            self._beat.cancel()
        for t in self._tasks:
            if not t.done() and t is not asyncio.current_task():
                try:
                    await asyncio.wait_for(asyncio.shield(t), 1)
                except BaseException:  # noqa: BLE001
                    pass

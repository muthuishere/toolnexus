"""The tn-tool bridge of the freehand harness (SPEC 8D freehand): a private 0700 directory with the
``tn-tool`` sh script and a request FIFO, served by a reader thread until :meth:`Bridge.close`.
No network listener. Ports golang/harness/freehand/bridge.go and bridge_unix.go."""
from __future__ import annotations

import asyncio
import base64
import concurrent.futures
import errno
import inspect
import itertools
import json
import os
import secrets
import select
import shutil
import stat
import tempfile
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Optional

from ..types import Tool, ToolContext, ToolResult, pending_of
from .freehand_core import compact_json, json_error_text, list_desc

# The bridge command freehand's bash finds on PATH. POSIX sh; needs only mkfifo, cat, rm and base64.
# Protocol: ONE line "<reply fifo>\t<base64(request json)>" (or "\t@<file>" for a request whose line
# would exceed 512 bytes) written to $TOOLNEXUS_BRIDGE/req, then the reply fifo is read: a status
# line ("ok", "err" or "exit N"), then the output bytes.
TN_TOOL_SCRIPT = "#!/bin/sh\n# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.\nLC_ALL=C\nexport LC_ALL\nusage() {\n\tprintf '%s\\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2\n\texit 2\n}\ndir=${TOOLNEXUS_BRIDGE:-}\nif [ -z \"$dir\" ] || [ ! -p \"$dir/req\" ]; then\n\tprintf '%s\\n' 'tn-tool: no tool bridge in this shell' >&2\n\texit 2\nfi\nparent=${TOOLNEXUS_CALL_ID:-}\ncase $parent in *[\\\"\\\\]*) parent= ;; esac\nrun=${TOOLNEXUS_RUN:-}\ncase $run in *[!0-9a-f]*) run= ;; esac\nop=${1:-}\nname=\ncase $op in\nlist) [ $# -le 2 ] || usage; name=${2:-} ;;\nhelp) [ $# -eq 2 ] || usage; name=$2 ;;\ncall) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;\n*) usage ;;\nesac\nif [ \"$op\" != list ] || [ -n \"$name\" ]; then\n\tcase $name in\n\t'' | *[!A-Za-z0-9_.:-]*)\n\t\tprintf 'tn-tool: unknown tool %s\\n' \"$name\" >&2\n\t\texit 2\n\t\t;;\n\tesac\nfi\nreq='{\"op\":\"'$op'\",\"parent\":\"'$parent'\",\"run\":\"'$run'\"'\nreq=$req',\"name\":\"'$name'\"'\nif [ \"$op\" = call ]; then\n\targs=${3:-}\n\t[ -n \"$args\" ] || args='{}'\n\treq=$req',\"args\":'$args\nfi\nreq=$req'}'\nr=$dir/r.$$.1\nq=\ntrap 'rm -f \"$r\" ${q:+\"$q\"}' EXIT\ntrap 'exit 130' INT\ntrap 'exit 143' TERM\nrm -f \"$r\"\nmkfifo -m 600 \"$r\" || exit 2\nb=$(printf '%s' \"$req\" | base64) || exit 2\nnl='\n'\noifs=$IFS\nIFS=$nl\nset -f\nset -- $b\nIFS=\nb=\"$*\"\nIFS=$oifs\nset +f\nline=\"$r\t$b\"\n# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,\n# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)\nif [ ${#line} -gt 511 ]; then\n\tq=$dir/q.$$.1\n\t(umask 077 && printf '%s' \"$req\" >\"$q\") || exit 2\n\tline=\"$r\t@$q\"\nfi\nprintf '%s\\n' \"$line\" >\"$dir/req\" || exit 2\nexec 3<\"$r\"\nst=\nIFS= read -r st <&3\ncase $st in\nok) cat <&3; code=0 ;;\nerr) cat <&3; code=1 ;;\n'exit '*) cat <&3 >&2; code=${st#exit } ;;\n*) printf '%s\\n' 'tn-tool: no reply from the host' >&2; code=2 ;;\nesac\nexec 3<&-\nexit \"$code\"\n"

USAGE_LINE = "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]"
CLOSED_REPLY = "tn-tool: bridge closed\n"
DRAIN_WINDOW = 0.150
CLOSE_GRACE = 2.0


def _no_constants(name: str) -> Any:
    raise ValueError("invalid constant " + name)


def _loads(s: str) -> Any:
    """json.loads that refuses NaN and Infinity, as Go's decoder does."""
    return json.loads(s, parse_constant=_no_constants)


class ToolSet:
    """The bridged tools of one run."""

    def __init__(self, base: Any, tools: list[Tool]) -> None:
        self.base = base
        self.by_key: dict[str, Tool] = {}
        self.names: list[str] = []
        for t in tools:
            if t.name in self.by_key:
                continue
            self.by_key[t.name] = t
            self.names.append(t.name)
        self.names.sort()  # code-point order


@dataclass
class BridgeRun:
    """What one bash command may reach: the toolkit of the run that owns it, its bridged tools, its
    cancellation and its call id (the parent of every bridged call it makes)."""

    info: Any
    set: ToolSet
    parent: str
    loop: Optional[asyncio.AbstractEventLoop] = None
    #: stores a bridged tool's non-text parts and returns their announcement lines
    save: Optional[Callable[[list[Any]], list[str]]] = None
    done: threading.Event = field(default_factory=threading.Event)
    futures: set = field(default_factory=set)

    def alive(self) -> bool:
        return not self.done.is_set() and not (self.info is not None and self.info.ended.is_set())


class _HookError(Exception):
    pass


class _Pending(Exception):
    pass


def _field(ov: Any, name: str) -> Any:
    if ov is None:
        return None
    return ov.get(name) if isinstance(ov, dict) else getattr(ov, name, None)


class Bridge:
    """The host end of tn-tool. Build with :func:`start_bridge`; tests may build one without a FIFO."""

    def __init__(self, dir: str, hooks: Callable[[Any], Any], seq: Optional[Any] = None) -> None:  # noqa: A002
        self.dir = dir
        self._hooks = hooks
        self._seq = seq if seq is not None else itertools.count(1)
        self._seq_lock = threading.Lock()
        self.closing = threading.Event()
        self._closed_at = 0.0
        self._lock = threading.Lock()
        self.runs: dict[str, BridgeRun] = {}
        self._handlers: set[threading.Thread] = set()
        self._fd = -1
        self._reader: Optional[threading.Thread] = None
        self._drain_until = 0.0
        self._closed = False

    # ------------------------------------------------------------------ lifecycle
    def _start(self) -> None:
        path = os.path.join(self.dir, "req")
        os.mkfifo(path, 0o600)
        self._fd = os.open(path, os.O_RDWR | os.O_NONBLOCK | os.O_CLOEXEC)
        self._reader = threading.Thread(target=self._read, name="freehand-bridge", daemon=True)
        self._reader.start()

    def enter(self, info: Any, set_: ToolSet, parent: str, loop: Optional[asyncio.AbstractEventLoop],
              save: Optional[Callable[[list[Any]], list[str]]]) -> tuple[str, Callable[[], None]]:
        """Register one bash command; returns its token. leave must be called when it has finished."""
        token = secrets.token_hex(16)
        run = BridgeRun(info=info, set=set_, parent=parent, loop=loop, save=save)
        with self._lock:
            self.runs[token] = run

        def leave() -> None:
            with self._lock:
                self.runs.pop(token, None)
            run.done.set()
            for f in list(run.futures):
                f.cancel()

        return token, leave

    def _read(self) -> None:
        buf = b""
        while True:
            if self.closing.is_set() and time.monotonic() >= self._drain_until:
                return
            try:
                r, _, _ = select.select([self._fd], [], [], 0.02)
            except (OSError, ValueError):
                return
            if not r:
                continue
            try:
                data = os.read(self._fd, 65536)
            except BlockingIOError:
                continue
            except OSError:
                return
            if not data:
                continue
            buf += data
            while True:
                i = buf.find(b"\n")
                if i < 0:
                    break
                line, buf = buf[:i], buf[i + 1:]
                t = threading.Thread(target=self._handle, args=(line.decode("utf-8", "replace"),), daemon=True)
                with self._lock:
                    self._handlers.add(t)
                t.start()

    def close(self) -> Optional[Exception]:
        """Cancel in-flight calls, replace the request FIFO with an unopenable tombstone so a tn-tool
        that has not opened req yet fails at once, read the lines already written for a short window
        (answered "bridge closed"), then wait for every handler and remove the directory. Safe to call
        from the event loop's thread. Idempotent."""
        if self._closed:
            return None
        self._closed = True
        self._closed_at = time.monotonic()
        self._drain_until = self._closed_at + DRAIN_WINDOW
        self.closing.set()
        with self._lock:
            runs = list(self.runs.values())
        for run in runs:
            for f in list(run.futures):
                f.cancel()
        req, tomb = os.path.join(self.dir, "req"), os.path.join(self.dir, "req.closed")
        try:
            os.symlink("tn-tool/closed", tomb)
            os.rename(tomb, req)
        except OSError:
            try:
                os.remove(req)
            except OSError:
                pass
        if self._reader is not None:
            self._reader.join()
        if self._fd >= 0:
            try:
                os.close(self._fd)
            except OSError:
                pass
            self._fd = -1
        while True:
            with self._lock:
                hs = list(self._handlers)
            if not hs:
                break
            for t in hs:
                t.join()
                with self._lock:
                    self._handlers.discard(t)
        err: Optional[Exception] = None
        for _ in range(3):
            try:
                shutil.rmtree(self.dir)
                return None
            except FileNotFoundError:
                return None
            except OSError as e:
                err = e
                time.sleep(0.01)
        return err

    # ------------------------------------------------------------------ requests
    def _in_dir(self, p: str, prefix: str) -> bool:
        return os.path.normpath(os.path.dirname(p)) == self.dir and os.path.basename(p).startswith(prefix)

    def _handle(self, line: str) -> None:
        try:
            reply_path, sep, payload = line.partition("\t")
            if not sep or not self._in_dir(reply_path, "r."):
                return  # no reply path we may write to
            body: Optional[bytes] = None
            ok = True
            if payload.startswith("@"):
                qp = payload[1:]
                try:
                    if not self._in_dir(qp, "q.") or not stat.S_ISREG(os.lstat(qp).st_mode):
                        ok = False
                    else:
                        with open(qp, "rb") as f:
                            body = f.read()
                        os.remove(qp)
                except OSError:
                    ok = False
            else:
                try:
                    body = base64.b64decode(payload, validate=True)
                except ValueError:
                    ok = False
            status, out = "exit 2", "tn-tool: bad request\n"
            run: Optional[BridgeRun] = None
            if ok and body is not None:
                run, status, out = self.dispatch(body)
            write_reply(self._reply_abort(run), reply_path, (status + "\n" + out).encode("utf-8", "replace"))
        finally:
            with self._lock:
                self._handlers.discard(threading.current_thread())

    def _reply_abort(self, run: Optional[BridgeRun]) -> Callable[[], bool]:
        """When to stop waiting for tn-tool to open its reply FIFO: the bash command's end (a killed
        tn-tool never opens it), CLOSE_GRACE after close, and a few seconds for a request naming no
        live command."""
        start = time.monotonic()

        def abort() -> bool:
            if run is not None:
                if not run.alive():
                    return True
            elif time.monotonic() - start > 5.0:
                return True
            return self.closing.is_set() and time.monotonic() - self._closed_at > CLOSE_GRACE

        return abort

    def dispatch(self, body: bytes) -> tuple[Optional[BridgeRun], str, str]:
        """Run one request; returns the run it names, the reply status line and the output."""
        s = body.decode("utf-8", "replace")
        raw_args, has_args = "", False
        i = s.find(',"args":')
        if i >= 0 and s.endswith("}"):
            raw_args, s, has_args = s[i + len(',"args":'):len(s) - 1], s[:i] + "}", True
        try:
            env = _loads(s)
            if not isinstance(env, dict) or any(
                    not isinstance(env.get(k), (str, type(None))) for k in ("op", "name", "parent", "run")):
                raise ValueError("bad request")
        except ValueError:
            return None, "exit 2", USAGE_LINE + "\n"
        op, name, run_token = env.get("op") or "", env.get("name") or "", env.get("run") or ""
        if self.closing.is_set():
            return None, "err", CLOSED_REPLY
        with self._lock:
            run = self.runs.get(run_token)
        if run is None:
            return None, "exit 2", "tn-tool: no tool bridge in this shell\n"
        tset = run.set

        def unknown() -> tuple[Optional[BridgeRun], str, str]:
            return run, "exit 2", "tn-tool: unknown tool " + name + "\n"

        if op == "list":
            out = "".join(n + " - " + list_desc(tset.by_key[n].description) + "\n" for n in tset.names if n.startswith(name))
            return run, "ok", out
        if op == "help":
            t = tset.by_key.get(name)
            if t is None:
                return unknown()
            return run, "ok", t.name + "\n" + (t.description or "") + "\n" + compact_json(t.input_schema) + "\n"
        if op == "call":
            t = tset.by_key.get(name)
            if t is None:
                return unknown()
            args: Any = {}
            if has_args:
                try:
                    v = _loads(raw_args)
                except ValueError as e:
                    return run, "exit 2", "tn-tool: invalid JSON arguments: " + json_error_text(e) + "\n"
                if not isinstance(v, dict):
                    return run, "exit 2", "tn-tool: invalid JSON arguments: not a JSON object\n"
                args = v
            try:
                res = self._call(run, t, args)
            except _Pending:
                return run, "exit 1", "tn-tool: " + t.name + " needs host input and cannot run from bash\n"
            except _HookError as e:
                return run, "exit 1", "tn-tool: hook error: " + str(e) + "\n"
            except Exception as e:  # noqa: BLE001
                if self.closing.is_set():
                    return run, "err", CLOSED_REPLY
                return run, "err", str(e)
            if self.closing.is_set():
                return run, "err", CLOSED_REPLY
            out = with_part_lines(res.output, run, res.parts)
            return run, ("err" if res.is_error else "ok"), out
        return run, "exit 2", USAGE_LINE + "\n"

    def _call(self, run: BridgeRun, t: Tool, args: dict[str, Any]) -> ToolResult:
        """Run one bridged call the way the client loop runs a model tool call, on the run's event
        loop: before_tool (the host's permission gate), execute, after_tool. Blocks the calling
        handler thread; cancelled with the bash command and by close."""
        if run.loop is None:
            raise RuntimeError("no event loop for this run")
        fut = asyncio.run_coroutine_threadsafe(self._call_async(run, t, args), run.loop)
        run.futures.add(fut)
        try:
            while True:
                if self.closing.is_set() or not run.alive():
                    fut.cancel()
                    if self.closing.is_set():
                        raise RuntimeError("bridge closed")
                try:
                    return fut.result(timeout=0.05)
                except TimeoutError:
                    continue
                except concurrent.futures.CancelledError:
                    raise RuntimeError("cancelled") from None
        finally:
            run.futures.discard(fut)

    async def _call_async(self, run: BridgeRun, t: Tool, args: dict[str, Any]) -> ToolResult:
        from ..client import _call_hook, _get_hook

        with self._seq_lock:
            n = next(self._seq)
        cid = "%s.%d" % (run.parent, n)
        h = self._hooks(run.info)
        signal = asyncio.Event()
        before = _get_hook(h, "before_tool") if h is not None else None
        if before is not None:
            try:
                ov = await _call_hook(before, {"name": t.name, "args": args, "id": cid, "parent_id": run.parent,
                                               "turn": None, "hints": t.hints})
            except Exception as e:  # noqa: BLE001
                raise _HookError(str(e)) from None
            if ov:
                if _field(ov, "result") is not None:
                    return _field(ov, "result")  # denied or answered by the gate; the tool does not run
                if _field(ov, "args") is not None:
                    args = _field(ov, "args")
        cur = run.set.base.get(t.name) if run.set.base is not None else None
        if cur is None or cur.execute is None:
            return ToolResult(output="Unknown tool: " + t.name, is_error=True)
        if args is None:
            args = {}
        try:
            r = cur.execute(args, ToolContext(call_id=cid, signal=signal))
            res = await r if inspect.isawaitable(r) else r
        except asyncio.CancelledError:
            signal.set()
            raise
        except Exception as e:  # noqa: BLE001 - one bad tool cannot break the bridge
            res = ToolResult(output="tool %s panicked: %s" % (t.name, e), is_error=True)
        if pending_of(res) is not None:
            raise _Pending()
        after = _get_hook(h, "after_tool") if h is not None else None
        if after is not None:
            try:
                ov = await _call_hook(after, {"name": t.name, "args": args, "result": res, "id": cid,
                                              "parent_id": run.parent, "turn": None})
            except Exception as e:  # noqa: BLE001
                raise _HookError(str(e)) from None
            if ov and _field(ov, "result") is not None:
                res = _field(ov, "result")
        return res


def with_part_lines(out: str, run: Optional[BridgeRun], parts: Optional[list[Any]]) -> str:
    """Append one announcement line per saved non-text part after a bridged tool's text output."""
    if not parts or run is None or run.save is None:
        return out
    lines = run.save(parts)
    if not lines:
        return out
    if out != "" and not out.endswith("\n"):
        out += "\n"
    return out + "\n".join(lines) + "\n"


def write_reply(abort: Callable[[], bool], path: str, data: bytes) -> None:
    """Open tn-tool's reply FIFO without blocking (retrying until the script has opened its end, or
    abort() says stop: a killed tn-tool never does) and write the reply. The path is removed
    afterwards, so a killed script leaves nothing behind."""
    try:
        try:
            if not stat.S_ISFIFO(os.lstat(path).st_mode):
                return
        except OSError:
            return
        delay = 0.001
        fd = -1
        while True:
            try:
                fd = os.open(path, os.O_WRONLY | os.O_NONBLOCK | os.O_CLOEXEC | os.O_NOFOLLOW)
                break
            except OSError as e:
                if e.errno not in (errno.ENXIO, errno.EINTR):
                    return
            if abort():
                return
            time.sleep(delay)
            if delay < 0.05:
                delay *= 2
        try:
            view = memoryview(data)
            while len(view) > 0:
                if abort():
                    return
                try:
                    n = os.write(fd, view)
                except BlockingIOError:
                    select.select([], [fd], [], 0.05)
                    continue
                except OSError:
                    return  # EPIPE: the reader went away
                view = view[n:]
        finally:
            os.close(fd)
    finally:
        try:
            os.remove(path)
        except OSError:
            pass


def start_bridge(hooks: Callable[[Any], Any], seq: Optional[Any] = None) -> Bridge:
    """Make the private bridge directory (0700) holding tn-tool and the request FIFO, and start serving."""
    if os.name == "nt":
        raise OSError("the tn-tool bridge needs POSIX named pipes")
    tmp = tempfile.mkdtemp(prefix="toolnexus-freehand-")
    d = os.path.abspath(tmp)
    try:
        os.chmod(d, 0o700)
        p = os.path.join(d, "tn-tool")
        fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o700)
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
            f.write(TN_TOOL_SCRIPT)
        os.chmod(p, 0o700)
        b = Bridge(d, hooks, seq)
        b._start()
        return b
    except BaseException:
        shutil.rmtree(d, ignore_errors=True)
        raise

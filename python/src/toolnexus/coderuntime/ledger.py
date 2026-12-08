"""Process ledger (SPEC 8D.2): one JSON file per runtime child, a stale sweep that kills
only after a start-time match, and the OS probes behind both. Files are shared with the
Go host (same keys, same timestamp format), so either port's sweep can reap the other's."""
from __future__ import annotations

import json
import os
import signal
import subprocess
import tempfile
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional

from .state import procs_dir

_TS = "%Y-%m-%dT%H:%M:%SZ"


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime(_TS)


def parse_ts(s: str) -> Optional[datetime]:
    try:
        return datetime.fromisoformat(s.replace("Z", "+00:00"))
    except (ValueError, AttributeError):
        return None


@dataclass
class Entry:
    """One ledger file: a runtime child this host started. Written before the child runs
    its first script and removed when the child is closed, so a file that outlives its
    host marks a child that may need reaping."""

    pid: int = 0
    startedAt: str = ""  # noqa: N815 - wire keys, shared with the Go host
    procStart: str = ""  # noqa: N815
    hostPid: int = 0  # noqa: N815
    hostStartedAt: str = ""  # noqa: N815
    runtime: str = ""
    runtimeVersion: str = ""  # noqa: N815
    sessionId: str = ""  # noqa: N815
    lastSeenAt: str = ""  # noqa: N815


@dataclass
class ProcInfo(Entry):
    """A ledger entry plus what is true of it right now."""

    path: str = ""
    current: bool = False  # a child of this very host process
    hostAlive: bool = False  # noqa: N815
    childAlive: bool = False  # noqa: N815
    pidReused: bool = False  # noqa: N815 - the pid is live but its start time differs

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d.pop("path", None)
        return d


@dataclass
class ReapResult(ProcInfo):
    """What reap_stale did (or would do) with one entry. action: killed, would-kill,
    removed, would-remove (child gone, pid reused or start time unverifiable)."""

    action: str = ""
    reason: str = ""


# --------------------------------------------------------------------------- OS probes
def proc_start_time(pid: int) -> str:
    """OS start time of pid as RFC 3339 UTC, from `ps -o lstart=` (LC_ALL=C; second
    resolution). The same call records and verifies, so the two compare like for like.
    Raises OSError when the process does not exist."""
    env = dict(os.environ, LC_ALL="C", LANG="C")
    r = subprocess.run(["ps", "-o", "lstart=", "-p", str(pid)], capture_output=True, text=True, env=env)
    s = " ".join(r.stdout.split())
    if r.returncode != 0 or not s:
        raise OSError("no such process")
    try:
        return datetime.strptime(s, "%a %b %d %H:%M:%S %Y").astimezone(timezone.utc).strftime(_TS)
    except ValueError:
        return s


def pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False
    return True


def terminate(pid: int) -> None:
    try:
        os.kill(pid, signal.SIGTERM)
    except OSError:
        pass


def force_kill(pid: int) -> None:
    try:
        os.kill(pid, getattr(signal, "SIGKILL", signal.SIGTERM))
    except OSError:
        pass


_host_start: list[str] = []


def host_started_at() -> str:
    """This process's OS start time in the same format as procStart ('' if unreadable)."""
    if not _host_start:
        try:
            _host_start.append(proc_start_time(os.getpid()))
        except OSError:
            _host_start.append("")
    return _host_start[0]


# --------------------------------------------------------------------------- files
def atomic_write(path: str, data: bytes, perm: int = 0o644) -> None:
    """Write data to a temp file in the same directory and rename it over path."""
    d = os.path.dirname(path)
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=d)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.chmod(tmp, perm)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.remove(tmp)
        except OSError:
            pass
        raise


def _sanitize(s: str) -> str:
    return "".join(c if (c.isascii() and (c.isalnum() or c in "-_.")) else "_" for c in s)


def entry_path(state: str, session_id: str) -> str:
    return str(Path(procs_dir(state)) / (_sanitize(session_id) + ".json"))


def write_entry(state: str, e: Entry) -> None:
    os.makedirs(procs_dir(state), exist_ok=True)
    body = {k: getattr(e, k) for k in Entry.__dataclass_fields__}
    atomic_write(entry_path(state, e.sessionId), json.dumps(body, indent=2).encode())


def remove_entry(state: str, session_id: str) -> None:
    try:
        os.remove(entry_path(state, session_id))
    except OSError:
        pass


def write_entry_if_present(state: str, e: Entry) -> None:
    if not os.path.exists(entry_path(state, e.sessionId)):
        raise FileNotFoundError(e.sessionId)
    write_entry(state, e)


def read_entry(path: str) -> Entry:
    with open(path, "rb") as f:
        raw = json.loads(f.read())
    e = Entry(**{k: raw.get(k, getattr(Entry(), k)) for k in Entry.__dataclass_fields__})
    if not isinstance(e.pid, int) or e.pid <= 0:
        raise ValueError("entry has no pid")
    return e


def _info(path: str, e: Entry) -> ProcInfo:
    pi = ProcInfo(**{k: getattr(e, k) for k in Entry.__dataclass_fields__}, path=path)
    me = host_started_at()
    pi.current = e.hostPid == os.getpid() and (e.hostStartedAt == "" or me == "" or e.hostStartedAt == me)
    pi.hostAlive = _host_alive(e)
    if pid_alive(e.pid):
        pi.childAlive = True
        # The child counts as ours only when its live start time matches; an unreadable
        # start time cannot be verified, so it is never killed.
        try:
            cur, err = proc_start_time(e.pid), False
        except OSError:
            cur, err = "", True
        if err or e.procStart == "" or cur != e.procStart:
            pi.childAlive = False
            pi.pidReused = not err
    return pi


def _host_alive(e: Entry) -> bool:
    if not pid_alive(e.hostPid):
        return False
    if e.hostStartedAt == "":
        return True
    try:
        return proc_start_time(e.hostPid) == e.hostStartedAt
    except OSError:
        return True


def list_procs(state: str = "") -> list[ProcInfo]:
    """Read the ledger under state ('' = the default state dir), oldest first."""
    d = procs_dir(state)
    try:
        names = sorted(os.listdir(d))
    except FileNotFoundError:
        return []
    out: list[ProcInfo] = []
    for n in names:
        p = os.path.join(d, n)
        if not n.endswith(".json") or os.path.isdir(p):
            continue
        try:
            e = read_entry(p)
        except (OSError, ValueError, TypeError):
            continue
        out.append(_info(p, e))
    out.sort(key=lambda p: p.startedAt)
    return out


def reap_stale(state: str = "", older_than: float = 0.0, dry_run: bool = False, *, grace: float = 2.0) -> list[ReapResult]:
    """Kill children whose host is dead, or whose entry has not been refreshed for longer
    than older_than seconds (0 = only dead hosts). Never touches this host's own children.
    A child is killed only when the live process's start time equals the recorded
    procStart; on mismatch (pid reuse) or when the process is gone, the entry is just
    removed. Kill is SIGTERM, then SIGKILL after grace seconds."""
    out: list[ReapResult] = []
    for p in list_procs(state):
        if p.current:
            continue
        stale, reason = False, ""
        if not p.hostAlive:
            stale, reason = True, "host is dead"
        elif older_than > 0:
            t = parse_ts(p.lastSeenAt)
            if t is None or (datetime.now(timezone.utc) - t).total_seconds() > older_than:
                stale, reason = True, "not seen for over %gs" % older_than
        if not stale:
            continue
        r = ReapResult(**{k: getattr(p, k) for k in ProcInfo.__dataclass_fields__}, reason=reason)
        kill = False
        if p.pidReused:
            r.reason = reason + "; pid now belongs to another process (start time differs), nothing killed"
        elif not p.childAlive:
            r.reason = reason + "; child already gone or not verifiable"
        else:
            kill = True
        if kill and dry_run:
            r.action = "would-kill"
        elif kill:
            r.action = "killed"
            kill_gracefully(p.pid, grace)
        elif dry_run:
            r.action = "would-remove"
        else:
            r.action = "removed"
        if not dry_run:
            try:
                os.remove(p.path)
            except OSError:
                pass
        out.append(r)
    return out


def kill_gracefully(pid: int, grace: float) -> None:
    """SIGTERM, wait up to grace seconds, then SIGKILL."""
    terminate(pid)
    deadline = time.monotonic() + grace
    while time.monotonic() < deadline:
        if not pid_alive(pid):
            return
        time.sleep(0.025)
    force_kill(pid)


def sweep_quiet(state: str = "") -> None:
    """The sweep run at client creation: dead hosts only, errors ignored."""
    try:
        reap_stale(state, 0.0, False)
    except Exception:  # noqa: BLE001
        pass

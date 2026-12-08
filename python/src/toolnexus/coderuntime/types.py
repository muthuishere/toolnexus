"""Types of the code-runtime seam (SPEC 8D runtime protocol v1)."""
from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Optional, Protocol

PROTOCOL_VERSION = 1


@dataclass
class CallInfo:
    """Attributes one operation call to the run and session that made it."""

    id: int
    run: str
    session: str
    name: str
    # Opaque host data given as RunOptions.context for the run that made this call.
    context: Any = None


@dataclass
class Operation:
    """One host capability scripts can call as ops.<name>(args). A dotted name (a.b) is
    reachable as ops.a.b(args). `waiting` marks an operation that blocks on a human or
    another slow external party: while a call to it is outstanding the run's time limit
    is paused (host watchdog and engine alike).

    `handler(call: CallInfo, args: dict)` may be sync or async; an exception becomes a
    failed callResult the script can catch."""

    name: str
    handler: Optional[Callable[[CallInfo, dict[str, Any]], Any]] = None
    description: str = ""
    schema: Optional[dict[str, Any]] = None
    waiting: bool = False


@dataclass
class Diagnostic:
    """One pre-flight finding (syntax error or unknown operation)."""

    line: int = 0
    col: int = 0
    message: str = ""
    hint: str = ""

    def __str__(self) -> str:
        s = "%d:%d %s" % (self.line, self.col, self.message)
        if self.hint:
            s += " (did you mean %s?)" % self.hint
        return s


@dataclass
class RunOptions:
    """Tune one run. `timeout` is in seconds (0 = Config.default_timeout); its clock
    pauses while a waiting operation call is outstanding. `detach` makes run() return a
    handle after `detach_after` seconds when the run is still going; collect it with
    Session.poll. `limits` caps the run: max_calls, max_events."""

    input: Any = None
    timeout: float = 0.0
    detach: bool = False
    detach_after: float = 0.0
    limits: Optional[dict[str, int]] = None
    context: Any = None


@dataclass
class RunResult:
    """Outcome of a run or a poll. status is one of running, done, error, cancelled,
    timeout, limit or check (pre-flight diagnostics, nothing ran)."""

    status: str = ""
    done: bool = False
    detached: bool = False
    handle: str = ""
    value: Any = None
    error: str = ""
    events: list[str] = field(default_factory=list)
    diagnostics: list[Diagnostic] = field(default_factory=list)
    limit: str = ""


@dataclass
class Var:
    name: str
    info: dict[str, Any] = field(default_factory=dict)


@dataclass
class SessionOptions:
    """id names the session (default: generated); it is the ledger key. limits are
    session-wide defaults. on_log receives each print() line as it happens."""

    id: str = ""
    limits: Optional[dict[str, int]] = None
    on_log: Optional[Callable[[str, str], None]] = None


class RuntimeUnavailableError(Exception):
    """Raised at creation when an engine is not usable. reason: missing, too-old, broken."""

    def __init__(self, runtime: str, reason: str, *, version: str = "", min_version: str = "", err: Any = None) -> None:
        self.runtime, self.reason, self.version, self.min, self.err = runtime, reason, version, min_version, err
        if reason == "too-old":
            msg = "coderuntime: runtime %r version %s is below the minimum %s" % (runtime, version, min_version)
        elif reason == "missing":
            msg = "coderuntime: runtime %r not found on PATH: %s" % (runtime, err)
        else:
            msg = "coderuntime: runtime %r unusable: %s" % (runtime, err)
        super().__init__(msg)


class SessionLostError(Exception):
    """The engine child died or was killed by the host watchdog; the session's scope is
    gone and the session must be reopened. `timeout` is True when the watchdog killed an
    unresponsive child."""

    def __init__(self, session: str, reason: str, timeout: bool = False) -> None:
        self.session, self.reason, self.timeout = session, reason, timeout
        super().__init__("coderuntime: session %s lost: %s" % (session, reason))


class Session(Protocol):
    """One persistent script scope backed by one engine child."""

    id: str

    async def run(self, src: str, options: Optional[RunOptions] = None, cancel: Optional[asyncio.Event] = None) -> RunResult: ...
    async def check(self, src: str) -> list[Diagnostic]: ...
    async def poll(self, handle: str, wait: float = 0.0) -> RunResult: ...
    async def cancel(self, handle: str) -> bool: ...
    async def vars(self) -> list[Var]: ...
    async def reset(self) -> None: ...
    async def set_operations(self, ops: list[Operation]) -> None: ...
    async def close(self) -> None: ...


class CodeRuntime(Protocol):
    """A resolved engine ready to open sessions."""

    name: str
    version: str

    async def open(self, ops: list[Operation], options: Optional[SessionOptions] = None) -> Session: ...
    async def close(self) -> None: ...

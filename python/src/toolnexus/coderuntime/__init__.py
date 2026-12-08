"""Code runtime (SPEC 8D, runtime protocol v1): execute model-written JavaScript in a
long-lived node or bun child with persistent sessions, detached runs, per-run cancel, a
host watchdog, and a process ledger with a pid-reuse-safe reaper.

node and bun are NOT sandboxes: a script has the engine's full authority. A session is
bound to the event loop that opened it (its subprocess pipes live there).
"""
from __future__ import annotations

from typing import Callable

from .config import MIN_VERSIONS, Config, Engine, parse_version, resolve_engine
from .engine import EngineRuntime, EngineSession, driver_sha256, driver_source, ensure_driver
from .ledger import (
    Entry,
    ProcInfo,
    ReapResult,
    list_procs,
    proc_start_time,
    reap_stale,
    sweep_quiet,
)
from .state import procs_dir, state_dir
from .types import (
    PROTOCOL_VERSION,
    CallInfo,
    CodeRuntime,
    Diagnostic,
    Operation,
    RunOptions,
    RunResult,
    RuntimeUnavailableError,
    Session,
    SessionLostError,
    SessionOptions,
    Var,
)

Factory = Callable[[Config], CodeRuntime]
_registry: dict[str, Factory] = {}


def register(name: str, factory: Factory) -> None:
    """Add a runtime under name (replacing an earlier one)."""
    _registry[name] = factory


def names() -> list[str]:
    return sorted(_registry)


def new(name: str = "", cfg: "Config | None" = None) -> CodeRuntime:
    """Resolve the runtime registered under name ("node", "bun", "auto"; "" is auto). The
    engine and its version are checked now: a missing or too-old engine raises
    RuntimeUnavailableError before any script runs. An unknown name is a ValueError."""
    cfg = cfg or Config()
    name = name or "auto"
    f = _registry.get(name)
    if f is None:
        raise ValueError("coderuntime: unknown runtime %r (registered: %s)" % (name, ", ".join(names())))
    return f(cfg)


def _engine_factory(n: str) -> Factory:
    return lambda cfg: EngineRuntime(resolve_engine(n, cfg), cfg)


for _n in ("node", "bun"):
    register(_n, _engine_factory(_n))


def _auto(cfg: Config) -> CodeRuntime:
    errs = []
    for n in ("node", "bun"):
        try:
            return EngineRuntime(resolve_engine(n, cfg), cfg)
        except RuntimeUnavailableError as e:
            errs.append(str(e))
    raise RuntimeUnavailableError("auto", "missing", err="no usable engine: " + "; ".join(errs))


register("auto", _auto)

__all__ = [
    "MIN_VERSIONS", "PROTOCOL_VERSION", "CallInfo", "CodeRuntime", "Config", "Diagnostic", "Engine",
    "EngineRuntime", "EngineSession", "Entry", "Operation", "ProcInfo", "ReapResult", "RunOptions",
    "RunResult", "RuntimeUnavailableError", "Session", "SessionLostError", "SessionOptions", "Var",
    "driver_sha256", "driver_source", "ensure_driver", "list_procs", "names", "new", "parse_version",
    "proc_start_time", "procs_dir", "reap_stale", "register", "resolve_engine", "state_dir", "sweep_quiet",
]

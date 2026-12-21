"""The harness seam (SPEC 8D.1): one interface a harness style (built in or a host's own)
uses to compose with the host's client instead of replacing it.

A harness projects the toolkit the loop runs (`tools`), the system prompt (`prompt`),
chains hooks after the host's (`hooks`), may ask the client for a few options
(`client_overrides`) and releases what it holds on `close`. No harness set => the client is
byte-identical to one built before this seam existed.

This module never imports a built-in adapter: `toolnexus.harness.freehand` and
`toolnexus.harness.codemode` register themselves when imported (or on first lookup by
name through :func:`lookup_harness`).
"""
from __future__ import annotations

import contextvars
import importlib
import inspect
import threading
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any, Callable, Optional, Protocol, runtime_checkable

from .toolkit import Toolkit

#: Version of the Harness interface. A harness built for another value is refused at
#: registration (:func:`register_harness`).
HARNESS_API = 1


@dataclass
class ClientOverrides:
    """What a harness may ask of the client. They never overwrite a host's budget
    (max_turns, timeout_ms, retries) and never replace a host callback."""

    # Clear `compact_on_overflow` (the style manages its own context).
    disable_compaction: bool = False
    # Turn `stop_recovery` off.
    disable_stop_recovery: bool = False
    # A suggested cap, used ONLY when the host left max_turns unset.
    max_turns: int = 0
    # Chained after the host's on_metric (host first).
    on_metric: Optional[Callable[[dict[str, Any]], Any]] = None
    # Offered a request the provider refused with a status that is not a context overflow
    # (e.g. 400 or 422), at most once per turn, before reactive compaction. `fn(RejectedEvent)`
    # (sync or async) returns None to let the error stand, or a dict with `messages` and/or
    # `send` to retry the call once with it. Layered harnesses are asked in order; the first
    # override wins. Freehand uses it to roll back an edited transcript the provider rejected.
    on_rejected: Optional[Callable[["RejectedEvent"], Any]] = None


@dataclass
class RejectedEvent:
    """Passed to :attr:`ClientOverrides.on_rejected`."""

    turn: int
    #: The provider's HTTP status and (redacted) body, as on `ProviderError`.
    status: int
    body: str
    #: What the refused request carried (the `send` list when one was set).
    messages: list[Any]


@dataclass
class RunInfo:
    """Identifies the run a hook, tool or harness call belongs to. The client sets it for the
    duration of every run / ask / stream (read it with :func:`run_info`), so a harness can
    keep per-run state when one client serves several runs at once."""

    #: Unique per run in this process.
    id: str
    #: The ask / stream id; empty for `run`.
    conversation_id: str = ""
    #: The client's provider style.
    style: str = "openai"
    #: The host's own hooks on the client running this run, before any harness's hooks were
    #: chained on (None when none). A harness that runs tool calls on the model's behalf
    #: (freehand's tn-tool) gates them with these, so they are per run and per client, however
    #: the harness was layered.
    host_hooks: Any = None
    #: Set when the run (or stream) has returned: the "run context ended" signal of §8D.1.
    ended: threading.Event = field(default_factory=threading.Event, repr=False, compare=False)


_RUN_INFO: "contextvars.ContextVar[Optional[RunInfo]]" = contextvars.ContextVar("toolnexus_run_info", default=None)


def run_info() -> Optional[RunInfo]:
    """The :class:`RunInfo` of the run the calling hook / tool belongs to (None outside a run)."""
    return _RUN_INFO.get()


@runtime_checkable
class Harness(Protocol):
    """The seam between the tool-calling loop and a "harness style"."""

    def tools(self, base: Optional[Toolkit]) -> Optional[Toolkit]:
        """The toolkit the loop runs for this turn: base plus the harness's tools (and
        any replaced or hidden ones). base may be None. Called once per run, so it must
        be cheap and must not mutate base."""

    def prompt(self, base: str) -> str:
        """Receives the host's system prompt and returns the one to use."""

    def hooks(self) -> Any:
        """Hooks chained after the host's (see :func:`chain_hooks`). May be None."""

    def client_overrides(self) -> Optional[ClientOverrides]:
        """Options the harness wants on the client; may be None."""

    def close(self) -> Any:
        """Release what the harness holds. MUST be idempotent. May be async."""

    # Optional (SPEC 8D.1), looked up by name when present:
    #
    #   tools_for_run(base) -> Optional[Toolkit]  - like tools(), called once per run with
    #       run_info() set, so a harness can open per-run state; preferred over tools().
    #   end_run(info: RunInfo) -> None            - called synchronously when the run (or stream)
    #       returns, before control goes back to the caller; the run's info.ended is set after it.


@dataclass
class HarnessInfo:
    name: str
    api: int


class UnknownHarnessError(LookupError):
    """A harness name is not registered."""

    def __init__(self, name: str, registered: list[str]) -> None:
        self.name, self.registered = name, registered
        super().__init__("toolnexus: unknown harness %r (registered: %s)" % (name, registered))


class HarnessAPIError(ValueError):
    """A harness is built for another HARNESS_API."""

    def __init__(self, name: str, got: int, want: int) -> None:
        self.name, self.got, self.want = name, got, want
        super().__init__("toolnexus: harness %r targets harnessApi %d, this build is %d" % (name, got, want))


HarnessFactory = Callable[[Any], Harness]
_registry: dict[str, tuple[int, HarnessFactory]] = {}

# Built-in styles that load on first lookup by name (importing registers them).
_BUILTIN_MODULES = {"freehand": "toolnexus.harness.freehand", "codemode": "toolnexus.harness.codemode"}


def register_harness(name: str, api: int, factory: HarnessFactory) -> None:
    """Register a harness style under name. api is the HARNESS_API the adapter was built
    for; any other value is refused (:class:`HarnessAPIError`). Registering a name twice
    replaces the earlier factory."""
    if not name or factory is None:
        raise ValueError("toolnexus: register_harness needs a name and a factory")
    if api != HARNESS_API:
        raise HarnessAPIError(name, api, HARNESS_API)
    _registry[name] = (api, factory)


def unregister_harness(name: str) -> None:
    _registry.pop(name, None)


def lookup_harness(name: str, config: Any = None) -> Harness:
    """Build the harness registered under name with config (a built-in style is imported
    on demand). An unknown name raises :class:`UnknownHarnessError` naming it."""
    if name not in _registry and name in _BUILTIN_MODULES:
        importlib.import_module(_BUILTIN_MODULES[name])
    e = _registry.get(name)
    if e is None:
        raise UnknownHarnessError(name, sorted(_registry))
    return e[1](config)


def harnesses() -> list[HarnessInfo]:
    """The registered harnesses (name + harness API), sorted by name. An empty list means
    only the default loop is available (built-ins register when imported)."""
    return [HarnessInfo(n, e[0]) for n, e in sorted(_registry.items())]


def map_tools(base: Optional[Toolkit], fn: Callable[[Any], Any]) -> Toolkit:
    """A new Toolkit sharing base's MCP and skill sources whose tools are base's passed
    through fn in order (fn returns the tool to keep, possibly replaced, or None to drop
    it). base is not modified; a None base maps to an empty toolkit."""
    if base is None:
        return Toolkit(None, None, [], [], [])
    return base.map_tools(fn)


# --------------------------------------------------------------------------- chain_hooks
def _get(h: Any, name: str) -> Optional[Callable[..., Any]]:
    fn = h.get(name) if isinstance(h, Mapping) else getattr(h, name, None)
    return fn if callable(fn) else None


def _field(o: Any, name: str) -> Any:
    return o.get(name) if isinstance(o, Mapping) else getattr(o, name, None)


async def _call(fn: Callable[..., Any], ev: dict[str, Any]) -> Any:
    r = fn(ev)
    if inspect.isawaitable(r):
        r = await r
    return r


def chain_hooks(*hooks: Any) -> Any:
    """Compose hook sets in argument order (put the host first). before_llm, before_tool and
    after_tool run in sequence, each seeing the previous one's rewrite (a before_tool
    `result` short-circuits the rest); after_llm all run; after_round injections are
    concatenated. Any exception aborts, as for a single hook. None sets and missing fields
    are skipped; the result is None when nothing is set, and a single live set is returned
    unchanged. Hook sets are dicts or attribute objects; each hook may be sync or async."""
    live = [h for h in hooks if h is not None]
    if not live:
        return None
    if len(live) == 1:
        return live[0]

    def pick(name: str) -> list[Callable[..., Any]]:
        return [f for f in (_get(h, name) for h in live) if f is not None]

    bl, al, bt, at, ar = (pick(n) for n in ("before_llm", "after_llm", "before_tool", "after_tool", "after_round"))
    out: dict[str, Any] = {}

    if bl:
        async def before_llm(ev: dict[str, Any]) -> Any:
            ev = dict(ev)
            merged: Optional[dict[str, Any]] = None
            for f in bl:
                ov = await _call(f, ev)
                if not ov:
                    continue
                merged = merged if merged is not None else {}
                for k in ("messages", "tools"):
                    if _field(ov, k) is not None:
                        merged[k] = ev[k] = _field(ov, k)
                # `send`: the messages for THIS call only (never kept); a later hook wins.
                if _field(ov, "send") is not None:
                    merged["send"] = _field(ov, "send")
                if _field(ov, "model"):
                    merged["model"] = ev["model"] = _field(ov, "model")
            return merged
        out["before_llm"] = before_llm

    if al:
        async def after_llm(ev: dict[str, Any]) -> None:
            for f in al:
                await _call(f, dict(ev))
        out["after_llm"] = after_llm

    if bt:
        async def before_tool(ev: dict[str, Any]) -> Any:
            ev = dict(ev)
            merged: Optional[dict[str, Any]] = None
            for f in bt:
                ov = await _call(f, ev)
                if not ov:
                    continue
                merged = merged if merged is not None else {}
                if _field(ov, "result") is not None:
                    merged["result"] = _field(ov, "result")
                    return merged
                if _field(ov, "args") is not None:
                    merged["args"] = ev["args"] = _field(ov, "args")
            return merged
        out["before_tool"] = before_tool

    if at:
        async def after_tool(ev: dict[str, Any]) -> Any:
            ev = dict(ev)
            merged: Optional[dict[str, Any]] = None
            for f in at:
                ov = await _call(f, ev)
                if not ov:
                    continue
                merged = merged if merged is not None else {}
                if _field(ov, "result") is not None:
                    merged["result"] = ev["result"] = _field(ov, "result")
                if _field(ov, "args") is not None:
                    merged["args"] = ev["args"] = _field(ov, "args")
            return merged
        out["after_tool"] = after_tool

    if ar:
        async def after_round(ev: dict[str, Any]) -> Any:
            merged: Optional[dict[str, Any]] = None
            for f in ar:
                inj = await _call(f, dict(ev))
                if not inj:
                    continue
                merged = merged if merged is not None else {"inject": []}
                merged["inject"].extend(_field(inj, "inject") or [])
            return merged
        out["after_round"] = after_round

    return out

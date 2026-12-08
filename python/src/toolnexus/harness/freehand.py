"""FreehandClient: an OPT-IN client style modelled on Microsoft's FreeHand.

A tiny prompt, one shell tool (``bash``) and a ``history`` tool that lets the model prune its
own context. Built only on the public toolnexus API; core is untouched. There is no automatic
compaction and no stop-recovery: the model manages its own context.
"""
from __future__ import annotations

import asyncio
import inspect
import os
import shutil
import signal as _signal
import sys
import threading
from dataclasses import dataclass, replace
from typing import Any, Callable, Optional, Sequence

from ..client import RunResult, create_client
from ..seam import HARNESS_API, ClientOverrides, chain_hooks, map_tools, register_harness
from ..toolkit import create_toolkit
from ..types import Tool, ToolResult

PROMPT = (
    "You have one tool, bash, for a persistent shell-like environment: run commands, write "
    "scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to "
    "manage: when old tool output is no longer needed, call history with prune=true to replace "
    "it with a stub. Work until the task is done, then answer briefly."
)

PRUNED_STUB = "[pruned by model]"

_WARNING = (
    "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the "
    "model manages its own context. Set acknowledge_trusted to silence."
)
_warned = False


def _warn_once() -> None:
    global _warned
    if _warned:
        return
    _warned = True
    print(_WARNING, file=sys.stderr)


class FreehandClient:
    """Wraps a toolnexus Client + a private two-tool toolkit (bash, history)."""

    def __init__(self, client: Any, toolkit: Any) -> None:
        self._client = client
        self._toolkit = toolkit

    @property
    def toolkit(self) -> Any:
        return self._toolkit

    async def run(self, prompt: str, **kwargs: Any) -> RunResult:
        return await self._client.run(prompt, self._toolkit, **kwargs)


async def create_freehand_client(
    *,
    shell: Optional[Sequence[str]] = None,
    cwd: Optional[str] = None,
    acknowledge_trusted: bool = False,
    **client_options: Any,
) -> FreehandClient:
    """Build a FreehandClient. ``client_options`` are passed to ``create_client``
    (``system_prompt`` and ``hooks`` are owned by this style and overwritten)."""
    if not acknowledge_trusted:
        _warn_once()
    sh = list(shell) if shell else ["bash", "-lc"]
    state = {"pruned": False}
    tk = await create_toolkit(builtins=False)

    async def bash(args: dict, ctx: Any = None) -> ToolResult:
        secs = 120.0
        v = args.get("timeout_seconds")
        if isinstance(v, (int, float)) and not isinstance(v, bool) and v > 0:
            secs = float(v)
        proc = await asyncio.create_subprocess_exec(
            *sh, str(args.get("command")),
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT, cwd=cwd,
        )
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=secs)
        except asyncio.TimeoutError:
            proc.kill()
            out, _ = await proc.communicate()
            return ToolResult(output=out.decode(errors="replace") + "\n[exit: signal: killed]", is_error=False)
        text = out.decode(errors="replace")
        if proc.returncode != 0:
            return ToolResult(output=text + "\n[exit: exit status %d]" % proc.returncode, is_error=False)
        return ToolResult(output=text, is_error=False)

    async def history(args: dict, ctx: Any = None) -> ToolResult:
        state["pruned"] = True
        return ToolResult(output="ok: older tool output will be stubbed", is_error=False)

    tk.register(
        Tool(
            name="bash",
            description="Run a shell command; returns combined stdout/stderr.",
            input_schema={
                "type": "object",
                "required": ["command"],
                "properties": {"command": {"type": "string"}, "timeout_seconds": {"type": "number"}},
            },
            source="custom",
            execute=bash,
        ),
        Tool(
            name="history",
            description="Prune stale tool output from your own context (prune=true).",
            input_schema={"type": "object", "properties": {"prune": {"type": "boolean"}}},
            source="custom",
            execute=history,
        ),
    )

    def before_llm(ev: dict) -> Optional[dict]:
        if not state["pruned"]:
            return None
        msgs = ev["messages"]
        out = []
        for i, m in enumerate(msgs):
            if isinstance(m, dict) and m.get("role") == "tool" and i < len(msgs) - 2:
                out.append({**m, "content": PRUNED_STUB})
            else:
                out.append(m)
        return {"messages": out}

    client_options["system_prompt"] = PROMPT
    client_options["hooks"] = {"before_llm": before_llm}
    return FreehandClient(create_client(**client_options), tk)

# =========================================================================== #
# Harness adapter (SPEC 8D.1): freehand over the HOST's client and toolkit.
#
#     client = attach(host_client, FreehandOptions(acknowledge_trusted=True))
#     await client.run("...", host_toolkit)   # MCP tools and skills stay callable
#
# It appends to the host's system prompt, chains after the host's hooks, and registers
# `bash` as a normal toolkit tool, so permission rules, before_tool/after_tool and turn
# cancellation apply to it. The stand-alone `create_freehand_client` above is the
# deprecated one-release alias and is NOT re-based on this adapter.
# =========================================================================== #

#: The prompt used when hide_other_builtins makes bash the model's only built-in tool.
ONE_TOOL_PROMPT = (
    "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, "
    "inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old "
    "tool output is no longer needed, call history with drop=[call ids] to replace those results with "
    "stubs. Work until the task is done, then answer briefly."
)

#: The default text: it adds bash and history to whatever else the host provides.
ADAPTER_PROMPT = (
    "You also have bash, for running shell commands, writing scripts and inspecting files (set "
    "timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no "
    "longer needed, call history with drop=[call ids] to replace those results with short stubs. Work "
    "until the task is done, then answer briefly."
)

_ADAPTER_WARNING = (
    "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context "
    "(host permission rules and hooks still apply). Set acknowledge_trusted to silence."
)
_adapter_warned = False

PROMPT_APPEND, PROMPT_PREPEND, PROMPT_REPLACE = "append", "prepend", "replace"


@dataclass
class MeterUsage:
    """One model call's usage as the meter sees it."""

    model: str = ""
    context_tokens: int = 0
    prompt_tokens: int = 0
    completion_tokens: int = 0
    cache_read_tokens: int = 0
    cache_write_tokens: int = 0
    cache_hit_share: float = 0.0


@dataclass
class MeterOptions:
    """Turns on the per-turn meter line. `cost` prices one call; return None when the price
    is unknown (the line then says "cost n/a", never 0)."""

    cost: Optional[Callable[[MeterUsage], Optional[float]]] = None


@dataclass
class PruneEvent:
    """One batched prune: the call ids whose results were actually replaced by stubs this
    turn, and the turn counter it happened on."""

    turn: int
    stubbed: list[str]


@dataclass
class FreehandOptions:
    """Adapter configuration.

    dir: working directory of bash ('' = the process's). shell: command prefix, default
    ["bash", "-lc"] (Windows is unverified). acknowledge_trusted silences the one-time
    warning; it does NOT bypass any gate. prompt overrides the freehand prompt text and
    prompt_mode places it (append default, prepend, replace). hide_other_builtins drops
    the toolkit's other built-in tools (true FreeHand: one tool); MCP tools, skills and
    custom tools are kept. prune_every_turns batches history drops (0 = 4, 1 = next call).
    on_prune is told which ids were actually stubbed. meter adds one line per turn.
    keep_host_compaction leaves the host's compact_on_overflow and stop_recovery on.
    max_turns is suggested when the host set none; a host max_turns always wins."""

    dir: str = ""
    shell: Optional[Sequence[str]] = None
    acknowledge_trusted: bool = False
    prompt: str = ""
    prompt_mode: str = PROMPT_APPEND
    hide_other_builtins: bool = False
    prune_every_turns: int = 0
    on_prune: Optional[Callable[[PruneEvent], Any]] = None
    meter: Optional[MeterOptions] = None
    keep_host_compaction: bool = False
    max_turns: int = 0


class ShellMissingError(Exception):
    """The configured shell is not installed (raised when the adapter is created)."""

    def __init__(self, shell: str, err: Any = None) -> None:
        self.shell, self.err = shell, err
        super().__init__("toolnexus/freehand: shell %r not found: %s" % (shell, err))


def _stub_text(call_id: str) -> str:
    return "[pruned by model: call %s]" % call_id


def _blocks(content: Any) -> list[dict[str, Any]]:
    return [b for b in content if isinstance(b, dict)] if isinstance(content, list) else []


def _tool_result_ids(msgs: Sequence[Any]) -> list[str]:
    """Call ids of tool results in transcript order, for both the OpenAI (role "tool") and
    Anthropic (tool_result blocks) transcript shapes."""
    ids: list[str] = []
    for m in msgs:
        if not isinstance(m, dict):
            continue
        if m.get("role") == "tool":
            if m.get("tool_call_id"):
                ids.append(m["tool_call_id"])
            continue
        for b in _blocks(m.get("content")):
            if b.get("type") == "tool_result" and b.get("tool_use_id"):
                ids.append(b["tool_use_id"])
    return ids


def _stub_messages(msgs: Sequence[Any], ids: set[str]) -> tuple[list[Any], int]:
    """A copy of msgs with the given ids' results replaced by stubs, and how many it
    replaced. The input is not mutated."""
    out: list[Any] = []
    n = 0
    for m in msgs:
        if not isinstance(m, dict):
            out.append(m)
            continue
        if m.get("role") == "tool":
            cid = m.get("tool_call_id")
            if cid in ids:
                out.append({**m, "content": _stub_text(cid)})
                n += 1
            else:
                out.append(m)
            continue
        bs = _blocks(m.get("content"))
        changed = False
        nb: list[Any] = []
        for b in bs:
            if b.get("type") == "tool_result" and b.get("tool_use_id") in ids:
                nb.append({**b, "content": _stub_text(b["tool_use_id"])})
                changed = True
                n += 1
            else:
                nb.append(b)
        out.append({**m, "content": nb} if changed else m)
    return out, n


class History:
    """The shared state of the history tool and its prune hook: the call ids the model asked
    to drop, queued until the next batch boundary, and the ids already stubbed (re-applied
    every turn so the prompt prefix stays stable). `every` is the batch size: queued drops
    are applied at most once per that many model calls (<= 1 applies on the next call)."""

    def __init__(self, every: int = 1, on_prune: Optional[Callable[[PruneEvent], Any]] = None) -> None:
        self.every = max(1, every)
        self.on_prune = on_prune
        self._lock = threading.Lock()
        self._pending: list[str] = []
        self._prune_all = False
        self._applied: set[str] = set()
        self._turn = 0
        self._last_apply = 0

    def tool(self) -> Tool:
        """The model-facing history tool. {"drop": ["call_1", ...]} queues those tool results to
        be replaced by stubs; the deprecated {"prune": true} queues every tool result outside
        the last two messages. The result's metadata["history"] carries the queued ids so a
        host's after_tool hook (which also sees the call's own id) can audit what the model
        dropped."""

        async def execute(args: dict, ctx: Any = None) -> ToolResult:
            ids: list[str] = []
            raw = args.get("drop")
            if isinstance(raw, list):
                ids = [s for s in (str(v).strip() for v in raw) if s]
            prune = args.get("prune") is True
            if not ids and not prune:
                return ToolResult(output="nothing to drop: pass drop=[call ids]", is_error=True)
            with self._lock:
                self._pending.extend(ids)
                if prune:
                    self._prune_all = True
            return ToolResult(
                output="ok: %d tool result(s) queued to be stubbed" % len(ids), is_error=False,
                metadata={"history": {"drop": ids, "pruneAll": prune}},
            )

        return Tool(
            name="history",
            description="Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool "
            "results with short stubs (applied in batches, not immediately).",
            input_schema={"type": "object", "properties": {
                "drop": {"type": "array", "items": {"type": "string"}, "description": "tool call ids whose results to stub"},
                "prune": {"type": "boolean", "description": "deprecated: stub every tool result except the last two messages"}}},
            source="custom", execute=execute,
        )

    def hook(self) -> dict[str, Any]:
        """The prune hook: it rewrites the outgoing messages so applied ids carry stubs. Queued
        ids are applied only when at least `every` model calls have passed since the last
        batch, so the prefix changes rarely. Stubbing never removes a message, so no tool
        result is orphaned."""

        def before_llm(ev: dict[str, Any]) -> Optional[dict[str, Any]]:
            msgs = ev["messages"]
            with self._lock:
                self._turn += 1
                stubbed: list[str] = []
                if (self._pending or self._prune_all) and self._turn - self._last_apply >= self.every:
                    present = _tool_result_ids(msgs)
                    want = set(self._pending)
                    if self._prune_all:
                        want.update(_tool_result_ids(msgs[: max(0, len(msgs) - 2)]))
                    for cid in present:
                        if cid in want and cid not in self._applied:
                            self._applied.add(cid)
                            stubbed.append(cid)
                    self._pending, self._prune_all, self._last_apply = [], False, self._turn
                    stubbed.sort()
                if not self._applied:
                    return None
                out, n = _stub_messages(msgs, self._applied)
                turn = self._turn
            if self.on_prune is not None and stubbed:
                self.on_prune(PruneEvent(turn=turn, stubbed=stubbed))
            return {"messages": out} if n else None

        return {"before_llm": before_llm}


def history_hook(h: History) -> dict[str, Any]:
    """The exported building block: a prune hook over h, for hosts that compose their own
    harness."""
    return h.hook()


def _human_tokens(n: int) -> str:
    if n >= 1000:
        s = "%.1f" % (n / 1000)
        return (s[:-2] if s.endswith(".0") else s) + "k"
    return str(n)


_METER_PREFIX = "[meter] context "


class _Meter:
    """Keeps the previous llm call's usage and renders the one-line meter."""

    def __init__(self, cost: Optional[Callable[[MeterUsage], Optional[float]]]) -> None:
        self.cost = cost
        self.last: Optional[MeterUsage] = None

    def observe(self, ev: dict[str, Any]) -> None:
        if ev.get("event") != "llm" or ev.get("status") == "error":
            return
        u = MeterUsage(
            model=ev.get("model") or "", prompt_tokens=int(ev.get("prompt_tokens") or 0),
            completion_tokens=int(ev.get("completion_tokens") or 0),
            cache_read_tokens=int(ev.get("cache_read_tokens") or 0),
            cache_write_tokens=int(ev.get("cache_write_tokens") or 0),
            cache_hit_share=float(ev.get("cache_hit_share") or 0.0),
        )
        if u.cache_hit_share > 0 and u.cache_read_tokens > 0:
            u.context_tokens = int(round(u.cache_read_tokens / u.cache_hit_share))
        else:
            u.context_tokens = u.prompt_tokens + u.cache_write_tokens
        self.last = u

    def line(self) -> str:
        u = self.last
        if u is None:
            return ""
        cache = "n/a"
        if u.cache_read_tokens + u.cache_write_tokens > 0:
            cache = "%.0f%%" % (u.cache_hit_share * 100)
        cost = "n/a"
        if self.cost is not None:
            usd = self.cost(u)
            if usd is not None:
                cost = "$%.4f" % usd
        return "%s%s tokens | cache hit %s | cost %s" % (_METER_PREFIX, _human_tokens(u.context_tokens), cache, cost)

    def hook(self) -> dict[str, Any]:
        """Adds the meter line as the trailing user message of the request. Python keeps a
        before_llm rewrite as the working transcript, so the previous turn's line is dropped
        first: exactly one meter line rides on any request. Nothing is added before the first
        call has reported usage."""

        def before_llm(ev: dict[str, Any]) -> Optional[dict[str, Any]]:
            line = self.line()
            if not line:
                return None
            msgs = [m for m in ev["messages"]
                    if not (isinstance(m, dict) and m.get("role") == "user" and isinstance(m.get("content"), str)
                            and m["content"].startswith(_METER_PREFIX))]
            return {"messages": [*msgs, {"role": "user", "content": line}]}

        return {"before_llm": before_llm}


def _signal_task(sig: Any) -> Optional["asyncio.Future[Any]"]:
    """A task that finishes when the turn's cancel token fires (an asyncio.Event, or anything
    with is_set())."""
    if sig is None:
        return None
    wait = getattr(sig, "wait", None)
    if wait is not None and inspect.iscoroutinefunction(wait):
        return asyncio.ensure_future(wait())
    is_set = getattr(sig, "is_set", None)
    if is_set is None:
        return None

    async def poll() -> None:
        while not is_set():
            await asyncio.sleep(0.05)

    return asyncio.ensure_future(poll())


def _kill_group(proc: "asyncio.subprocess.Process") -> None:
    """SIGKILL the shell's whole process group, so a cancelled turn also stops the children the
    shell started (a plain kill only reaches the shell and leaves `sleep` holding the pipe)."""
    try:
        os.killpg(proc.pid, _signal.SIGKILL)
    except (OSError, AttributeError):
        try:
            proc.kill()
        except ProcessLookupError:
            pass


def _exit_text(rc: int) -> str:
    if rc < 0:
        names = {9: "killed", 15: "terminated", 2: "interrupt", 6: "aborted", 11: "segmentation fault"}
        return "signal: " + names.get(-rc, str(-rc))
    return "exit status %d" % rc


def bash_tool(dir: str, shell: Sequence[str]) -> Tool:  # noqa: A002
    """The bash tool: runs the command in its own process group and stops it (and its
    children) when the turn's cancel token fires, when the tool task is cancelled, or at
    timeout_seconds."""
    sh = list(shell)

    async def execute(args: dict, ctx: Any = None) -> ToolResult:
        secs = 120.0
        v = args.get("timeout_seconds")
        if isinstance(v, (int, float)) and not isinstance(v, bool) and v > 0:
            secs = float(v)
        sig = getattr(ctx, "signal", None)
        if sig is not None and getattr(sig, "is_set", lambda: False)():
            return ToolResult(output="\n[cancelled]", is_error=True)
        proc = await asyncio.create_subprocess_exec(
            *sh, str(args.get("command")), stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
            cwd=dir or None, start_new_session=True,
        )
        buf = bytearray()

        async def pump() -> None:
            while True:
                chunk = await proc.stdout.read(65536)
                if not chunk:
                    return
                buf.extend(chunk)

        pumper = asyncio.ensure_future(pump())
        waiter = asyncio.ensure_future(proc.wait())
        sigt = _signal_task(sig)
        try:
            done, _ = await asyncio.wait({waiter, *([sigt] if sigt else [])}, timeout=secs, return_when=asyncio.FIRST_COMPLETED)
            cancelled = sigt is not None and sigt in done and waiter not in done
            timed_out = not done
            if waiter not in done:
                _kill_group(proc)
                await asyncio.wait_for(waiter, 5)
            try:  # the shell is gone; give its pipe a moment to drain (a stray background child may hold it)
                await asyncio.wait_for(asyncio.shield(pumper), 2)
            except (asyncio.TimeoutError, Exception):  # noqa: BLE001
                pass
        except BaseException:
            _kill_group(proc)
            raise
        finally:
            pumper.cancel()
            if sigt is not None:
                sigt.cancel()
        out = bytes(buf).decode(errors="replace")
        if cancelled:
            return ToolResult(output=out + "\n[cancelled]", is_error=True)
        if timed_out:
            return ToolResult(output=out + "\n[exit: signal: killed]", is_error=False)
        rc = proc.returncode or 0
        if rc != 0:
            return ToolResult(output=out + "\n[exit: %s]" % _exit_text(rc), is_error=False)
        return ToolResult(output=out, is_error=False)

    return Tool(
        name="bash", description="Run a shell command; returns combined stdout/stderr.",
        input_schema={"type": "object", "required": ["command"], "properties": {
            "command": {"type": "string"}, "timeout_seconds": {"type": "number"}}},
        source="custom", execute=execute,
    )


def freehand_tools(options: Optional[FreehandOptions], history: History) -> list[Tool]:
    """The building blocks without an adapter: the bash tool for options and the history tool of
    `history` (which may be shared with :func:`history_hook`)."""
    o = options or FreehandOptions()
    return [bash_tool(o.dir, list(o.shell) if o.shell else ["bash", "-lc"]), history.tool()]


class Freehand:
    """The freehand harness (SPEC 8D.1), registered as "freehand". Raises
    :class:`ShellMissingError` at creation when the configured shell is absent."""

    def __init__(self, options: Optional[FreehandOptions] = None, **fields: Any) -> None:
        global _adapter_warned
        o = replace(options, **fields) if options is not None else FreehandOptions(**fields)
        self.options = o
        self.shell = list(o.shell) if o.shell else ["bash", "-lc"]
        if shutil.which(self.shell[0]) is None:
            raise ShellMissingError(self.shell[0], "executable file not found in $PATH")
        if not o.acknowledge_trusted and not _adapter_warned:
            _adapter_warned = True
            print(_ADAPTER_WARNING, file=sys.stderr)
        self.history = History(o.prune_every_turns or 4, o.on_prune)
        hooks = [self.history.hook()]
        self._meter: Optional[_Meter] = None
        if o.meter is not None:
            self._meter = _Meter(o.meter.cost)
            hooks.append(self._meter.hook())
        self._hooks = chain_hooks(*hooks)
        self._closed = False

    def tools(self, base: Any) -> Any:
        """base (may be None) with bash replacing the builtin bash in place (keeping its
        hints, so rules keyed on the name still apply) or added when absent, plus history.
        base is not modified."""
        bash, hist = freehand_tools(self.options, self.history)
        replaced = []

        def fn(t: Tool) -> Optional[Tool]:
            if t.name == "bash":
                replaced.append(1)
                return replace(bash, hints=t.hints)
            if self.options.hide_other_builtins and t.source == "builtin":
                return None
            return t

        out = map_tools(base, fn)
        if not replaced:
            out.register(bash)
        out.register(hist)
        return out

    def prompt(self, base: str) -> str:
        p = self.options.prompt or (ONE_TOOL_PROMPT if self.options.hide_other_builtins else ADAPTER_PROMPT)
        if self.options.prompt_mode == PROMPT_REPLACE or not base:
            return p
        if self.options.prompt_mode == PROMPT_PREPEND:
            return p + "\n\n" + base
        return base + "\n\n" + p

    def hooks(self) -> Any:
        """The prune hook, then the meter."""
        return self._hooks

    def client_overrides(self) -> ClientOverrides:
        keep = self.options.keep_host_compaction
        return ClientOverrides(
            disable_compaction=not keep, disable_stop_recovery=not keep, max_turns=self.options.max_turns,
            on_metric=self._meter.observe if self._meter is not None else None,
        )

    def close(self) -> None:
        """Idempotent; the adapter holds nothing to release."""
        self._closed = True


def attach(client: Any, options: Optional[FreehandOptions] = None, **fields: Any) -> Any:
    """The host's client with freehand layered on (host hooks, prompt and budgets intact)."""
    return client.with_harness(Freehand(options, **fields))


def _factory(cfg: Any) -> Freehand:
    if cfg is None:
        return Freehand()
    if isinstance(cfg, FreehandOptions):
        return Freehand(cfg)
    if isinstance(cfg, dict):
        return Freehand(FreehandOptions(**cfg))
    raise TypeError("toolnexus/freehand: config must be FreehandOptions, got %s" % type(cfg).__name__)


register_harness("freehand", HARNESS_API, _factory)

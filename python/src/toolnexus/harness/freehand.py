"""Freehand: an OPT-IN harness style modelled on Microsoft's FreeHand (SPEC 8D freehand).

The model gets a shell, its own context and a meter, and decides everything else. It is a harness
adapter: it runs over the HOST's client and the HOST's toolkit, appends to the host's system prompt,
chains after the host's hooks, and registers ``bash`` as a normal toolkit tool so permission rules,
before_tool/after_tool and turn cancellation apply to it.

By default the model sees exactly one tool, ``bash`` (plus any relay tools). Every other host tool (MCP,
custom, native, HTTP, A2A, media, skill) stays callable from bash through the ``tn-tool`` command
(``tn-tool list [PREFIX] | help NAME | call NAME '<json>'``), gated by the host's hooks like a model call. The
model's context is the file ``<state_dir>/transcript.json``: the harness writes it after every turn, and
when the model edits it with bash, the edited version is what is sent next. The host's conversation
store keeps the unedited messages. ``keep_tools=True`` restores the 0.32 surface.

    client = attach(host_client, FreehandOptions(acknowledge_trusted=True))
    await client.run("...", host_toolkit)   # MCP tools and skills reachable via tn-tool
    await client.close()                    # removes the tn-tool bridge and temp state

The stand-alone :func:`create_freehand_client` is deprecated: a thin wrapper over the adapter.
"""
from __future__ import annotations

import asyncio
import inspect
import itertools
import math
import os
import shutil
import signal as _signal
import sys
import threading
import time
from dataclasses import dataclass, replace
from datetime import datetime
from typing import Any, Callable, Optional, Sequence

from ..client import RunResult, create_client
from ..seam import HARNESS_API, ClientOverrides, RejectedEvent, RunInfo, chain_hooks, map_tools, register_harness, run_info
from ..toolkit import create_toolkit
from ..types import Tool, ToolContext, ToolResult
from . import freehand_core as _core
from .freehand_bridge import Bridge, ToolSet, start_bridge
from .freehand_core import (
    ATTACHMENTS_HEADER,
    BASH_DESCRIPTION,
    BASH_LEGACY_DESCRIPTION,
    DEFAULT_IMAGE_MAX_BYTES,
    DEFAULT_TIMEOUT_S,
    DEFAULT_TOOL_OUTPUT_MAX_CHARS,
    HISTORY_SENTENCE,
    HOOKS_NOTICE,
    KEEP_TOOLS_ADAPTER_PROMPT,
    KEEP_TOOLS_PROMPT,
    PROMPT_APPEND,
    PROMPT_PREPEND,
    PROMPT_REPLACE,
    SKILLS_HEADER,
    SYSTEM_PROMPT,
    SYSTEM_PROMPT_WITH_HISTORY,
    TRANSCRIPT_PLACEHOLDER,
    CtxInfo,
    FreehandOptions,
    MeterOptions,
    MeterUsage,
    PruneEvent,
    RunState,
    TranscriptEdit,
    bash_result,
    cap_output,
    filter_env,
    safe_dir_name,
    skill_lines,
    swap_core,
    tools_line,
)

#: Kept for the 0.32 names: the KeepTools prompts.
ONE_TOOL_PROMPT = KEEP_TOOLS_PROMPT
ADAPTER_PROMPT = KEEP_TOOLS_ADAPTER_PROMPT

_ADAPTER_WARNING = (
    "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context "
    "(host permission rules and hooks still apply). Set acknowledge_trusted to silence."
)
_adapter_warned = False
_hooks_warned = False
#: Where the one-time notices go (None = sys.stderr); tests redirect it.
warn_out: Any = None


def _emit(msg: str) -> None:
    print(msg, file=warn_out if warn_out is not None else sys.stderr)


def set_warn_output_for_test(stream: Any) -> Callable[[], None]:
    """Redirect the one-time notices to stream and re-arm them; returns the restore function."""
    global warn_out, _adapter_warned, _hooks_warned
    old = warn_out
    warn_out, _adapter_warned, _hooks_warned = stream, False, False

    def restore() -> None:
        global warn_out
        warn_out = old

    return restore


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
                metadata={"history": {"drop": ids or None, "pruneAll": prune}},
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




def _posix_shell(prog: str) -> bool:
    return os.path.basename(prog) in ("bash", "sh", "dash", "zsh", "ksh", "ash", "busybox")


def _number_arg(args: dict, key: str) -> Optional[float]:
    v = args.get(key)
    if isinstance(v, bool):
        return None
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v.strip())
        except ValueError:
            return None
    return None


def _is_system(m: Any) -> bool:
    return isinstance(m, dict) and m.get("role") == "system"


class Freehand:
    """The freehand harness (SPEC 8D freehand), registered as "freehand". Raises
    :class:`ShellMissingError` at creation when the configured shell is absent. Calls made through
    tn-tool pass ``options.hooks``; use :func:`attach` to gate them with the host client's hooks."""

    def __init__(self, options: Optional[FreehandOptions] = None, _notice: bool = True, **fields: Any) -> None:
        global _adapter_warned, _hooks_warned
        o = replace(options, **fields) if options is not None else FreehandOptions(**fields)
        self.o = o
        self.options = o
        self.shell = list(o.shell) if o.shell else ["bash", "-lc"]
        if shutil.which(self.shell[0]) is None:
            raise ShellMissingError(self.shell[0], "executable file not found in $PATH")
        every = o.prune_every_turns or 4
        self.history = History(every, o.on_prune)
        self._meter: Optional[_Meter] = None
        self._lock = threading.RLock()
        self._bridge: Optional[Bridge] = None
        self._bridge_err: Optional[Exception] = None
        self._seq = itertools.count(1)
        self._fallback_warned = False
        self._state_warned = False
        self.runs: dict[str, RunState] = {}
        self.busy: dict[str, int] = {}
        self.temp_root = ""
        if o.keep_tools:
            hooks = [self.history.hook()]
            if o.meter is not None:
                self._meter = _Meter(o.meter.cost)
                hooks.append(self._meter.hook())
            self._hooks = chain_hooks(*hooks)
        else:
            self._hooks = self.transcript_hooks()
        if not o.acknowledge_trusted and not _adapter_warned:
            _adapter_warned = True
            _emit(_ADAPTER_WARNING)
        if _notice and not o.keep_tools and o.hooks is None and not _hooks_warned:
            _hooks_warned = True
            _emit(HOOKS_NOTICE)

    # ------------------------------------------------------------------ small facts
    def work_dir(self) -> str:
        d = self.o.dir or os.getcwd()
        return os.path.abspath(d)

    def max_chars(self) -> int:
        n = self.o.tool_output_max_chars
        if n < 0:
            return 0
        if n == 0:
            return DEFAULT_TOOL_OUTPUT_MAX_CHARS
        return n

    def core_text(self) -> str:
        """The prompt text prompt() places: options.prompt, else SYSTEM_PROMPT (with the history
        sentence under keep_history_tool; keep_tools: the 0.32 ADAPTER_PROMPT, or ONE_TOOL_PROMPT with
        hide_other_builtins)."""
        o = self.o
        if o.prompt:
            return o.prompt
        if not o.keep_tools:
            return SYSTEM_PROMPT_WITH_HISTORY if o.keep_history_tool else SYSTEM_PROMPT
        return KEEP_TOOLS_PROMPT if o.hide_other_builtins else KEEP_TOOLS_ADAPTER_PROMPT

    def prompt(self, base: str) -> str:
        p = self.core_text()
        if self.o.prompt_mode == PROMPT_REPLACE or not base:
            return p
        if self.o.prompt_mode == PROMPT_PREPEND:
            return p + "\n\n" + base
        return base + "\n\n" + p

    def hooks(self) -> Any:
        """The transcript hooks (keep_tools: the prune hook, then the 0.32 meter)."""
        return self._hooks

    def client_overrides(self) -> ClientOverrides:
        o = self.o
        if o.keep_tools:
            keep = o.keep_host_compaction
            return ClientOverrides(
                disable_compaction=not keep, disable_stop_recovery=not keep, max_turns=o.max_turns,
                on_metric=self._meter.observe if self._meter is not None else None,
            )
        return ClientOverrides(disable_stop_recovery=not o.keep_host_compaction, max_turns=o.max_turns,
                               on_rejected=self.on_rejected)

    def bridge_hooks(self, info: Optional[RunInfo]) -> Any:
        """The hooks a tn-tool call of the run passes: options.hooks, else the host hooks of the client
        running that run (however the adapter was layered)."""
        if self.o.hooks is not None:
            return self.o.hooks
        return info.host_hooks if info is not None else None

    def bridge_dir(self) -> str:
        """The tn-tool directory, "" before the first run with bridged tools and after close."""
        with self._lock:
            return self._bridge.dir if self._bridge is not None else ""

    # ------------------------------------------------------------------ tools
    def tools(self, base: Any) -> Any:
        return self.tools_for_run(base)

    def tools_for_run(self, base: Any) -> Any:
        """By default the result offers exactly bash (then history with keep_history_tool), plus base's
        relay tools (the host executes those, so they cannot run in a shell). Builtins other than bash
        are dropped; every other tool of base is bridged: reachable from bash through tn-tool, not
        offered to the model. It also opens the run's state (transcript.json) and carries the run's
        system prompt (the transcript path filled in) in place of the core skills catalog. With
        keep_tools it is the 0.32 mapping. base is not modified."""
        if self.o.keep_tools:
            return self._keep_tools(base)
        bash_hints = None
        relays: list[Tool] = []
        bridged: list[Tool] = []
        kept: list[Tool] = []
        for t in (base.tools() if base is not None else []):
            if self._keep_model_tool(t.name):
                kept.append(t)
            elif t.name == "bash":
                bash_hints = t.hints  # replaced in place, keeping its hints
            elif t.source == "relay":
                relays.append(t)
            elif t.source == "builtin":
                pass
            else:
                bridged.append(t)
        br: Optional[Bridge] = None
        set_: Optional[ToolSet] = None
        fell_back = False
        if bridged:
            try:
                br = self._ensure_bridge()
            except Exception as e:  # noqa: BLE001
                if not self._fallback_warned:
                    self._fallback_warned = True
                    _emit("toolnexus/freehand: %s; offering the host tools as model tools (KeepTools) instead" % e)
                fell_back = True
            else:
                set_ = ToolSet(base, bridged)
        st = self.attach_run(run_info(), base, set_, fell_back)
        if fell_back:
            return self._fallback_tools(base)
        bash = self._bash_tool(br, set_)
        bash = replace(bash, hints=bash_hints)
        out = map_tools(base, lambda t: None)
        out.register(bash)
        if self.o.keep_history_tool:
            out.register(self.history.tool())
        out.register(*kept)
        out.register(*relays)
        path = self.o.transcript_path_in_shell
        if path == "" and st is not None:
            path = st.transcript_path()

        def fill(system: str) -> str:
            if path == "":
                return system
            return system.replace(TRANSCRIPT_PLACEHOLDER, path)

        out.set_system_prompt(fill)
        return out

    def _keep_model_tool(self, name: str) -> bool:
        if name in ("bash", "history"):
            return False
        return name in (self.o.model_tools or ())

    def _fallback_tools(self, base: Any) -> Any:
        """The keep_tools surface for a run whose bridge could not start, with the keep_tools prompt
        (and the core skills catalog, as keep_tools sends it) in place of the freehand text prompt()
        placed."""
        out = self._keep_tools(base)
        core, keep = self.core_text(), self.o.prompt
        if keep == "":
            keep = KEEP_TOOLS_PROMPT if self.o.hide_other_builtins else KEEP_TOOLS_ADAPTER_PROMPT
        catalog = base.skills_prompt() if base is not None else ""
        mode = self.o.prompt_mode

        def fn(system: str) -> str:
            system = swap_core(system, core, keep, mode)
            if catalog == "":
                return system
            if system == "":
                return catalog
            return system + "\n\n" + catalog

        out.set_system_prompt(fn)
        return out

    def _keep_tools(self, base: Any) -> Any:
        """The 0.32 mapping: base with bash replacing the builtin bash in place (keeping its hints) or
        added when absent, plus history."""
        bash, hist = freehand_tools(self.o, self.history)
        replaced: list[int] = []

        def fn(t: Tool) -> Optional[Tool]:
            if t.name == "bash":
                replaced.append(1)
                return replace(bash, hints=t.hints)
            if self.o.hide_other_builtins and t.source == "builtin":
                return None
            return t

        out = map_tools(base, fn)
        if not replaced:
            out.register(bash)
        out.register(hist)
        return out

    def _ensure_bridge(self) -> Bridge:
        with self._lock:
            if self._bridge is not None:
                return self._bridge
            if self._bridge_err is not None:
                raise self._bridge_err
            try:
                self._bridge = start_bridge(self.bridge_hooks, self._seq)
            except Exception as e:  # noqa: BLE001
                self._bridge_err = e
                raise
            return self._bridge

    # ------------------------------------------------------------------ bash
    def _bash_tool(self, br: Optional[Bridge], set_: Optional[ToolSet]) -> Tool:
        """The freehand shell tool. With a bridge and a non-empty set, every command gets the tn-tool
        directory on PATH (prepended in the command itself too, since a login shell's profile may reset
        PATH) and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN in its env. Its result is the combined output cut by the
        output cap, then a tail line; the full output is kept in <state dir>/outputs/t<TTT>_c<K>.txt."""
        shell = self.shell
        o = self.o

        async def execute(args: dict, ctx: Any = None) -> ToolResult:
            secs = o.default_timeout_s
            if secs <= 0:
                secs = DEFAULT_TIMEOUT_S
            v = _number_arg(args, "timeout_s")
            if v is not None and v > 0:
                secs = int(v)
            else:
                v = _number_arg(args, "timeout_seconds")
                if v is not None and v > 0:
                    secs = int(v)
            info = run_info()
            st = self.runs.get(info.id) if info is not None else None
            sig = getattr(ctx, "signal", None)
            command = args.get("command")
            if not isinstance(command, str) or command == "":
                command = "<nil>" if command is None else str(command)
            env = filter_env(dict(os.environ), o.exclude_env)
            leave: Optional[Callable[[], None]] = None
            if br is not None and set_ is not None:
                call_id = getattr(ctx, "call_id", None) or "bash"
                token, leave = br.enter(info, set_, call_id, asyncio.get_running_loop(),
                                        st.save_tool_parts if st is not None else None)
                env["TOOLNEXUS_BRIDGE"] = br.dir
                env["TOOLNEXUS_CALL_ID"] = call_id
                env["TOOLNEXUS_RUN"] = token
                env["PATH"] = br.dir + os.pathsep + os.environ.get("PATH", "")
                if _posix_shell(shell[0]):
                    command = 'PATH="$TOOLNEXUS_BRIDGE:$PATH"; export PATH; ' + command
            try:
                if sig is not None and getattr(sig, "is_set", lambda: False)():
                    return ToolResult(output="\n[cancelled]", is_error=True)
                t0 = time.monotonic()
                out, code, timed_out, cancelled = await self._run_shell(
                    [*shell, command], env, secs, sig)
                elapsed = time.monotonic() - t0
            finally:
                if leave is not None:
                    leave()
            out_file = st.save_output(out) if st is not None else ""
            if cancelled:
                return ToolResult(output=out + "\n[cancelled]", is_error=True)
            return ToolResult(output=bash_result(out, self.max_chars(), out_file, timed_out, secs, code, elapsed),
                              is_error=False)

        return Tool(
            name="bash", description=BASH_DESCRIPTION, source="custom", execute=execute,
            input_schema={"type": "object", "required": ["command"], "properties": {
                "command": {"type": "string", "description": "the command line, run by bash -lc"},
                "timeout_s": {"type": "integer", "description": "seconds before the command is killed (default 120)"}}},
        )

    async def _run_shell(self, argv: list[str], env: dict[str, str], secs: int, sig: Any) -> tuple[str, int, bool, bool]:
        """Run argv in its own process group: (output, exit code, timed out, cancelled by the turn)."""
        try:
            proc = await asyncio.create_subprocess_exec(
                *argv, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
                cwd=self.o.dir or None, env=env, start_new_session=True)
        except OSError:
            return "", -1, False, False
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
        cancelled = timed_out = False
        try:
            done, _ = await asyncio.wait({waiter, *([sigt] if sigt else [])}, timeout=secs,
                                         return_when=asyncio.FIRST_COMPLETED)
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
        rc = proc.returncode
        code = -1 if rc is None else (rc if rc >= 0 else 128 - rc)  # asyncio's -N (ended by signal N) is 128+N
        return bytes(buf).decode("utf-8", "replace"), code, timed_out, cancelled

    # ------------------------------------------------------------------ run state
    def _run_for(self) -> Optional[RunState]:
        info = run_info()
        if info is None:
            return None
        with self._lock:
            return self.runs.get(info.id)

    def attach_run(self, info: Optional[RunInfo], base: Any, set_: Optional[ToolSet], fell_back: bool) -> Optional[RunState]:
        """Open the run's state: its directory, the stored transcript of a resumed conversation, and
        the facts for the first-message context block."""
        info = info or RunInfo(id="")
        with self._lock:
            st = self.runs.get(info.id)
            if st is not None:
                return st
            try:
                d = self._state_dir_locked(info)
            except OSError as e:
                if not self._state_warned:
                    self._state_warned = True
                    _emit("toolnexus/freehand: cannot create the state directory (%s); this run has no transcript.json" % e)
                return None
            st = RunState(self, d, info.style or "openai", datetime.now())
            self.runs[info.id] = st
            self.busy[d] = self.busy.get(d, 0) + 1
        st.load()
        st.info = self._context_info(base, set_, fell_back)
        return st

    def _state_dir_locked(self, info: RunInfo) -> str:
        base, private = self.o.state_dir, False
        if base == "":
            if self.temp_root == "":
                import tempfile

                self.temp_root = os.path.abspath(tempfile.mkdtemp(prefix="toolnexus-freehand-state-"))
            base, private = self.temp_root, True
        if info.conversation_id:
            d = os.path.join(base, safe_dir_name(info.conversation_id))
        elif private or self.busy.get(base, 0) > 0:
            rid = info.id or "run-%d" % time.time_ns()
            d = os.path.join(base, safe_dir_name(rid))
        else:
            d = base
        os.makedirs(d, mode=0o700, exist_ok=True)
        return d

    def _context_info(self, base: Any, set_: Optional[ToolSet], fell_back: bool) -> CtxInfo:
        ci = CtxInfo()
        if set_ is None or fell_back:
            return ci
        ci.bridged = len(set_.names)
        if base is not None:
            ci.servers = sorted(base.mcp_status().keys())
            t = set_.by_key.get("skill")
            if t is not None and t.source == "skill":
                ci.skills = skill_lines(base.skills())
        return ci

    def end_run(self, info: RunInfo) -> None:
        """Called by the client when the run returns, so the run's state directory is free for the next
        run at once."""
        with self._lock:
            st = self.runs.get(info.id)
        if st is not None:
            self._end_run(info.id, st)

    def _end_run(self, id_: str, st: RunState) -> None:
        """The transcript is flushed and the run forgotten (a conversation's next run reloads it from
        disk). Calling it twice is harmless."""
        with st.lock:
            if st.dirty:
                st.save()
        with self._lock:
            if self.runs.get(id_) is st:
                del self.runs[id_]
                self.busy[st.dir] = self.busy.get(st.dir, 0) - 1
                if self.busy[st.dir] <= 0:
                    del self.busy[st.dir]

    # ------------------------------------------------------------------ hooks
    def transcript_hooks(self) -> dict[str, Any]:
        """The default surface's hooks: sync and render before every model call, the meter after it,
        sync at every round boundary."""

        def before_llm(ev: dict) -> Optional[dict]:
            st = self._run_for()
            if st is None:
                return None
            with st.lock:
                msgs = ev.get("messages") or []
                if msgs and _is_system(msgs[0]):
                    st.sys = st.current_system(msgs[0])
                else:
                    st.sys = None
                st.sync(msgs, "before-call")
                send = st.render()
                st.last_sent = list(st.items)
                if self.o.keep_history_tool:
                    ov = self.history.hook()["before_llm"]({"messages": send, "turn": ev.get("turn")})
                    if ov and ov.get("messages") is not None:
                        send = ov["messages"]
                return {"send": send}

        def after_llm(ev: dict) -> None:
            st = self._run_for()
            if st is not None:
                st.observe(ev.get("model") or "", ev.get("usage") or {})

        def after_round(ev: dict) -> None:
            st = self._run_for()
            if st is not None:
                with st.lock:
                    st.sync(ev.get("messages") or [], "after-round")
            return None

        return {"before_llm": before_llm, "after_llm": after_llm, "after_round": after_round}

    def on_rejected(self, ev: RejectedEvent) -> Optional[dict]:
        """Restore the last transcript the provider accepted when it refused a request that carried an
        adopted edit, and retry the call once with it."""
        st = self._run_for()
        if st is None:
            return None
        return st.rejected(ev.status, ev.body)

    # ------------------------------------------------------------------ close
    def close(self) -> None:
        """Stop the tn-tool bridge (cancelling in-flight calls), remove its directory and the private
        state directories. A host-supplied state_dir is kept. Idempotent."""
        with self._lock:
            br, root = self._bridge, self.temp_root
            self._bridge, self.temp_root = None, ""
            self.runs = {}
            self.busy = {}
        err: Optional[BaseException] = None
        if br is not None:
            err = br.close()
        if root:
            try:
                shutil.rmtree(root)
            except FileNotFoundError:
                pass
            except OSError as e:
                err = err or e
        if err is not None:
            raise err


def attach(client: Any, options: Optional[FreehandOptions] = None, **fields: Any) -> Any:
    """The host's client with freehand layered on (host hooks, prompt and budgets intact). Calls made
    through tn-tool pass the client's hooks (options.hooks overrides)."""
    return client.with_harness(Freehand(options, _notice=False, **fields))


def _factory(cfg: Any) -> Freehand:
    if cfg is None:
        return Freehand()
    if isinstance(cfg, FreehandOptions):
        return Freehand(cfg)
    if isinstance(cfg, dict):
        return Freehand(FreehandOptions(**cfg))
    raise TypeError("toolnexus/freehand: config must be FreehandOptions, got %s" % type(cfg).__name__)


# --------------------------------------------------------------------------- deprecated stand-alone client
class FreehandClient:
    """The old stand-alone freehand client.

    Deprecated: use :func:`attach` (or ``client.with_harness(Freehand(...))``), which runs over the host's own
    client and toolkit. Kept one release as a thin wrapper over the adapter, on an empty toolkit."""

    def __init__(self, client: Any, toolkit: Any) -> None:
        self._client = client
        self._toolkit = toolkit

    @property
    def toolkit(self) -> Any:
        return self._toolkit

    async def run(self, prompt: str, **kwargs: Any) -> RunResult:
        return await self._client.run(prompt, self._toolkit, **kwargs)

    async def close(self) -> None:
        await self._client.close()


async def create_freehand_client(
    *,
    shell: Optional[Sequence[str]] = None,
    cwd: Optional[str] = None,
    acknowledge_trusted: bool = False,
    **client_options: Any,
) -> FreehandClient:
    """Build the old stand-alone client over the adapter, on an empty toolkit. ``client_options`` are
    passed to ``create_client``. Prune takes effect on the next call (prune_every_turns=1) and the history
    tool is offered (keep_history_tool=True), as the old client did.

    Deprecated: use :func:`attach`."""
    o = FreehandOptions(dir=cwd or "", shell=list(shell) if shell else None, acknowledge_trusted=acknowledge_trusted,
                        prune_every_turns=1, keep_history_tool=True)
    adapter = Freehand(o)
    tk = await create_toolkit(builtins=False)
    return FreehandClient(create_client(**client_options).with_harness(adapter), tk)


register_harness("freehand", HARNESS_API, _factory)

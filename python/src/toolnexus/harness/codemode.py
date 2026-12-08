"""CodeModeClient: an OPT-IN client style where the model sees only ``REPL`` and ``Poll``.

Inside REPL every tool of the wrapped toolkit is ``tools.<name>(args)``, an RPC (stdio JSON
lines, ``@@`` prefix) to that toolkit's ``execute``. Built only on the public toolnexus API;
core is untouched. Inner calls deliberately skip hooks and permission gating: only the outer
REPL call passes through them.
"""
from __future__ import annotations

import asyncio
import json
import shutil
import sys
from dataclasses import dataclass
from typing import Any, Optional

from .. import coderuntime as _cr
from ..client import RunResult, _call_hook, _get_hook, create_client
from ..seam import HARNESS_API, ClientOverrides, _field, map_tools, register_harness
from ..toolkit import Toolkit, create_toolkit
from ..types import Tool, ToolContext, ToolResult

PROMPT = (
    "You have two tools. REPL runs JavaScript (Node): every available capability is a function "
    "tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) "
    "to print. Set detach=true to run long work in the background, then call Poll to collect the "
    "output. Only what you log is returned to you. Available tools: "
)

_PRELUDE = (
    "const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};\n"
    "rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});\n"
    "const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;"
    "console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});\n"
    "const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));"
)

_WARNING = (
    "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass "
    "before_tool/after_tool or permission gating; only the outer REPL call does. Set "
    "acknowledge_trusted to silence."
)
_warned = False


def _warn_once() -> None:
    global _warned
    if _warned:
        return
    _warned = True
    print(_WARNING, file=sys.stderr)


class CodeModeClient:
    """Wraps a toolnexus Client + a private two-tool toolkit (REPL, Poll)."""

    def __init__(self, client: Any, front: Toolkit) -> None:
        self._client = client
        self._front = front

    @property
    def toolkit(self) -> Toolkit:
        return self._front

    async def run(self, prompt: str, **kwargs: Any) -> RunResult:
        return await self._client.run(prompt, self._front, **kwargs)


async def create_code_mode_client(
    *,
    tools: Toolkit,
    node: str = "node",
    script_timeout: float = 120.0,
    acknowledge_trusted: bool = False,
    **client_options: Any,
) -> CodeModeClient:
    """Build a CodeModeClient exposing ``tools`` inside REPL. ``script_timeout`` is in seconds.
    ``client_options`` go to ``create_client`` (``system_prompt`` is owned by this style).
    Raises RuntimeError when the JS runtime is not on PATH."""
    if not acknowledge_trusted:
        _warn_once()
    if shutil.which(node) is None:
        raise RuntimeError('codemode: runtime %r not found' % node)

    events: list[tuple[int, str]] = []
    pending: list[asyncio.Task] = []
    state = {"next": 0}

    async def run_script(code: str) -> str:
        proc = await asyncio.create_subprocess_exec(
            node, "-e",
            _PRELUDE + "(async()=>{" + code + "\n})().then(()=>process.exit(0))"
            ".catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})",
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT, limit=16 << 20,
        )
        out: list[str] = []
        rpcs: list[asyncio.Task] = []

        async def handle(rpc: dict) -> None:
            try:
                r = await tools.execute(rpc.get("name"), rpc.get("args"))
                txt = r.output
            except Exception as e:  # noqa: BLE001
                txt = "error: %s" % e
            try:
                proc.stdin.write((json.dumps({"id": rpc.get("id"), "result": txt}) + "\n").encode())
                await proc.stdin.drain()
            except (BrokenPipeError, ConnectionResetError):
                pass

        async def pump() -> None:
            async for raw in proc.stdout:
                line = raw.decode(errors="replace").rstrip("\n")
                if line.startswith("@@"):
                    try:
                        rpcs.append(asyncio.create_task(handle(json.loads(line[2:]))))
                    except ValueError:
                        out.append(line)
                else:
                    out.append(line)
            await proc.wait()

        timed_out = False
        try:
            await asyncio.wait_for(pump(), timeout=script_timeout)
        except asyncio.TimeoutError:
            timed_out = True
        finally:
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass
            for t in rpcs:
                if timed_out:
                    t.cancel()
            await asyncio.gather(*rpcs, return_exceptions=True)
            await proc.wait()
        if timed_out:
            out.append("error: script timed out")
        elif proc.returncode != 0 and not out:
            out.append("error: exit status %d" % proc.returncode)
        return "\n".join(out).strip()

    async def repl(args: dict, ctx: Any = None) -> ToolResult:
        code = str(args.get("code"))
        if args.get("detach") is True:
            state["next"] += 1
            sid = state["next"]

            async def bg() -> None:
                events.append((sid, await run_script(code)))

            pending.append(asyncio.create_task(bg()))
            return ToolResult(output="script %d detached; call Poll" % sid, is_error=False)
        return ToolResult(output=await run_script(code), is_error=False)

    async def poll(args: dict, ctx: Any = None) -> ToolResult:
        batch = list(pending)
        pending.clear()
        await asyncio.gather(*batch, return_exceptions=True)
        s = ["script %d: %s" % (i, o) for i, o in events]
        events.clear()
        return ToolResult(output="\n".join(s) if s else "(no pending events)", is_error=False)

    front = await create_toolkit(builtins=False)
    front.register(
        Tool(
            name="REPL",
            description="Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
            input_schema={
                "type": "object",
                "required": ["code"],
                "properties": {"code": {"type": "string"}, "detach": {"type": "boolean"}},
            },
            source="custom",
            execute=repl,
        ),
        Tool(
            name="Poll",
            description="Wait for detached scripts to finish and return their output.",
            input_schema={"type": "object", "properties": {}},
            source="custom",
            execute=poll,
        ),
    )
    client_options["system_prompt"] = PROMPT + ", ".join(t.name for t in tools.tools())
    return CodeModeClient(create_client(**client_options), front)

# =========================================================================== #
# Harness adapter (SPEC 8D.1): codemode over a code runtime (node or bun, one shared
# protocol-v1 driver). The model sees only REPL and Poll; inside REPL every tool of the
# host's toolkit is an async function ops.<name>(args). Scripts keep their top-level
# declarations between calls, can fan out with Promise.all and can be detached and
# collected with Poll. It never replaces the host's hooks or system prompt. Scripts run
# with the engine's full authority (node and bun are not sandboxes).
#
#     h = Codemode(CodemodeOptions(runtime="auto", inner_hooks=True, hooks=host_hooks,
#                                  acknowledge_trusted=True))
#     client = client.with_harness(h)
#     await client.close()         # kills the engine children
#
# The stand-alone `create_code_mode_client` above (tools.<name>, log) is the deprecated
# one-release alias and is NOT re-based on this adapter. A session is bound to the event
# loop that opened it; on another loop the adapter reopens one (script scope is lost).
# =========================================================================== #

ADAPTER_PROMPT = (
    "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async "
    "function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. "
    "Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; "
    "the value of the last expression is returned too. Set detach=true to run long work in the background, "
    "then call Poll to collect its output. A run that throws returns \"error: <message>\"."
)

_adapter_warned = False


@dataclass
class CodemodeOptions:
    """Adapter configuration.

    runtime: "node", "bun" or "auto" (node, then bun; default). script_timeout: seconds one
    script may run (default 120); the clock pauses while a waiting operation is outstanding,
    and a host watchdog enforces it even on a synchronous infinite loop by killing the engine
    child. acknowledge_trusted silences the one-time warning. inner_hooks routes every inner
    ops call through hooks.before_tool/after_tool (and so the host's permission gate), with
    the REPL call as parent_id; off by default, inner calls then run the toolkit directly.
    hooks: the host's hooks, used for inner calls when inner_hooks is on (a harness is not
    handed the host's hooks, so pass the same set you gave the client). tools: lets the
    system prompt list the available operations; without it the list is carried by the REPL
    tool description, built per run from the toolkit the loop hands over. max_turns: a
    suggested cap, used only when the host left it unset. state_dir: driver copy and process
    ledger. code_runtime: a ready runtime (tests, custom engines); runtime is then ignored.
    node: the engine binary override (a name or path)."""

    runtime: str = "auto"
    script_timeout: float = 120.0
    acknowledge_trusted: bool = False
    inner_hooks: bool = False
    hooks: Any = None
    tools: Optional[Toolkit] = None
    max_turns: int = 0
    state_dir: str = ""
    code_runtime: Any = None
    node: str = ""


def _first_line(s: str) -> str:
    s = (s or "").strip()
    if "\n" in s:
        s = s[: s.index("\n")]
    if len(s) > 100:
        s = s[:100] + "..."
    return s


def signature(t: Tool) -> str:
    """One operation as name({a, b?}) - first line, from its input schema (required first,
    then optional, each sorted)."""
    schema = t.input_schema or {}
    props = schema.get("properties") if isinstance(schema.get("properties"), dict) else {}
    req = {x for x in (schema.get("required") or []) if isinstance(x, str)}
    keys = sorted(props)
    parts = [k for k in keys if k in req] + [k + "?" for k in keys if k not in req]
    s = "%s({%s})" % (t.name, ", ".join(parts))
    d = _first_line(t.description)
    return s + " - " + d if d else s


def _go_json(v: Any) -> str:
    """Compact JSON with sorted keys, as the Go port prints a non-string script value."""
    s = json.dumps(v, separators=(",", ":"), sort_keys=True, ensure_ascii=False)
    return s.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")


def _format(r: "_cr.RunResult") -> str:
    out: list[str] = [e + "\n" for e in r.events]
    if r.status == "done":
        if r.value is not None:
            out.append((r.value if isinstance(r.value, str) else _go_json(r.value)) + "\n")
    elif r.status == "check":
        out.append("error: check failed\n")
        out.extend(str(d) + "\n" for d in r.diagnostics)
    elif r.status == "timeout":
        out.append("error: script timed out\n")
    elif r.status == "cancelled":
        out.append("error: cancelled\n")
    else:
        out.append("error: " + (r.error or r.status) + "\n")
    s = "".join(out).strip()
    return s or "(no output)"


def _format_poll(r: "_cr.RunResult") -> str:
    r.done = True
    if r.status != "done" and not r.error:
        r.error = r.status
    return _format(r)


def _is_set(sig: Any) -> bool:
    f = getattr(sig, "is_set", None)
    return bool(f()) if callable(f) else False


async def _race(coro: Any, sig: Any) -> tuple[bool, Any]:
    """Await coro unless the turn's cancel token fires first: (cancelled, result)."""
    if sig is None or not hasattr(sig, "wait"):
        return False, await coro
    t = asyncio.ensure_future(coro)
    c = asyncio.ensure_future(sig.wait())
    try:
        await asyncio.wait({t, c}, return_when=asyncio.FIRST_COMPLETED)
    except BaseException:
        t.cancel()
        raise
    finally:
        c.cancel()
    if t.done():
        return False, t.result()
    t.cancel()
    try:
        await t
    except BaseException:  # noqa: BLE001
        pass
    return True, None


class Codemode:
    """The codemode harness (SPEC 8D.1), registered as "codemode". The engine is resolved and
    version-checked at creation, so a missing or too-old node/bun raises
    :class:`toolnexus.coderuntime.RuntimeUnavailableError` now, not on the model's first call.
    The child itself is spawned on the first REPL call. A quiet sweep kills children left by
    dead hosts."""

    def __init__(self, options: Optional[CodemodeOptions] = None, **fields: Any) -> None:
        global _adapter_warned
        o = options if options is not None else CodemodeOptions()
        for k, v in fields.items():
            setattr(o, k, v)
        self.options = o
        if not o.acknowledge_trusted and not _adapter_warned:
            _adapter_warned = True
            msg = "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority"
            if o.inner_hooks:
                msg += "; inner ops calls pass before_tool/after_tool (inner_hooks)"
            else:
                msg += ("; calls made inside REPL scripts do not pass before_tool/after_tool or permission gating, "
                        "only the outer REPL call does (set inner_hooks to route them)")
            print(msg + ". Set acknowledge_trusted to silence.", file=sys.stderr)
        self._base: Optional[Toolkit] = None
        self._tools: dict[str, Tool] = {}
        self._op_key = ""
        self._sess: Any = None
        self._pending: list[str] = []
        self._finished: dict[str, str] = {}
        self._inner = 0
        self._closed = False
        self._locks: dict[Any, asyncio.Lock] = {}
        self._own_rt = False
        if o.code_runtime is not None:
            self._rt = o.code_runtime
        else:
            name = o.runtime or ("node" if o.node else "auto")
            cfg = _cr.Config(state_dir=o.state_dir, default_timeout=o.script_timeout, command=o.node)
            self._rt = _cr.new(name, cfg)
            self._own_rt = True
            _cr.sweep_quiet(o.state_dir)
        if o.tools is not None:
            self._set_base(o.tools)

    @property
    def runtime(self) -> Any:
        """The resolved engine (name and version), for diagnostics."""
        return self._rt

    # ------------------------------------------------------------------ harness
    def _set_base(self, tk: Optional[Toolkit]) -> None:
        self._base = tk
        self._tools = {t.name: t for t in (tk.tools() if tk is not None else []) if t.name not in ("REPL", "Poll")}

    def _op_list(self) -> str:
        return "\n".join("- ops." + signature(t) for _, t in sorted(self._tools.items()))

    def prompt(self, base: str) -> str:
        p = ADAPTER_PROMPT
        if self.options.tools is not None:
            p += "\n\nOperations:\n" + self._op_list()
        return base + "\n\n" + p if base else p

    def hooks(self) -> Any:
        return None

    def client_overrides(self) -> ClientOverrides:
        return ClientOverrides(max_turns=self.options.max_turns)

    def tools(self, base: Optional[Toolkit]) -> Toolkit:
        """The model sees REPL and Poll only; base's tools become operations inside scripts.
        base is not modified."""
        if base is not None:
            self._set_base(base)
        out = map_tools(base, lambda t: None)
        out.register(self._repl_tool(), self._poll_tool())
        return out

    async def close(self) -> None:
        """Kill the engine children and release the runtime. Idempotent."""
        if self._closed:
            return
        self._closed = True
        sess, self._sess = self._sess, None
        if sess is not None:
            await self._close_session(sess)
        if self._own_rt:
            await self._rt.close()

    @staticmethod
    async def _close_session(sess: Any) -> None:
        loop = getattr(sess, "loop", None)
        if loop is not None and loop is not asyncio.get_running_loop():
            sess.abandon()
        else:
            await sess.close()

    # ------------------------------------------------------------------ sessions
    def _ops(self) -> list["_cr.Operation"]:
        return [_cr.Operation(name=n, handler=self._handler(n), description=t.description, schema=t.input_schema)
                for n, t in sorted(self._tools.items())]

    async def _session(self) -> Any:
        """The live session, opened (or reopened after a lost one) and taught the current
        operation set."""
        loop = asyncio.get_running_loop()
        lock = self._locks.setdefault(loop, asyncio.Lock())
        async with lock:
            if self._closed:
                raise RuntimeError("codemode: harness is closed")
            key = "\x00".join(sorted(self._tools))
            s = self._sess
            if s is not None and getattr(s, "loop", loop) is not loop:
                s.abandon()
                self._sess, self._pending, self._finished = None, [], {}
                s = None
            if s is None:
                s = await self._rt.open(self._ops(), _cr.SessionOptions())
                self._sess, self._op_key = s, key
            elif key != self._op_key:
                await s.set_operations(self._ops())
                self._op_key = key
            return s

    async def _drop(self, lost: Any) -> None:
        if self._sess is lost:
            self._sess, self._pending = None, []
        if lost is not None:
            try:
                await self._close_session(lost)
            except Exception:  # noqa: BLE001
                pass

    def _handler(self, name: str) -> Any:
        """One operation: through the host's hooks when inner_hooks is on, directly on the
        toolkit otherwise."""

        async def handler(call: "_cr.CallInfo", args: dict[str, Any]) -> Any:
            base, tool = self._base, self._tools.get(name)
            if base is None:
                raise RuntimeError("operation %r: no toolkit" % name)
            ctx = call.context if isinstance(call.context, dict) else {}
            cancel, parent = ctx.get("cancel"), ctx.get("parent") or ""
            if self.options.inner_hooks and self.options.hooks is not None:
                res = await self._via_hooks(base, tool, name, args, cancel, parent)
            else:
                res = await base.execute(name, args, ToolContext(signal=cancel))
            if res.is_error:
                raise RuntimeError(res.output)
            return res.output

        return handler

    async def _via_hooks(self, base: Toolkit, tool: Optional[Tool], name: str, args: dict[str, Any], cancel: Any, parent: str) -> ToolResult:
        h = self.options.hooks
        parent = parent or "repl"
        self._inner += 1
        cid = "%s.%d" % (parent, self._inner)
        before = _get_hook(h, "before_tool")
        if before is not None:
            ov = await _call_hook(before, {"name": name, "args": args, "id": cid, "parent_id": parent, "turn": None,
                                           "hints": tool.hints if tool is not None else None})
            if ov:
                if _field(ov, "result") is not None:
                    return _field(ov, "result")  # denied or answered by the gate; after_tool does not run
                if _field(ov, "args") is not None:
                    args = _field(ov, "args")
        res = await base.execute(name, args, ToolContext(call_id=cid, signal=cancel))
        after = _get_hook(h, "after_tool")
        if after is not None:
            ov = await _call_hook(after, {"name": name, "args": args, "result": res, "id": cid, "parent_id": parent, "turn": None})
            if ov and _field(ov, "result") is not None:
                res = _field(ov, "result")
        return res

    # ------------------------------------------------------------------ tools
    def _repl_tool(self) -> Tool:
        desc = ("Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. "
                "detach=true runs in the background; collect with Poll.")
        if self.options.tools is None and self._tools:
            desc += " Operations:\n" + self._op_list()
        return Tool(
            name="REPL", description=desc, source="custom", execute=self._exec_repl,
            input_schema={"type": "object", "required": ["code"],
                          "properties": {"code": {"type": "string"}, "detach": {"type": "boolean"}}},
        )

    async def _exec_repl(self, args: dict, ctx: Any = None) -> ToolResult:
        cancel = getattr(ctx, "signal", None)
        call_id = getattr(ctx, "call_id", None) or ""
        code = str(args.get("code"))
        detach = args.get("detach") is True
        try:
            s = await self._session()
        except Exception as e:  # noqa: BLE001
            return ToolResult(output="error: %s" % e, is_error=True)
        opts = _cr.RunOptions(timeout=self.options.script_timeout, detach=detach, context={"parent": call_id, "cancel": cancel})
        try:
            res = await s.run(code, opts, cancel)
        except _cr.SessionLostError as lost:
            await self._drop(s)
            msg = "error: " + lost.reason
            if lost.timeout:
                msg = "error: script timed out (%s)" % lost.reason
            return ToolResult(output=msg + "; the session state was lost", is_error=True)
        except asyncio.CancelledError:
            raise
        except Exception as e:  # noqa: BLE001
            if _is_set(cancel):
                return ToolResult(output="[cancelled]", is_error=True)
            return ToolResult(output="error: %s" % e, is_error=True)
        if _is_set(cancel) and res.status == "cancelled":
            return ToolResult(output="[cancelled]", is_error=True)
        if detach:
            self._pending.append(res.handle)
            if not res.detached:
                self._finished[res.handle] = _format(res)
            return ToolResult(output="script %s detached; call Poll" % res.handle, is_error=False)
        return ToolResult(output=_format(res), is_error=res.status != "done")

    def _poll_tool(self) -> Tool:
        return Tool(
            name="Poll", description="Wait for detached scripts to finish and return their output.", source="custom",
            execute=self._exec_poll,
            input_schema={"type": "object", "properties": {
                "handle": {"type": "string", "description": "one script (default: all detached scripts)"},
                "wait": {"type": "boolean", "description": "wait for completion (default true); false returns what is available now"}}},
        )

    def _forget(self, h: str) -> None:
        if h in self._pending:
            self._pending.remove(h)

    async def _exec_poll(self, args: dict, ctx: Any = None) -> ToolResult:
        cancel = getattr(ctx, "signal", None)
        s = self._sess
        handles = list(self._pending)
        if isinstance(args.get("handle"), str) and args["handle"]:
            handles = [args["handle"]]
        wait = args.get("wait") if isinstance(args.get("wait"), bool) else True
        if not handles:
            return ToolResult(output="(no pending events)", is_error=False)
        lines: list[str] = []
        for h in handles:
            if h in self._finished:
                out = self._finished.pop(h)
                self._forget(h)
                lines.append("script %s: %s" % (h, out))
                continue
            if s is None:
                self._forget(h)
                continue
            r: Optional["_cr.RunResult"] = None
            while True:
                try:
                    stopped, r = await _race(s.poll(h, 5.0 if wait else 0.0), cancel)
                except _cr.SessionLostError as lost:
                    await self._drop(s)
                    return ToolResult(output="error: %s; the session state was lost" % lost.reason, is_error=True)
                except asyncio.CancelledError:
                    raise
                except Exception as e:  # noqa: BLE001
                    if _is_set(cancel):
                        return ToolResult(output="[cancelled]", is_error=True)
                    lines.append("script %s: error: %s" % (h, e))
                    self._forget(h)
                    r = None
                    break
                if stopped:
                    return ToolResult(output="[cancelled]", is_error=True)
                if r.done or not wait:
                    break
            if r is None or not r.handle:
                continue
            if not r.done:  # wait=false peek at a script still running
                if r.events:
                    lines.append("script %s (running): %s" % (h, "\n".join(r.events)))
                continue
            self._forget(h)
            lines.append("script %s: %s" % (h, _format_poll(r)))
        if not lines:
            return ToolResult(output="(no pending events)", is_error=False)
        return ToolResult(output="\n".join(lines), is_error=False)


def _factory(cfg: Any) -> Codemode:
    if cfg is None:
        return Codemode()
    if isinstance(cfg, CodemodeOptions):
        return Codemode(cfg)
    if isinstance(cfg, dict):
        return Codemode(CodemodeOptions(**cfg))
    raise TypeError("toolnexus/codemode: config must be CodemodeOptions, got %s" % type(cfg).__name__)


register_harness("codemode", HARNESS_API, _factory)

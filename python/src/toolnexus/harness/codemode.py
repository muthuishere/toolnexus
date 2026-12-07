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
from typing import Any, Optional

from ..client import RunResult, create_client
from ..toolkit import Toolkit, create_toolkit
from ..types import Tool, ToolResult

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

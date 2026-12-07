"""FreehandClient: an OPT-IN client style modelled on Microsoft's FreeHand.

A tiny prompt, one shell tool (``bash``) and a ``history`` tool that lets the model prune its
own context. Built only on the public toolnexus API; core is untouched. There is no automatic
compaction and no stop-recovery: the model manages its own context.
"""
from __future__ import annotations

import asyncio
import sys
from typing import Any, Optional, Sequence

from ..client import RunResult, create_client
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

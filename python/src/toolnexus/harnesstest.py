"""Reusable conformance kit for harness adapters (SPEC 8D.1). An adapter's own test calls
:func:`run_kit` with a factory; it passes only when the three seam properties hold: hooks
chain without overwriting the host's, cancellation reaches the harness's tools, and close is
idempotent. Assertion failures raise AssertionError.

    await run_kit(lambda: Freehand(acknowledge_trusted=True), cancel_tool="bash",
                  cancel_args={"command": "sleep 30"})
"""
from __future__ import annotations

import asyncio
import inspect
from typing import Any, Callable, Optional

from .client import RunCancelled, create_in_process_client
from .toolkit import create_toolkit
from .types import Tool, ToolResult


class _FakeModel:
    """Asks for `tool` once (when given), then answers "done". Keeps the system message of
    every request."""

    def __init__(self, tool: str = "", args: Optional[dict[str, Any]] = None) -> None:
        self.tool, self.args, self.called, self.system = tool, args or {}, 0, []

    def generate(self, req: dict[str, Any]) -> dict[str, Any]:
        for m in req.get("messages") or []:
            if isinstance(m, dict) and m.get("role") == "system":
                self.system.append(m.get("content") or "")
                break
        self.called += 1
        if self.tool and self.called == 1:
            return {"tool_calls": [{"id": "call_1", "name": self.tool, "arguments": self.args}]}
        return {"content": "done"}


async def _maybe(r: Any) -> Any:
    return await r if inspect.isawaitable(r) else r


async def run_kit(new: Callable[[], Any], *, cancel_tool: str = "", cancel_args: Optional[dict[str, Any]] = None,
                  cancel_timeout: float = 10.0) -> None:
    """Run the kit. `new` builds a fresh harness (called once per property). `cancel_tool`
    names one of the harness's tools that blocks until cancelled (or for a long time) and
    `cancel_args` its arguments; empty skips the cancellation property."""
    await _hooks_chain(new)
    if cancel_tool:
        await _cancellation(new, cancel_tool, cancel_args or {}, cancel_timeout)
    await _close_idempotent(new)


async def _hooks_chain(new: Callable[[], Any]) -> None:
    h = new()
    try:
        model = _FakeModel("host_echo")
        events: list[str] = []
        hooks = {
            "before_llm": lambda ev: events.append("host.before_llm"),
            "before_tool": lambda ev: events.append("host.before_tool:" + ev["name"]),
            "after_tool": lambda ev: events.append("host.after_tool:" + ev["name"]),
        }
        client = create_in_process_client(model="m", generate=model.generate, system_prompt="HOST-PROMPT", hooks=hooks, harness=h)
        tk = await create_toolkit(builtins=False)

        async def echo(args: dict, ctx: Any = None) -> ToolResult:
            return ToolResult(output="echoed", is_error=False)

        tk.register(Tool(name="host_echo", description="echo", input_schema={"type": "object"}, source="custom", execute=echo))
        res = await client.run("go", tk)
        assert res.status == "done", "run: status %r" % res.status
        for want in ("host.before_llm", "host.before_tool:host_echo", "host.after_tool:host_echo"):
            assert want in events, "host hook %r was dropped; saw %s" % (want, events)
        assert model.system and "HOST-PROMPT" in model.system[0], "host system prompt was overwritten: %r" % model.system
    finally:
        await _maybe(h.close())


async def _cancellation(new: Callable[[], Any], tool: str, args: dict[str, Any], timeout: float) -> None:
    h = new()
    try:
        model = _FakeModel(tool, args)
        client = create_in_process_client(model="m", generate=model.generate, harness=h)
        cancel = asyncio.Event()
        asyncio.get_running_loop().call_later(0.4, cancel.set)

        async def go() -> None:
            try:
                await client.run("go", None, cancel=cancel)
            except RunCancelled:
                pass

        try:
            await asyncio.wait_for(go(), timeout)
        except asyncio.TimeoutError:
            raise AssertionError("cancelling the turn did not stop the harness tool") from None
    finally:
        await _maybe(h.close())


async def _close_idempotent(new: Callable[[], Any]) -> None:
    h = new()
    for i in range(3):
        await _maybe(h.close())

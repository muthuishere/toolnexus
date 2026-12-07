"""Opt-in harness styles (SPEC 8D): FreehandClient and CodeModeClient, hermetic.

A tiny in-process mock OpenAI-compatible server stands in for the model, so there is no
network and no real key (api_key is the placeholder YOUR_KEY_HERE). CodeMode needs node on PATH.

Run from a venv where the package is installed:
    python examples/harness_styles.py
"""
from __future__ import annotations

import asyncio
import json
import shutil
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from toolnexus import create_toolkit, define_tool
from toolnexus.harness.codemode import create_code_mode_client
from toolnexus.harness.freehand import create_freehand_client


def call(name: str, args: dict) -> dict:
    return {"role": "assistant", "content": None, "tool_calls": [
        {"id": "c1", "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]}


def say(text: str) -> dict:
    return {"role": "assistant", "content": text}


def start_mock(script):
    """script: list of assistant messages, served one per request."""
    state = {"i": 0}

    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_POST(self):
            self.rfile.read(int(self.headers["Content-Length"]))
            msg = script[min(state["i"], len(script) - 1)]
            state["i"] += 1
            out = json.dumps({
                "choices": [{"message": msg, "finish_reason": "tool_calls" if msg.get("tool_calls") else "stop"}],
                "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
            }).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(out)))
            self.end_headers()
            self.wfile.write(out)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, "http://127.0.0.1:%d" % srv.server_address[1]


def tool_outputs(res) -> list[str]:
    return [str(m["content"]).strip() for m in res.messages if m.get("role") == "tool"]


async def freehand_demo() -> None:
    srv, url = start_mock([call("bash", {"command": "echo hi"}), say("the shell said hi")])
    try:
        c = await create_freehand_client(
            acknowledge_trusted=True, base_url=url, style="openai", model="mock", api_key="YOUR_KEY_HERE"
        )
        res = await c.run("run echo hi")
        outs = tool_outputs(res)
        assert "hi" in outs[0], outs
        assert res.text == "the shell said hi", res.text
        print("freehand ok: tool result=%r answer=%r" % (outs[0], res.text))
    finally:
        srv.shutdown()
        srv.server_close()


async def codemode_demo() -> None:
    if shutil.which("node") is None:
        print("codemode skipped: node not on PATH")
        return
    inner = await create_toolkit(builtins=False)
    inner.register(define_tool(
        lambda a, b: str(int(a) + int(b)),
        name="add",
        description="Add two numbers.",
        input_schema={"type": "object", "required": ["a", "b"],
                      "properties": {"a": {"type": "number"}, "b": {"type": "number"}}},
    ))
    srv, url = start_mock([
        call("REPL", {"code": "log(await tools.add({a:2,b:3}))"}),
        say("2 plus 3 is 5"),
    ])
    try:
        c = await create_code_mode_client(
            tools=inner, acknowledge_trusted=True,
            base_url=url, style="openai", model="mock", api_key="YOUR_KEY_HERE",
        )
        res = await c.run("add 2 and 3")
        outs = tool_outputs(res)
        assert "5" in outs[0], outs
        assert res.text == "2 plus 3 is 5", res.text
        print("codemode ok: REPL result=%r answer=%r" % (outs[0], res.text))
    finally:
        srv.shutdown()
        srv.server_close()
        await inner.close()


async def main() -> None:
    await freehand_demo()
    await codemode_demo()


if __name__ == "__main__":
    asyncio.run(main())

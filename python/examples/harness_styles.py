"""Opt-in harness styles (SPEC 8D), hermetic: freehand and codemode attached to the host's client.

A tiny in-process mock OpenAI-compatible server stands in for the model, so there is no
network and no real key (api_key is the placeholder YOUR_KEY_HERE). A harness plugs a style onto
YOUR client with client.with_harness(...): freehand shows the model one tool, bash (every other host tool
stays reachable from it as tn-tool call NAME '<json>'), codemode shows the model
only REPL + Poll (scripts call toolkit tools as ops.<name>(args) and print(...)). Codemode needs
node or bun on PATH.

Run from a venv where the package is installed:
    python examples/harness_styles.py
"""
from __future__ import annotations

import asyncio
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from toolnexus import create_client, create_toolkit, define_tool
from toolnexus.harness.codemode import Codemode, CodemodeOptions
from toolnexus.harness.freehand import FreehandOptions, attach


def call(name: str, args: dict) -> dict:
    return {"role": "assistant", "content": None, "tool_calls": [
        {"id": "c1", "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]}


def say(text: str) -> dict:
    return {"role": "assistant", "content": text}


def start_mock(script):
    """script: assistant messages served one per request. Returns (server, base_url, request_bodies)."""
    state = {"i": 0}
    bodies: list[dict] = []

    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_POST(self):
            bodies.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
            msg = script[min(state["i"], len(script) - 1)]
            state["i"] += 1
            out = json.dumps({
                "choices": [{"message": msg, "finish_reason": "tool_calls" if msg.get("tool_calls") else "stop"}],
                "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
            }).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(out)))
            self.end_headers()
            self.wfile.write(out)

    srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, "http://127.0.0.1:%d/v1" % srv.server_address[1], bodies


def tool_names(body: dict) -> list[str]:
    return sorted(t["function"]["name"] for t in body["tools"])


def last_tool_output(body: dict) -> str:
    return str([m for m in body["messages"] if m.get("role") == "tool"][-1]["content"]).strip()


async def freehand_demo() -> None:
    """Freehand on the host's client: the model sees ONE tool, bash; the host's `add` tool is reached
    from the shell through tn-tool, and the host before_tool hook gates both calls (the bridged one
    as <bash call id>.1). The host system prompt is kept (the freehand prompt is appended)."""
    srv, url, bodies = start_mock([
        call("bash", {"command": "tn-tool call add '{\"a\":2,\"b\":3}'"}),
        say("the shell said 5"),
    ])
    seen: list[str] = []
    tk = await create_toolkit(builtins=False)
    tk.register(define_tool(
        lambda a, b: str(int(a) + int(b)),
        name="add",
        description="Add two numbers.",
        input_schema={"type": "object", "required": ["a", "b"],
                      "properties": {"a": {"type": "number"}, "b": {"type": "number"}}},
    ))
    try:
        client = attach(
            create_client(
                base_url=url, style="openai", model="mock", api_key="YOUR_KEY_HERE",
                system_prompt="HOST PROMPT",
                hooks={"before_tool": lambda ev: seen.append("%s(%s)" % (ev["name"], ev["id"]))},
            ),
            FreehandOptions(acknowledge_trusted=True),
        )
        res = await client.run("add 2 and 3 from the shell", tk)
        print("freehand tools:", ", ".join(t["function"]["name"] for t in bodies[0]["tools"]))
        print("freehand host hook saw:", ", ".join(seen))
        print("freehand answer:", res.text)
        assert tool_names(bodies[0]) == ["bash"], tool_names(bodies[0])
        assert seen == ["bash(c1)", "add(c1.1)"], seen
        assert bodies[0]["messages"][0]["content"].startswith("HOST PROMPT"), bodies[0]["messages"][0]
        assert last_tool_output(bodies[1]).startswith("5\n[exit 0, "), last_tool_output(bodies[1])
        assert res.text == "the shell said 5", res.text
        await client.close()
    finally:
        srv.shutdown()
        srv.server_close()
        await tk.close()


async def codemode_demo() -> None:
    """Codemode: the model sees only REPL + Poll; the script calls the native add tool as ops.add and prints."""
    tk = await create_toolkit(builtins=False)
    tk.register(define_tool(
        lambda a, b: str(int(a) + int(b)),
        name="add",
        description="Add two numbers.",
        input_schema={"type": "object", "required": ["a", "b"],
                      "properties": {"a": {"type": "number"}, "b": {"type": "number"}}},
    ))
    srv, url, bodies = start_mock([
        call("REPL", {"code": "print(await ops.add({a:2,b:3}))"}),
        say("2 plus 3 is 5"),
    ])
    try:
        client = create_client(
            base_url=url, style="openai", model="mock", api_key="YOUR_KEY_HERE",
        ).with_harness(Codemode(CodemodeOptions(acknowledge_trusted=True)))
        res = await client.run("add 2 and 3", tk)
        print("codemode tools:", ", ".join(t["function"]["name"] for t in bodies[0]["tools"]))
        print("codemode answer:", res.text)
        assert tool_names(bodies[0]) == ["Poll", "REPL"], tool_names(bodies[0])
        assert last_tool_output(bodies[1]) == "5", last_tool_output(bodies[1])
        assert res.text == "2 plus 3 is 5", res.text
        await client.close()
    finally:
        srv.shutdown()
        srv.server_close()
        await tk.close()


async def main() -> None:
    await freehand_demo()
    await codemode_demo()
    print("ok")


if __name__ == "__main__":
    asyncio.run(main())

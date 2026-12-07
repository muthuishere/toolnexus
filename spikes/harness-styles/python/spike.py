"""Spike: three opt-in harness styles on the PUBLIC toolnexus Python API only.
   python spike.py freehand | codemode | verify | all
Scripted OpenAI-shaped mock LLM on a local HTTP server. No network, no real keys.
"""
import asyncio, json, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from toolnexus import Tool, ToolResult, create_client, create_toolkit


def call(cid, name, args):
    return {"role": "assistant", "content": None, "tool_calls": [
        {"id": cid, "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}]}


def say(t):
    return {"role": "assistant", "content": t}


class Mock:
    def __init__(self, steps):
        self.steps, self.sizes, self.i, self.lock, self.reqs = steps, [], 0, threading.Lock(), []
        outer = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a): pass
            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                req = json.loads(body)
                with outer.lock:
                    n = min(outer.i, len(outer.steps) - 1)
                    outer.i += 1
                    outer.sizes.append(len(body))
                    outer.reqs.append(req)
                msg = outer.steps[n](req)
                out = json.dumps({"choices": [{"message": msg, "finish_reason": "tool_calls" if msg.get("tool_calls") else "stop"}],
                                  "usage": {"prompt_tokens": len(body) // 4, "completion_tokens": 10, "total_tokens": len(body) // 4 + 10}}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.url = "http://127.0.0.1:%d" % self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def close(self):
        self.srv.shutdown()


def client(url, **o):
    return create_client(base_url=url, style="openai", model="mock", api_key="YOUR_KEY_HERE", **o)


async def newtk(*tools):
    tk = await create_toolkit(builtins=False)
    return tk.register(*tools)


def tool(name, desc, props, fn):
    async def ex(args, ctx=None):
        r = fn(args)
        if asyncio.iscoroutine(r):
            r = await r
        return ToolResult(output=r, is_error=False)
    return Tool(name=name, description=desc, input_schema={"type": "object", "properties": props}, source="custom", execute=ex)


# ---------------- spike 1: freehand ----------------
async def freehand():
    big = "noisy-build-log-line\n" * 400

    def script(prune):
        s = [lambda r: call("c1", "bash", {"command": "make build"}), lambda r: call("c2", "bash", {"command": "make test"})]
        if prune:
            s.append(lambda r: call("c3", "history", {"prune": True}))
        return s + [lambda r: call("c4", "bash", {"command": "echo ok"}), lambda r: say("done")]

    async def run(prune):
        m = Mock(script(prune))
        state = {"pruned": False}
        bash = tool("bash", "Run a shell command.", {"command": {"type": "string"}}, lambda a: big)
        def do_prune(a):
            state["pruned"] = True
            return "pruned"
        hist = tool("history", "Prune stale tool output from your own context.", {"prune": {"type": "boolean"}}, do_prune)

        def before_llm(ev):
            if not state["pruned"]:
                return None
            msgs = ev["messages"]
            out = []
            for i, mm in enumerate(msgs):
                if isinstance(mm, dict) and mm.get("role") == "tool" and i < len(msgs) - 2:
                    out.append({**mm, "content": "[pruned by model]"})
                else:
                    out.append(mm)
            return {"messages": out}

        c = client(m.url, system_prompt="You have a shell. Context is yours to manage.", max_turns=10,
                   hooks={"before_llm": before_llm})
        res = await c.run("build and test", await newtk(bash, *( [hist] if prune else [] )))
        m.close()
        return m.sizes, res

    a, ra = await run(False)
    b, rb = await run(True)
    print("default  request bytes per turn:", a, "status", ra.status)
    print("freehand request bytes per turn:", b, "status", rb.status)


# ---------------- spike 2: codemode ----------------
PRELUDE = """const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a}))})});
const log=(...a)=>console.log(a.join(' '));"""


async def codemode():
    events, pending, state = [], [], {"next": 0}
    tk = None

    async def work(code):
        proc = await asyncio.create_subprocess_exec(
            "node", "-e", PRELUDE + "(async()=>{" + code + "\n})().then(()=>process.exit(0))",
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, limit=1 << 24)
        out = []

        async def handle(rpc):
            try:
                r = await tk.execute(rpc["name"], rpc.get("args"))
                txt = r.output
            except Exception as e:
                txt = "error: %s" % e
            proc.stdin.write((json.dumps({"id": rpc["id"], "result": txt}) + "\n").encode())
            await proc.stdin.drain()

        tasks = []
        async for raw in proc.stdout:
            line = raw.decode().rstrip("\n")
            if line.startswith("@@"):
                tasks.append(asyncio.create_task(handle(json.loads(line[2:]))))  # concurrent => Promise.all fans out
            else:
                out.append(line)
        await asyncio.gather(*tasks)
        await proc.wait()
        return "\n".join(out) + "\n"

    async def repl_fn(a):
        state["next"] += 1
        sid = state["next"]
        if a.get("detach"):
            async def bg():
                o = await work(a["code"])
                events.append((sid, o))
            pending.append(asyncio.create_task(bg()))
            return "script %d detached" % sid
        return await work(a["code"])

    async def poll_fn(a):
        await asyncio.gather(*pending)
        pending.clear()
        s = ["script %d: %s" % (i, o.strip()) for i, o in events]
        events.clear()
        return "\n".join(s)

    repl = tool("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
                {"code": {"type": "string"}, "detach": {"type": "boolean"}}, repl_fn)
    poll = tool("Poll", "Wait for detached scripts; returns their output.", {}, poll_fn)
    add = tool("add", "add two numbers", {"a": {"type": "number"}, "b": {"type": "number"}},
               lambda a: str(a["a"] + a["b"]))
    tk = await newtk(repl, poll, add)
    js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
    seen_tools = []
    m = Mock([lambda r: call("c1", "REPL", {"code": js}),
              lambda r: call("c2", "REPL", {"code": js, "detach": True}),
              lambda r: call("c3", "Poll", {}),
              lambda r: say("done")])

    def before_llm(ev):
        keep = [t for t in ev["tools"] if '"name": "add"' not in json.dumps(t)]
        return {"messages": ev["messages"], "tools": keep}

    c = client(m.url, max_turns=8, hooks={"before_llm": before_llm})
    res = await c.run("add things", tk)
    m.close()
    print("tools visible to model:", [x["function"]["name"] for x in m.reqs[0].get("tools", [])])
    for mm in res.messages:
        if mm.get("role") == "tool":
            print("tool result:", str(mm["content"]).strip())
    print("status", res.status, "turns", res.turns)


# ---------------- spike 3: verify + resume ----------------
async def verify():
    st = {"fails": 2, "retries": 0}
    m = Mock([lambda r: say("first attempt"), lambda r: say("second attempt"), lambda r: say("third attempt")])

    def after_round(ev):
        if not ev["final"] or st["fails"] == 0 or st["retries"] >= 3:
            return None
        st["fails"] -= 1
        st["retries"] += 1
        return {"inject": ["verify failed (#%d): tests red, fix and finish" % st["retries"]]}

    c = client(m.url, max_turns=10, hooks={"after_round": after_round})
    res = await c.run("do it", await newtk())
    m.close()
    print("verify-retry: status", res.status, "turns", res.turns, "retries", st["retries"], "text", res.text)

    loop = [(lambda i: (lambda r: call("t%d" % i, "noop", {})))(i) for i in range(6)] + [lambda r: say("finished")]
    m2 = Mock(loop)
    noop = tool("noop", "noop", {}, lambda a: "ok")
    c2 = client(m2.url, max_turns=3)
    tk = await newtk(noop)
    r1 = await c2.ask("long job", tk, id="job-1")
    print("resume run1: status", r1.status, "limit", r1.limit, "turns", r1.turns)
    stored = await c2.conversation_store.get("job-1")
    ids = {x.get("tool_call_id") for x in stored if x.get("role") == "tool"}
    dangling = sum(1 for x in stored for t in (x.get("tool_calls") or []) if t["id"] not in ids)
    print("stored msgs", len(stored), "dangling tool calls", dangling)
    for i in (2, 3):
        try:
            r = await c2.ask("continue", tk, id="job-1")
            print("resume run", i, ": status", r.status, "turns", r.turns, "err None text", r.text)
        except Exception as e:
            print("resume run", i, ": err", repr(e))
    m2.close()


if __name__ == "__main__":
    which = sys.argv[1] if len(sys.argv) > 1 else "all"
    for name, fn in (("freehand", freehand), ("codemode", codemode), ("verify", verify)):
        if which in (name, "all"):
            print("=== " + name)
            asyncio.run(fn())

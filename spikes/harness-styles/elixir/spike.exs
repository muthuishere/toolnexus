# Spike: three opt-in harness styles on the PUBLIC toolnexus Elixir API only.
#   cd elixir && mix run ../spikes/harness-styles/elixir/spike.exs freehand|codemode|verify
alias Toolnexus.{Client, Tool, ToolResult}

defmodule Spike.Mock do
  @moduledoc "Scripted OpenAI-shaped chat-completions server over :gen_tcp (no network, no deps)."
  def start(steps) do
    {:ok, ls} = :gen_tcp.listen(0, [:binary, packet: :http_bin, active: false, reuseaddr: true, ip: {127, 0, 0, 1}])
    {:ok, port} = :inet.port(ls)
    {:ok, st} = Agent.start(fn -> %{i: 0, sizes: [], reqs: []} end)
    pid = spawn(fn -> loop(ls, steps, st) end)
    %{url: "http://127.0.0.1:#{port}", st: st, pid: pid, ls: ls}
  end

  def sizes(m), do: Agent.get(m.st, &Enum.reverse(&1.sizes))
  def reqs(m), do: Agent.get(m.st, &Enum.reverse(&1.reqs))
  def stop(m), do: (Process.exit(m.pid, :kill); :gen_tcp.close(m.ls))

  defp loop(ls, steps, st) do
    {:ok, s} = :gen_tcp.accept(ls)
    handle(s, steps, st)
    loop(ls, steps, st)
  end

  defp handle(s, steps, st) do
    {len, _} = headers(s, 0)
    :inet.setopts(s, packet: :raw)
    {:ok, body} = if len > 0, do: :gen_tcp.recv(s, len, 5000), else: {:ok, ""}
    req = Jason.decode!(body)
    n = Agent.get_and_update(st, fn m -> {m.i, %{m | i: m.i + 1, sizes: [byte_size(body) | m.sizes], reqs: [req | m.reqs]}} end)
    msg = if n < length(steps), do: Enum.at(steps, n).(req), else: %{"role" => "assistant", "content" => "(script exhausted)"}
    fin = if msg["tool_calls"], do: "tool_calls", else: "stop"
    out = Jason.encode!(%{"id" => "x", "object" => "chat.completion", "model" => "mock",
      "choices" => [%{"index" => 0, "message" => msg, "finish_reason" => fin}],
      "usage" => %{"prompt_tokens" => div(byte_size(body), 4), "completion_tokens" => 10, "total_tokens" => div(byte_size(body), 4) + 10}})
    :gen_tcp.send(s, "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: #{byte_size(out)}\r\nconnection: close\r\n\r\n" <> out)
    :gen_tcp.close(s)
  end

  defp headers(s, len) do
    case :gen_tcp.recv(s, 0, 5000) do
      {:ok, {:http_request, _, _, _}} -> headers(s, len)
      {:ok, {:http_header, _, :"Content-Length", _, v}} -> headers(s, String.to_integer(v))
      {:ok, {:http_header, _, _, _, _}} -> headers(s, len)
      {:ok, :http_eoh} -> {len, nil}
    end
  end
end

defmodule Spike do
  def call(id, name, args),
    do: %{"role" => "assistant", "content" => nil,
          "tool_calls" => [%{"id" => id, "type" => "function", "function" => %{"name" => name, "arguments" => Jason.encode!(args)}}]}

  def text(t), do: %{"role" => "assistant", "content" => t}

  def tool(name, desc, props, fun) do
    %Tool{name: name, description: desc, source: "native",
          input_schema: %{"type" => "object", "properties" => props},
          execute: fn args, _ctx -> ToolResult.ok(fun.(args)) end}
  end

  def toolkit(tools), do: Toolnexus.create_toolkit!(builtins: false) |> Toolnexus.Toolkit.register(tools)

  def client(url, opts),
    do: Client.create([base_url: url, style: "openai", model: "mock", api_key: "YOUR_KEY_HERE", retry_base_ms: 1] ++ opts)

  # ---------------- spike 1: freehand ----------------
  def freehand do
    big = String.duplicate("noisy-build-log-line\n", 400)

    script = fn prune ->
      [fn _ -> call("c1", "bash", %{"command" => "make build"}) end,
       fn _ -> call("c2", "bash", %{"command" => "make test"}) end,
       fn _ -> call("c3", "bash", %{"command" => "make lint"}) end] ++
        if(prune, do: [fn _ -> call("c4", "history", %{"prune" => true}) end], else: [fn _ -> call("c4", "bash", %{"command" => "echo again"}) end]) ++
        [fn _ -> call("c5", "bash", %{"command" => "make package"}) end,
         fn _ -> call("c6", "bash", %{"command" => "make ship"}) end,
         fn _ -> text("build and test finished") end]
    end

    run = fn prune ->
      mock = Spike.Mock.start(script.(prune))
      {:ok, flag} = Agent.start(fn -> false end)
      bash = tool("bash", "Run a shell command.", %{"command" => %{"type" => "string"}}, fn _ -> big end)
      hist = tool("history", "Prune stale tool output from your own context.", %{"prune" => %{"type" => "boolean"}},
        fn _ -> Agent.update(flag, fn _ -> true end); "pruned" end)
      tools = if prune, do: [bash, hist], else: [bash]
      before = fn ev ->
        if Agent.get(flag, & &1) do
          n = length(ev.messages)
          msgs = ev.messages |> Enum.with_index() |> Enum.map(fn
            {%{"role" => "tool"} = m, i} when i < n - 2 -> Map.put(m, "content", "[pruned by model]")
            {m, _} -> m
          end)
          %{messages: msgs}
        end
      end
      c = client(mock.url, system_prompt: "You have a shell. Context is yours to manage.", max_turns: 10, hooks: %{before_llm: before})
      res = Client.run(c, "build and test", toolkit(tools))
      sizes = Spike.Mock.sizes(mock)
      Spike.Mock.stop(mock)
      {sizes, res}
    end

    {a, ra} = run.(false)
    {b, rb} = run.(true)
    IO.puts("default  request bytes per turn: #{inspect(a)} status #{ra.status}")
    IO.puts("freehand request bytes per turn: #{inspect(b)} status #{rb.status}")
    # prune is called on turn 4 (index 3); the request AFTER it is index 4.
    IO.puts("after-prune request (turn 5): default #{Enum.at(a, 4)} vs freehand #{Enum.at(b, 4)} bytes; last turn #{List.last(a)} vs #{List.last(b)}")
  end

  # ---------------- spike 2: codemode ----------------
  @prelude ~S"""
  const rl=require('readline').createInterface({input:process.stdin});
  let _id=0;const _p={};
  rl.on('line',l=>{const m=JSON.parse(l);_p[m.id](m.result);delete _p[m.id]});
  const tools=new Proxy({},{get:(_,name)=>(args)=>new Promise(r=>{const i=++_id;_p[i]=r;console.log('@@'+JSON.stringify({id:i,name,args:args||{}}))})});
  const log=(...a)=>console.log(a.join(' '));
  """

  def codemode do
    {:ok, st} = Agent.start(fn -> %{tk: nil, next: 0, events: [], running: []} end)
    node = System.find_executable("node") || raise "node not found"

    repl = tool("REPL", "Run JavaScript. Every toolkit tool is tools.<name>(args). detach:true runs in background; read with Poll.",
      %{"code" => %{"type" => "string"}, "detach" => %{"type" => "boolean"}},
      fn a ->
        sid = Agent.get_and_update(st, fn m -> {m.next + 1, %{m | next: m.next + 1}} end)
        src = @prelude <> "(async()=>{" <> a["code"] <> "\n})().then(()=>{rl.close();process.stdin.destroy()})"
        work = fn ->
          port = Port.open({:spawn_executable, node}, [:binary, :exit_status, {:line, 1_000_000}, args: ["-e", src]])
          pump(port, st, "")
        end

        if a["detach"] == true do
          pid = spawn(fn ->
            o = work.()
            Agent.update(st, fn m -> %{m | events: m.events ++ [{sid, o}]} end)
          end)
          Agent.update(st, fn m -> %{m | running: [pid | m.running]} end)
          "script #{sid} detached"
        else
          work.()
        end
      end)

    poll = tool("Poll", "Wait for detached scripts; returns their output.", %{}, fn _ ->
      pids = Agent.get_and_update(st, fn m -> {m.running, %{m | running: []}} end)
      Enum.each(pids, fn p -> r = Process.monitor(p); receive do {:DOWN, ^r, _, _, _} -> :ok end end)
      evs = Agent.get_and_update(st, fn m -> {m.events, %{m | events: []}} end)
      evs |> Enum.map(fn {sid, o} -> "script #{sid}: #{String.trim(o)}" end) |> Enum.join("\n")
    end)

    add = tool("add", "add two numbers", %{"a" => %{"type" => "number"}, "b" => %{"type" => "number"}},
      fn a -> to_string(a["a"] + a["b"]) end)

    tk = toolkit([repl, poll, add])
    Agent.update(st, &%{&1 | tk: tk})

    js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20})]);log('sum',xs.join(','))"
    js2 = "await new Promise(r=>setTimeout(r,300));const x=await tools.add({a:100,b:200});log('detached sum',x)"

    mock = Spike.Mock.start([
      fn _ -> call("c1", "REPL", %{"code" => js}) end,
      fn _ -> call("c2", "REPL", %{"code" => js2, "detach" => true}) end,
      fn _ -> call("c3", "Poll", %{}) end,
      fn _ -> text("done") end
    ])

    # public-API tool-list override: only REPL + Poll reach the model.
    before = fn ev ->
      %{tools: Enum.filter(ev.tools, fn t -> name_of(t) in ["REPL", "Poll"] end)}
    end

    c = client(mock.url, max_turns: 10, hooks: %{before_llm: before})
    res = Client.run(c, "add things", tk)
    reqs = Spike.Mock.reqs(mock)
    Spike.Mock.stop(mock)

    seen = Enum.map(reqs, fn r -> (r["tools"] || []) |> Enum.map(&get_in(&1, ["function", "name"])) end)
    IO.puts("tools the model saw per request: #{inspect(seen)}")
    toolmsgs = for m <- res.messages, m["role"] == "tool", do: m["content"]
    IO.puts("tool results: #{inspect(toolmsgs)}")
    IO.puts("status #{res.status} turns #{res.turns} text #{inspect(res.text)}")
  end

  defp name_of(%{name: n}), do: n
  defp name_of(%{"name" => n}), do: n
  defp name_of(%{"function" => %{"name" => n}}), do: n
  defp name_of(_), do: nil

  # read node's stdout lines; "@@{...}" lines are RPC calls into the toolkit's execute.
  defp pump(port, st, acc, partial \\ "") do
    receive do
      {^port, {:data, {:noeol, p}}} -> pump(port, st, acc, partial <> p)
      {^port, {:data, {:eol, l}}} ->
        l = partial <> l
        if String.starts_with?(l, "@@") do
          rpc = Jason.decode!(binary_part(l, 2, byte_size(l) - 2))
          tk = Agent.get(st, & &1.tk)
          txt =
            try do
              Toolnexus.Toolkit.execute(tk, rpc["name"], rpc["args"]).output
            rescue
              e -> "error: " <> Exception.message(e)
            end
          Port.command(port, Jason.encode!(%{"id" => rpc["id"], "result" => txt}) <> "\n")
          pump(port, st, acc)
        else
          pump(port, st, acc <> l <> "\n")
        end
      {^port, {:exit_status, _}} -> acc
    after
      15_000 -> acc <> "(timeout)\n"
    end
  end

  # ---------------- spike 3: verify + resume ----------------
  def verify do
    IO.puts("== verify-retry (after_round hook, cap 3) ==")
    mock = Spike.Mock.start([fn _ -> text("done v1") end, fn _ -> text("done v2") end,
                             fn _ -> text("done v3") end, fn _ -> text("VERIFIED") end])
    {:ok, n} = Agent.start(fn -> 0 end)
    hook = fn ev ->
      cond do
        ev.final and not String.contains?(ev.text || "", "VERIFIED") and Agent.get(n, & &1) < 3 ->
          k = Agent.get_and_update(n, fn x -> {x + 1, x + 1} end)
          %{inject: ["verification failed (attempt #{k}); re-check and fix"]}
        true -> %{}
      end
    end
    c = client(mock.url, max_turns: 10, hooks: %{after_round: hook})
    res = Client.run(c, "do the task", toolkit([]))
    IO.puts("llm requests #{length(Spike.Mock.sizes(mock))} injections #{Agent.get(n, & &1)} status #{res.status} turns #{res.turns} text #{inspect(res.text)}")
    Spike.Mock.stop(mock)

    IO.puts("== resume (max_turns 2, same conversation id) ==")
    add = tool("add", "add two numbers", %{"a" => %{"type" => "number"}, "b" => %{"type" => "number"}},
      fn a -> to_string(a["a"] + a["b"]) end)
    tk = toolkit([add])
    mock = Spike.Mock.start([
      fn _ -> call("t1", "add", %{"a" => 1, "b" => 1}) end,
      fn _ -> call("t2", "add", %{"a" => 2, "b" => 2}) end,
      fn _ -> call("t3", "add", %{"a" => 3, "b" => 3}) end,
      fn _ -> call("t4", "add", %{"a" => 4, "b" => 4}) end,
      fn _ -> text("all done") end
    ])
    c2 = client(mock.url, max_turns: 2)
    r1 = Client.ask(c2, "start the job", tk, "job-1")
    IO.puts("resume run 1: status #{r1.status} turns #{r1.turns} text #{inspect(r1.text)}")
    stored = Client.InMemoryConversationStore.get(Client.conversation_store(c2), "job-1") || []
    calls = for m <- stored, tc <- (m["tool_calls"] || []), do: tc["id"]
    results = for m <- stored, m["role"] == "tool", do: m["tool_call_id"]
    dangling = calls -- results
    IO.puts("stored msgs #{length(stored)} dangling tool calls #{length(dangling)} #{inspect(dangling)}")
    for i <- 2..3 do
      r = Client.ask(c2, "continue", tk, "job-1")
      IO.puts("resume run #{i}: status #{r.status} turns #{r.turns} text #{inspect(r.text)}")
    end
    Spike.Mock.stop(mock)
  end
end

case System.argv() do
  ["freehand" | _] -> Spike.freehand()
  ["codemode" | _] -> Spike.codemode()
  ["verify" | _] -> Spike.verify()
  _ -> IO.puts("usage: spike.exs freehand|codemode|verify")
end

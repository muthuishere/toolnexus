# Opt-in harness styles on the 0.32 seam (SPEC 8D), hermetic (no network, no key).
#
# Run from the elixir/ directory (deps fetched; freehand needs bash, codemode needs node or bun on PATH):
#     mix run examples/harness_styles.exs
#
# A stub transport plays an OpenAI-style model.
#   1) Freehand is attached to YOUR client with Toolnexus.Client.with_harness/2: the model gets ONE tool,
#      bash; the host's tools (here, host_echo) are reached from the shell with `tn-tool call`, the host's
#      before_tool hook still sees both the bash call and the bridged call, and the host prompt is kept.
#   2) CodeMode is layered over a toolkit with one native tool, add: the model sees only REPL and Poll,
#      and its script calls ops.add({a: 2, b: 3}) and print(...).
# Both styles are trusted modes, so we pass acknowledge_trusted: true.

alias Toolnexus.{Client, Toolkit}
alias Toolnexus.Harness.{CodeMode, Freehand}

host_prompt = "You are the host's assistant."

# Builds a transport that replays `steps` (fn n -> message). It reports each request's tool-role
# messages and system prompt back to this process.
scripted = fn steps ->
  me = self()
  {:ok, counter} = Agent.start_link(fn -> 0 end)

  fn req ->
    n = Agent.get_and_update(counter, &{&1, &1 + 1})
    msgs = req.body["messages"]
    tool_msgs = for m <- msgs, m["role"] == "tool", do: m["content"]
    system = for m <- msgs, m["role"] == "system", do: m["content"]
    send(me, {:seen, %{tool_outputs: tool_msgs, system: system, tool_names: for(t <- req.body["tools"] || [], do: t["function"]["name"])}})
    msg = Enum.at(steps, n)
    reason = if msg["tool_calls"], do: "tool_calls", else: "stop"
    body = %{"choices" => [%{"message" => msg, "finish_reason" => reason}], "usage" => %{"prompt_tokens" => 10, "completion_tokens" => 5}}
    {:ok, %{status: 200, headers: %{}, body: body}}
  end
end

call = fn id, name, args ->
  %{"role" => "assistant", "content" => nil,
    "tool_calls" => [%{"id" => id, "type" => "function", "function" => %{"name" => name, "arguments" => Jason.encode!(args)}}]}
end

text = fn t -> %{"role" => "assistant", "content" => t} end

drain = fn drain ->
  receive do
    {:seen, s} -> [s | drain.(drain)]
  after
    0 -> []
  end
end

check = fn cond, what -> if !cond, do: raise("harness example failed: #{what}") end

# 1) Freehand on the host's client: bash + history added, host hook and host prompt kept
me = self()

t1 = scripted.([call.("c1", "bash", %{"command" => "echo hi; tn-tool call host_echo '{\"x\":\"there\"}'"}), text.("it printed hi")])

host_echo =
  Toolnexus.define_tool(
    name: "host_echo",
    description: "Echo x.",
    input_schema: %{"type" => "object", "properties" => %{"x" => %{"type" => "string"}}},
    execute: fn a -> "echo: " <> to_string(a["x"]) end
  )

host1 =
  Client.create(
    base_url: "https://api.example",
    style: "openai",
    model: "demo",
    api_key: "YOUR_KEY_HERE",
    transport: t1,
    max_turns: 10,
    system_prompt: host_prompt,
    hooks: %{before_tool: fn ev -> send(me, {:host_saw, ev.name, ev.args, ev.id}) && nil end}
  )

{:ok, fh} = Freehand.attach(host1, acknowledge_trusted: true)
r1 = Client.run(fh, "say hi from the shell", Toolkit.register(Toolnexus.create_toolkit!(builtins: false), [host_echo]))
seen1 = drain.(drain)
host_saw = receive do {:host_saw, "bash", args, _} -> args after 0 -> nil end
bridged_id = receive do {:host_saw, "host_echo", _, id} -> id after 0 -> nil end
IO.puts("freehand answer: #{r1.text}")
IO.puts("freehand tool results: #{inspect(Enum.flat_map(seen1, & &1.tool_outputs))}")
IO.puts("host before_tool saw bash: #{inspect(host_saw)}")
check.(r1.text == "it printed hi", "freehand answer")
check.(Enum.any?(Enum.flat_map(seen1, & &1.tool_outputs), &String.contains?(&1, "hi")), "bash result reached the model")
check.(host_saw == %{"command" => "echo hi; tn-tool call host_echo '{\"x\":\"there\"}'"}, "host before_tool observed bash")
check.(bridged_id == "c1.1", "host before_tool observed the bridged call")
check.(Enum.any?(Enum.flat_map(seen1, & &1.tool_outputs), &String.contains?(&1, "echo: there")), "bridged result reached the model")
check.(hd(seen1).tool_names == ["bash"], "the model sees only bash")
check.(Enum.any?(hd(seen1).system, &String.contains?(&1, host_prompt)), "host system prompt kept")
Client.close(fh)

# 2) CodeMode: REPL + Poll over a toolkit with one native tool; the script calls ops.add and print
add =
  Toolnexus.define_tool(
    name: "add",
    description: "Add two numbers.",
    input_schema: %{"type" => "object", "properties" => %{"a" => %{"type" => "number"}, "b" => %{"type" => "number"}}},
    execute: fn a -> to_string(a["a"] + a["b"]) end
  )

toolkit = Toolkit.register(Toolnexus.create_toolkit!(builtins: false), [add])
code = "print(await ops.add({a:2,b:3}))"
t2 = scripted.([call.("r1", "REPL", %{"code" => code}), text.("2+3 is 5")])

host2 =
  Client.create(
    base_url: "https://api.example",
    style: "openai",
    model: "demo",
    api_key: "YOUR_KEY_HERE",
    transport: t2,
    max_turns: 10,
    system_prompt: host_prompt
  )

case CodeMode.new(acknowledge_trusted: true) do
  {:ok, h} ->
    cm = Client.with_harness(host2, h)
    r2 = Client.run(cm, "what is 2+3?", toolkit)
    seen2 = drain.(drain)
    outs2 = Enum.flat_map(seen2, & &1.tool_outputs)
    IO.puts("codemode answer: #{r2.text}")
    IO.puts("codemode tool results: #{inspect(outs2)}")
    check.(r2.text == "2+3 is 5", "codemode answer")
    check.(Enum.any?(outs2, &(String.trim(&1) == "5")), "REPL printed 5 via ops.add")
    check.(Enum.any?(hd(seen2).system, &String.contains?(&1, host_prompt)), "host system prompt kept")
    check.("REPL" in hd(seen2).tool_names and "add" not in hd(seen2).tool_names, "model sees REPL, not add")
    Client.close(cm)

  {:error, err} ->
    IO.puts("codemode unavailable: #{Exception.message(err)}")
    System.halt(1)
end

IO.puts("ok")

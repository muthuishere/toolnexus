# Opt-in harness styles (SPEC 8D), hermetic (no network, no key).
#
# Run from the elixir/ directory (deps fetched; CodeMode needs node on PATH):
#     mix run examples/harness_styles.exs
#
# A stub transport plays an OpenAI-style model. (1) Freehand: bash + history tools;
# the model runs `echo hi` then answers. (2) CodeMode: REPL + Poll over a toolkit with
# one native tool, add; the model runs a script that calls tools.add, then answers.
# Both styles are trusted modes, so we pass acknowledge_trusted: true.

alias Toolnexus.{CodeMode, Freehand, Toolkit}

# Builds a transport that replays `steps` (fn n -> message) and reports each request's
# tool-role messages back to this process.
scripted = fn steps ->
  me = self()
  {:ok, counter} = Agent.start_link(fn -> 0 end)

  fn req ->
    n = Agent.get_and_update(counter, &{&1, &1 + 1})
    tool_msgs = for m <- req.body["messages"], m["role"] == "tool", do: m["content"]
    send(me, {:tool_outputs, tool_msgs})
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

client_opts = fn transport ->
  [base_url: "https://api.example", style: "openai", model: "demo", api_key: "YOUR_KEY_HERE", transport: transport, max_turns: 10]
end

drain = fn drain ->
  receive do
    {:tool_outputs, o} -> [o | drain.(drain)]
  after
    0 -> []
  end
end

# 1) FreehandClient: bash + history
t1 = scripted.([call.("c1", "bash", %{"command" => "echo hi"}), text.("it printed hi")])
{:ok, fh} = Freehand.create(client: client_opts.(t1), acknowledge_trusted: true)
r1 = Freehand.run(fh, "say hi from the shell")
IO.puts("freehand answer: #{r1.text}")
outs1 = drain.(drain) |> List.flatten()
IO.puts("freehand tool results: #{inspect(outs1)}")
true = r1.text == "it printed hi"
true = Enum.any?(outs1, &String.contains?(&1, "hi"))

# 2) CodeModeClient: REPL + Poll over a toolkit with one native tool
add =
  Toolnexus.define_tool(
    name: "add",
    description: "Add two numbers.",
    input_schema: %{"type" => "object", "properties" => %{"a" => %{"type" => "number"}, "b" => %{"type" => "number"}}},
    execute: fn a -> to_string(a["a"] + a["b"]) end
  )

toolkit = Toolkit.register(Toolnexus.create_toolkit!(builtins: false), [add])
code = "log(await tools.add({a:2,b:3}))"
t2 = scripted.([call.("r1", "REPL", %{"code" => code}), text.("2+3 is 5")])

case CodeMode.create(tools: toolkit, client: client_opts.(t2), acknowledge_trusted: true) do
  {:ok, cm} ->
    r2 = CodeMode.run(cm, "what is 2+3?")
    IO.puts("codemode answer: #{r2.text}")
    outs2 = drain.(drain) |> List.flatten()
    IO.puts("codemode tool results: #{inspect(outs2)}")
    true = r2.text == "2+3 is 5"
    true = Enum.any?(outs2, &String.contains?(&1, "5"))

  {:error, msg} ->
    IO.puts("codemode skipped: #{msg}")
    System.halt(1)
end

IO.puts("ok")

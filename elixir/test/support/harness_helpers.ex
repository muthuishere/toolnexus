defmodule Toolnexus.TestHarnessHelpers do
  @moduledoc false
  # Scripted in-process "models" and tiny tools for the harness tests (hermetic, no network).
  alias Toolnexus.{Client, Tool, ToolResult, Toolkit}

  @doc "Steps are fn req -> answer end; past the end the model answers \"done\". Returns {generate, reqs_fun}."
  def scripted(steps) do
    {:ok, a} = Agent.start_link(fn -> {0, []} end)

    gen = fn req ->
      i = Agent.get_and_update(a, fn {i, reqs} -> {i, {i + 1, reqs ++ [req]}} end)

      case Enum.at(steps, i) do
        nil -> %{content: "done"}
        f -> f.(req)
      end
    end

    {gen, fn -> Agent.get(a, &elem(&1, 1)) end}
  end

  def call(id, name, args), do: %{tool_calls: [%{id: id, name: name, arguments: args}]}
  def text(t), do: %{content: t}

  def tool(name, fun) do
    %Tool{
      name: name,
      description: "test tool " <> name,
      input_schema: %{"type" => "object", "properties" => %{"x" => %{"type" => "string"}}},
      source: "custom",
      execute: fn args, ctx ->
        case fun.(args, ctx) do
          %ToolResult{} = r -> r
          s -> %ToolResult{output: to_string(s)}
        end
      end
    }
  end

  def toolkit(tools), do: Toolkit.register(%Toolkit{}, tools)

  def client(generate, opts \\ []), do: Client.create_in_process([model: "m", generate: generate] ++ opts)

  def tool_outputs(req), do: for(m <- req.messages, m["role"] == "tool", do: m["content"])
  def tool_names(req), do: for(t <- req.body["tools"] || [], do: t["function"]["name"])

  def tmp_state(name) do
    dir = Path.join(System.tmp_dir!(), "tn-#{name}-" <> Integer.to_string(System.unique_integer([:positive])))
    File.mkdir_p!(dir)
    dir
  end
end

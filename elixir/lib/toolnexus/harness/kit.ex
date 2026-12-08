defmodule Toolnexus.Harness.Kit do
  @moduledoc """
  The reusable conformance kit for `Toolnexus.Harness` adapters (SPEC 8D). An adapter's own test
  calls `run/1` with a factory; it passes only when the three seam properties hold: hooks chain
  without overwriting the host's, cancellation reaches the harness's tools, and `close` is
  idempotent.

      assert :ok = Toolnexus.Harness.Kit.run(new: fn -> MyHarness.new() end)

  Options:

    * `:new` — `(-> {:ok, harness} | harness)`, called once per check
    * `:cancel_tool` / `:cancel_args` — one of the harness's tools that blocks for a long time. The
      kit runs a turn that calls it, kills the process running the turn (a cancelled turn) and
      expects `:cancelled?` to turn true within five seconds
    * `:cancelled?` — `(-> boolean)`, true once whatever the blocking tool held is released
      (omit it, with `:cancel_tool`, to only check the turn dies)

  Returns `:ok` or `{:error, [reason]}`.
  """

  alias Toolnexus.{Client, Harness, Tool, ToolResult, Toolkit}

  @spec run(keyword()) :: :ok | {:error, [String.t()]}
  def run(opts) do
    new = Keyword.fetch!(opts, :new)

    failures =
      check_hooks(new) ++ check_cancel(new, opts) ++ check_close(new)

    if failures == [], do: :ok, else: {:error, failures}
  end

  defp build(new) do
    case new.() do
      {:ok, h} -> h
      h -> h
    end
  end

  defp model(tool, args, log) do
    {:ok, n} = Agent.start_link(fn -> 0 end)

    fn req ->
      sys = Enum.find(req.messages, &(&1["role"] == "system"))
      Agent.update(log, &[{:system, sys && sys["content"]} | &1])
      i = Agent.get_and_update(n, &{&1 + 1, &1 + 1})

      if tool && i == 1,
        do: %{tool_calls: [%{id: "call_1", name: tool, arguments: args}]},
        else: %{content: "done"}
    end
  end

  defp check_hooks(new) do
    h = build(new)
    {:ok, log} = Agent.start_link(fn -> [] end)
    note = fn x -> Agent.update(log, &[x | &1]) end

    host_hooks = %{
      before_llm: fn _ -> note.("host.before_llm") && nil end,
      before_tool: fn ev -> note.("host.before_tool:" <> ev.name) && nil end,
      after_tool: fn ev -> note.("host.after_tool:" <> ev.name) && nil end
    }

    client =
      Client.create_in_process(
        model: "m",
        generate: model("host_echo", %{}, log),
        system_prompt: "HOST-PROMPT",
        hooks: host_hooks,
        harness: h
      )

    echo = %Tool{
      name: "host_echo",
      description: "echo",
      input_schema: %{"type" => "object"},
      source: "custom",
      execute: fn _a, _c -> %ToolResult{output: "echoed"} end
    }

    tk = Toolkit.register(%Toolkit{}, [echo])
    res = Client.run(client, "go", tk)
    entries = Agent.get(log, &Enum.reverse/1)
    Client.close(client)

    status = if res.status == "done", do: [], else: ["hooks check: run ended #{res.status}, not done"]

    entries = Enum.filter(entries, &is_binary/1) ++ Enum.filter(entries, &is_tuple/1)

    dropped =
      for want <- ["host.before_llm", "host.before_tool:host_echo", "host.after_tool:host_echo"],
          want not in entries,
          do: "host hook #{inspect(want)} was dropped; saw #{inspect(entries)}"

    prompt =
      case Enum.find_value(entries, fn {:system, s} -> s; _ -> nil end) do
        s when is_binary(s) -> if String.contains?(s, "HOST-PROMPT"), do: [], else: ["host system prompt was overwritten: #{inspect(s)}"]
        _ -> ["no system prompt reached the model"]
      end

    status ++ dropped ++ prompt
  end

  defp check_cancel(new, opts) do
    case opts[:cancel_tool] do
      nil ->
        []

      tool ->
        h = build(new)
        {:ok, log} = Agent.start_link(fn -> [] end)

        client =
          Client.create_in_process(model: "m", generate: model(tool, opts[:cancel_args] || %{}, log), harness: h)

        pid = spawn(fn -> Client.run(client, "go", nil) end)
        mon = Process.monitor(pid)
        Process.sleep(400)
        Process.exit(pid, :kill)

        released =
          receive do
            {:DOWN, ^mon, :process, _, _} -> wait_cancelled(opts[:cancelled?], 5000)
          after
            5000 -> false
          end

        Client.close(client)
        if released, do: [], else: ["cancelling the turn did not stop the harness tool"]
    end
  end

  defp wait_cancelled(nil, _ms), do: true

  defp wait_cancelled(f, ms) do
    cond do
      f.() -> true
      ms <= 0 -> false
      true ->
        Process.sleep(50)
        wait_cancelled(f, ms - 50)
    end
  end

  defp check_close(new) do
    h = build(new)
    results = for _ <- 1..3, do: Harness.close_all([h])

    case Enum.reject(results, &(&1 == :ok)) do
      [] -> []
      bad -> ["close is not idempotent: #{inspect(bad)}"]
    end
  end
end

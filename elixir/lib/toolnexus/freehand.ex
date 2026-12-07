defmodule Toolnexus.Freehand do
  @moduledoc """
  OPT-IN client style modelled on Microsoft's FreeHand: a tiny prompt, two tools
  (`bash` and `history`), and a model-triggered prune of its own history.

  Built only on the public toolnexus API; core is untouched and nothing here is
  loaded unless you call it. Automatic compaction and stop-recovery stay off
  (the model manages its own context), so a one-time stderr warning is printed
  unless you pass `acknowledge_trusted: true`.

  ## Options

    * `:client` — keyword list passed to `Toolnexus.Client.create/1`. `:system_prompt` and
      `:hooks` are replaced by this style (as in the Go reference).
    * `:shell` — interpreter argv, default `["bash", "-lc"]`
    * `:dir` — working directory for commands
    * `:acknowledge_trusted` — silence the one-time warning
  """

  alias Toolnexus.{Client, Tool, ToolResult, Toolkit}

  @prompt "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with prune=true to replace it with a stub. Work until the task is done, then answer briefly."

  @warning "toolnexus/freehand: trusted mode - automatic compaction and stop-recovery are off; the model manages its own context. Set acknowledge_trusted to silence."

  @warned_key {__MODULE__, :warned}

  defstruct [:client, :toolkit]

  @type t :: %__MODULE__{client: Client.t(), toolkit: Toolkit.t()}

  @doc "The system prompt this style installs."
  def prompt, do: @prompt

  @doc "Like `create/1`, raising on error."
  def create!(opts \\ []) do
    {:ok, c} = create(opts)
    c
  end

  @doc "Build a FreeHand client. Returns `{:ok, t}`."
  @spec create(keyword()) :: {:ok, t()}
  def create(opts \\ []) do
    warn_once(Keyword.get(opts, :acknowledge_trusted, false))

    shell =
      case Keyword.get(opts, :shell) do
        s when is_list(s) and s != [] -> s
        _ -> ["bash", "-lc"]
      end

    dir = Keyword.get(opts, :dir)
    pruned = :atomics.new(1, [])

    bash = %Tool{
      name: "bash",
      description: "Run a shell command; returns combined stdout/stderr.",
      source: "native",
      input_schema: %{
        "type" => "object",
        "required" => ["command"],
        "properties" => %{
          "command" => %{"type" => "string"},
          "timeout_seconds" => %{"type" => "number"}
        }
      },
      execute: fn args, _ctx ->
        secs =
          case args["timeout_seconds"] do
            v when is_number(v) and v > 0 -> v
            _ -> 120
          end

        ToolResult.ok(run_shell(shell, to_string(args["command"]), dir, round(secs * 1000)))
      end
    }

    history = %Tool{
      name: "history",
      description: "Prune stale tool output from your own context (prune=true).",
      source: "native",
      input_schema: %{"type" => "object", "properties" => %{"prune" => %{"type" => "boolean"}}},
      execute: fn _args, _ctx ->
        :atomics.put(pruned, 1, 1)
        ToolResult.ok("ok: older tool output will be stubbed")
      end
    }

    toolkit = Toolnexus.create_toolkit!(builtins: false) |> Toolkit.register([bash, history])

    before = fn ev ->
      if :atomics.get(pruned, 1) == 0 do
        nil
      else
        n = length(ev.messages)

        msgs =
          ev.messages
          |> Enum.with_index()
          |> Enum.map(fn
            {%{"role" => "tool"} = m, i} when i < n - 2 ->
              Map.put(m, "content", "[pruned by model]")

            {m, _} ->
              m
          end)

        %{messages: msgs}
      end
    end

    client_opts =
      opts
      |> Keyword.get(:client, [])
      |> Keyword.put(:system_prompt, @prompt)
      |> Keyword.put(:hooks, %{before_llm: before})

    {:ok, %__MODULE__{client: Client.create(client_opts), toolkit: toolkit}}
  end

  @doc "Run a prompt. Extra `opts` go to `Toolnexus.Client.run/4`."
  def run(%__MODULE__{client: c, toolkit: tk}, prompt, opts \\ []),
    do: Client.run(c, prompt, tk, opts)

  @doc false
  def reset_warning, do: :persistent_term.erase(@warned_key)

  defp warn_once(true), do: :ok

  defp warn_once(_) do
    unless :persistent_term.get(@warned_key, false) do
      :persistent_term.put(@warned_key, true)
      IO.puts(:stderr, @warning)
    end

    :ok
  end

  defp run_shell([exe | rest], command, dir, timeout_ms) do
    case System.find_executable(exe) do
      nil ->
        "\n[exit: exec: \"#{exe}\": executable file not found in $PATH]"

      path ->
        port_opts = [:binary, :exit_status, :stderr_to_stdout, :hide, args: rest ++ [command]]
        port_opts = if dir, do: [{:cd, dir} | port_opts], else: port_opts
        port = Port.open({:spawn_executable, path}, port_opts)
        collect(port, [], System.monotonic_time(:millisecond) + timeout_ms)
    end
  end

  defp collect(port, acc, deadline) do
    left = max(deadline - System.monotonic_time(:millisecond), 0)

    receive do
      {^port, {:data, d}} -> collect(port, [acc, d], deadline)
      {^port, {:exit_status, 0}} -> IO.iodata_to_binary(acc)
      {^port, {:exit_status, n}} -> IO.iodata_to_binary(acc) <> "\n[exit: exit status #{n}]"
    after
      left ->
        kill(port)
        IO.iodata_to_binary(acc) <> "\n[exit: signal: killed]"
    end
  end

  defp kill(port) do
    with {:os_pid, pid} <- Port.info(port, :os_pid) do
      System.cmd("kill", ["-9", Integer.to_string(pid)], stderr_to_stdout: true)
    end

    try do
      Port.close(port)
    rescue
      _ -> :ok
    end
  end
end

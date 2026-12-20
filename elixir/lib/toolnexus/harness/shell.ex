defmodule Toolnexus.Harness.Shell do
  @moduledoc false
  # Runs one shell command for a harness tool and guarantees the OS process tree dies with the
  # caller. Closing an Erlang port does not kill its OS child, so the port is owned by an
  # unlinked watcher process that monitors the caller (the tool process): when the caller is
  # killed (a cancelled turn) or the timeout fires, the watcher kills the whole tree.

  @doc """
  Run `command` under `shell` (argv prefix, e.g. `["bash", "-lc"]`). Returns the combined
  stdout/stderr, with `"\n[exit: exit status N]"` appended on a non-zero exit and
  `"\n[exit: signal: killed]"` on timeout. (The 0.32 tail; freehand's own bash tool uses `exec/5`.)
  """
  @spec run([String.t()], String.t(), String.t() | nil, non_neg_integer()) :: String.t()
  def run([exe | _] = shell, command, dir, timeout_ms) do
    case exec(shell, command, dir, timeout_ms) do
      :not_found -> "\n[exit: exec: \"#{exe}\": executable file not found in $PATH]"
      {:failed, reason} -> "[exit: shell watcher failed: #{inspect(reason)}]"
      %{timed_out: true, output: out} -> out <> "\n[exit: signal: killed]"
      %{code: 0, output: out} -> out
      %{code: n, output: out} -> out <> "\n[exit: exit status #{n}]"
    end
  end

  @doc """
  Run `command` and return `%{output, code, timed_out, elapsed_us}`, `:not_found` when the shell is
  missing. `env` is a list of `{name, value}` to set and `{name, false}` to unset in the child.
  """
  @spec exec([String.t()], String.t(), String.t() | nil, non_neg_integer(), list()) ::
          map() | :not_found | {:failed, term()}
  def exec([exe | rest], command, dir, timeout_ms, env \\ []) do
    owner = self()
    ref = make_ref()

    {pid, mon} =
      spawn_monitor(fn -> watcher(owner, ref, exe, rest ++ [command], dir, timeout_ms, env) end)

    receive do
      {^ref, out} ->
        Process.demonitor(mon, [:flush])
        out

      {:DOWN, ^mon, :process, ^pid, reason} ->
        {:failed, reason}
    end
  end

  defp watcher(owner, ref, exe, args, dir, timeout_ms, env) do
    owner_mon = Process.monitor(owner)

    case System.find_executable(exe) do
      nil ->
        send(owner, {ref, :not_found})

      path ->
        opts = [:binary, :exit_status, :stderr_to_stdout, :hide, args: args]
        opts = if dir, do: [{:cd, dir} | opts], else: opts

        opts =
          if env == [],
            do: opts,
            else: [{:env, Enum.map(env, fn {k, v} -> {String.to_charlist(k), if(v, do: String.to_charlist(v), else: false)} end)} | opts]

        port = Port.open({:spawn_executable, path}, opts)
        # a command that has already exited leaves no port to ask; its output and status are queued
        os_pid =
          case Port.info(port, :os_pid) do
            {:os_pid, p} -> p
            _ -> nil
          end

        t0 = System.monotonic_time(:microsecond)
        deadline = System.monotonic_time(:millisecond) + timeout_ms
        collect(owner, ref, owner_mon, port, os_pid, [], deadline, t0)
    end
  end

  defp finish(owner, ref, acc, code, timed_out, t0) do
    send(
      owner,
      {ref,
       %{
         output: IO.iodata_to_binary(acc),
         code: code,
         timed_out: timed_out,
         elapsed_us: System.monotonic_time(:microsecond) - t0
       }}
    )
  end

  defp collect(owner, ref, owner_mon, port, os_pid, acc, deadline, t0) do
    left = max(deadline - System.monotonic_time(:millisecond), 0)

    receive do
      {^port, {:data, d}} ->
        collect(owner, ref, owner_mon, port, os_pid, [acc, d], deadline, t0)

      {^port, {:exit_status, n}} ->
        finish(owner, ref, acc, n, false, t0)

      {:DOWN, ^owner_mon, :process, _, _} ->
        # the caller was cancelled: take the whole tree down with it
        kill_tree(os_pid)
        close(port)
    after
      left ->
        kill_tree(os_pid)
        close(port)
        finish(owner, ref, acc, -1, true, t0)
    end
  end

  defp close(port) do
    Port.close(port)
  rescue
    _ -> :ok
  end

  @doc "SIGKILL `os_pid` and every descendant."
  @spec kill_tree(integer() | nil) :: :ok
  def kill_tree(nil), do: :ok

  def kill_tree(os_pid) do
    # Stop the whole tree first, so no parent can fork or react to a child's death while it is being
    # taken down (a subshell would otherwise run its next command), then kill every process.
    pids = [os_pid | descendants(os_pid)]
    signal("STOP", pids)
    signal("KILL", pids)
    :ok
  end

  defp signal(sig, pids) do
    System.cmd("kill", ["-" <> sig | Enum.map(pids, &Integer.to_string/1)], stderr_to_stdout: true)
  rescue
    _ -> :ok
  end

  defp descendants(root) do
    table =
      try do
        case System.cmd("ps", ["-A", "-o", "pid=,ppid="], stderr_to_stdout: true) do
          {out, 0} ->
            for line <- String.split(out, "\n", trim: true),
                [p, pp] <- [String.split(line)],
                reduce: %{} do
              acc -> Map.update(acc, String.to_integer(pp), [String.to_integer(p)], &[String.to_integer(p) | &1])
            end

          _ ->
            %{}
        end
      rescue
        _ -> %{}
      end

    walk([root], table, [])
  end

  defp walk([], _table, acc), do: acc

  defp walk([p | rest], table, acc) do
    kids = Map.get(table, p, [])
    walk(rest ++ kids, table, acc ++ kids)
  end
end

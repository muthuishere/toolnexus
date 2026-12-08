defmodule Toolnexus.Harness.Shell do
  @moduledoc false
  # Runs one shell command for a harness tool and guarantees the OS process tree dies with the
  # caller. Closing an Erlang port does not kill its OS child, so the port is owned by an
  # unlinked watcher process that monitors the caller (the tool process): when the caller is
  # killed (a cancelled turn) or the timeout fires, the watcher kills the whole tree.

  @doc """
  Run `command` under `shell` (argv prefix, e.g. `["bash", "-lc"]`). Returns the combined
  stdout/stderr, with `"\n[exit: exit status N]"` appended on a non-zero exit and
  `"\n[exit: signal: killed]"` on timeout.
  """
  @spec run([String.t()], String.t(), String.t() | nil, non_neg_integer()) :: String.t()
  def run([exe | rest], command, dir, timeout_ms) do
    owner = self()
    ref = make_ref()
    {pid, mon} = spawn_monitor(fn -> watcher(owner, ref, exe, rest ++ [command], dir, timeout_ms) end)

    receive do
      {^ref, out} ->
        Process.demonitor(mon, [:flush])
        out

      {:DOWN, ^mon, :process, ^pid, reason} ->
        "[exit: shell watcher failed: #{inspect(reason)}]"
    end
  end

  defp watcher(owner, ref, exe, args, dir, timeout_ms) do
    owner_mon = Process.monitor(owner)

    case System.find_executable(exe) do
      nil ->
        send(owner, {ref, "\n[exit: exec: \"#{exe}\": executable file not found in $PATH]"})

      path ->
        opts = [:binary, :exit_status, :stderr_to_stdout, :hide, args: args]
        opts = if dir, do: [{:cd, dir} | opts], else: opts
        port = Port.open({:spawn_executable, path}, opts)
        {:os_pid, os_pid} = Port.info(port, :os_pid)
        deadline = System.monotonic_time(:millisecond) + timeout_ms
        collect(owner, ref, owner_mon, port, os_pid, [], deadline)
    end
  end

  defp collect(owner, ref, owner_mon, port, os_pid, acc, deadline) do
    left = max(deadline - System.monotonic_time(:millisecond), 0)

    receive do
      {^port, {:data, d}} ->
        collect(owner, ref, owner_mon, port, os_pid, [acc, d], deadline)

      {^port, {:exit_status, 0}} ->
        send(owner, {ref, IO.iodata_to_binary(acc)})

      {^port, {:exit_status, n}} ->
        send(owner, {ref, IO.iodata_to_binary(acc) <> "\n[exit: exit status #{n}]"})

      {:DOWN, ^owner_mon, :process, _, _} ->
        # the caller was cancelled: take the whole tree down with it
        kill_tree(os_pid)
        close(port)
    after
      left ->
        kill_tree(os_pid)
        close(port)
        send(owner, {ref, IO.iodata_to_binary(acc) <> "\n[exit: signal: killed]"})
    end
  end

  defp close(port) do
    Port.close(port)
  rescue
    _ -> :ok
  end

  @doc "SIGKILL `os_pid` and every descendant."
  @spec kill_tree(integer()) :: :ok
  def kill_tree(os_pid) do
    pids = descendants(os_pid)
    Enum.each(Enum.reverse([os_pid | pids]), &kill/1)
    :ok
  end

  defp kill(pid) do
    System.cmd("kill", ["-KILL", Integer.to_string(pid)], stderr_to_stdout: true)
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

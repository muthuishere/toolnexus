defmodule Toolnexus.CodeRuntime.Ledger do
  @moduledoc """
  The process ledger (SPEC 8D): one JSON file per engine child in
  `<state dir>/procs/`, written before the child runs its first script and removed when
  the child is closed. A file that outlives its host marks a child that may need reaping.

  Fields (JSON, shared byte-for-byte with the Go port): `pid`, `startedAt`, `procStart`, `hostPid`,
  `hostStartedAt`, `runtime`, `runtimeVersion`, `sessionId`, `lastSeenAt`.

  `list_procs/1` and `reap_stale/1` are the library surface (this port has no CLI). Reaping kills a
  child only when the live process's start time equals the recorded `procStart` (pid-reuse
  safe); on mismatch the entry is removed and nothing is killed.
  """

  @entry_keys ~w(pid startedAt procStart hostPid hostStartedAt runtime runtimeVersion sessionId lastSeenAt)

  @doc """
  The toolnexus state directory: `TOOLNEXUS_STATE_DIR`, else `XDG_STATE_HOME/toolnexus`, else
  `~/Library/Application Support/toolnexus` (macOS), `%LOCALAPPDATA%/toolnexus` (Windows),
  `~/.local/state/toolnexus`.
  """
  @spec state_dir() :: String.t()
  def state_dir do
    win? = match?({:win32, _}, :os.type())
    platform_var = if win?, do: env("LOCALAPPDATA"), else: env("XDG_STATE_HOME")

    cond do
      env("TOOLNEXUS_STATE_DIR") -> env("TOOLNEXUS_STATE_DIR")
      platform_var -> Path.join(platform_var, "toolnexus")
      true -> home_state(win?)
    end
  end

  defp home_state(win?) do
    home = System.user_home()

    cond do
      home in [nil, ""] -> Path.join(System.tmp_dir!(), "toolnexus")
      win? -> Path.join([home, "AppData", "Local", "toolnexus"])
      match?({:unix, :darwin}, :os.type()) -> Path.join([home, "Library", "Application Support", "toolnexus"])
      true -> Path.join([home, ".local", "state", "toolnexus"])
    end
  end

  defp env(name) do
    case System.get_env(name) do
      v when v in [nil, ""] -> nil
      v -> v
    end
  end

  @doc "The directory of ledger files under `state_dir` (default: `state_dir/0`)."
  @spec procs_dir(String.t() | nil) :: String.t()
  def procs_dir(state_dir \\ nil), do: Path.join(state_dir || state_dir(), "procs")

  # ---- OS process facts ----------------------------------------------------

  @months %{"Jan" => 1, "Feb" => 2, "Mar" => 3, "Apr" => 4, "May" => 5, "Jun" => 6, "Jul" => 7,
            "Aug" => 8, "Sep" => 9, "Oct" => 10, "Nov" => 11, "Dec" => 12}

  @doc """
  The OS start time of `pid` as RFC 3339 UTC, from `ps -o lstart=` (LC_ALL=C, second
  resolution). The same call records and verifies, so the two always compare like for like.
  """
  @spec proc_start_time(integer()) :: {:ok, String.t()} | {:error, term()}
  def proc_start_time(pid) when is_integer(pid) do
    case sys("ps", ["-o", "lstart=", "-p", Integer.to_string(pid)]) do
      {out, 0} ->
        case out |> String.split() |> Enum.join(" ") do
          "" -> {:error, :no_such_process}
          s -> {:ok, normalize_lstart(s)}
        end

      _ ->
        {:error, :no_such_process}
    end
  end

  defp normalize_lstart(s) do
    with [_dow, mon, day, hms, year] <- String.split(s, " "),
         m when is_integer(m) <- @months[mon],
         [h, mi, sec] <- hms |> String.split(":") |> Enum.map(&String.to_integer/1),
         {d, ""} <- Integer.parse(day),
         {y, ""} <- Integer.parse(year),
         [utc | _] <- :calendar.local_time_to_universal_time_dst({{y, m, d}, {h, mi, sec}}) do
      {{uy, um, ud}, {uh, umi, us}} = utc

      :io_lib.format("~4..0B-~2..0B-~2..0BT~2..0B:~2..0B:~2..0BZ", [uy, um, ud, uh, umi, us])
      |> IO.iodata_to_binary()
    else
      _ -> s
    end
  rescue
    _ -> s
  end

  @doc "True when `pid` exists (a permission error still means it exists)."
  @spec pid_alive?(integer()) :: boolean()
  def pid_alive?(pid) when is_integer(pid) and pid > 0 do
    case sys("kill", ["-0", Integer.to_string(pid)]) do
      {_, 0} -> true
      {out, _} -> String.contains?(out, "not permitted")
    end
  end

  def pid_alive?(_), do: false

  @doc "SIGTERM."
  def terminate(pid), do: sys("kill", ["-TERM", Integer.to_string(pid)])
  @doc "SIGKILL."
  def force_kill(pid), do: sys("kill", ["-KILL", Integer.to_string(pid)])

  defp sys(cmd, args) do
    System.cmd(cmd, args, stderr_to_stdout: true, env: [{"LC_ALL", "C"}, {"LANG", "C"}])
  rescue
    _ -> {"", 127}
  end

  @doc "This VM's OS pid."
  @spec host_pid() :: integer()
  def host_pid, do: System.pid() |> String.to_integer()

  @doc "This VM's OS start time, in the same format as `procStart`."
  @spec host_started_at() :: String.t()
  def host_started_at do
    case :persistent_term.get({__MODULE__, :host_started_at}, nil) do
      nil ->
        v =
          case proc_start_time(host_pid()) do
            {:ok, s} -> s
            _ -> ""
          end

        :persistent_term.put({__MODULE__, :host_started_at}, v)
        v

      v ->
        v
    end
  end

  # ---- entries -------------------------------------------------------------

  @doc "The ledger file path for a session id."
  def entry_path(state_dir, session_id),
    do: Path.join(procs_dir(state_dir), sanitize(session_id) <> ".json")

  defp sanitize(s), do: String.replace(s, ~r/[^a-zA-Z0-9._-]/, "_")

  @doc "Write one entry atomically (temp file + rename). `entry` uses the camelCase JSON keys."
  @spec write_entry(String.t() | nil, map()) :: :ok | {:error, term()}
  def write_entry(state_dir, %{"sessionId" => sid} = entry) do
    path = entry_path(state_dir, sid)
    tmp = path <> ".tmp-" <> Integer.to_string(:erlang.unique_integer([:positive]))

    with :ok <- File.mkdir_p(Path.dirname(path)),
         :ok <- File.write(tmp, Jason.encode!(Map.take(entry, @entry_keys), pretty: true)),
         :ok <- File.rename(tmp, path) do
      :ok
    else
      {:error, _} = e ->
        File.rm(tmp)
        e
    end
  end

  @doc "Remove one entry (missing is fine)."
  def remove_entry(state_dir, session_id) do
    File.rm(entry_path(state_dir, session_id))
    :ok
  end

  @doc "Rewrite an entry only when its file still exists (heartbeat)."
  def write_entry_if_present(state_dir, %{"sessionId" => sid} = entry) do
    if File.exists?(entry_path(state_dir, sid)), do: write_entry(state_dir, entry), else: {:error, :enoent}
  end

  defp read_entry(path) do
    with {:ok, b} <- File.read(path),
         {:ok, %{"pid" => pid} = m} when is_integer(pid) and pid > 0 <- Jason.decode(b) do
      {:ok, m}
    else
      _ -> :error
    end
  end

  defp info(path, e) do
    cur = host_started_at()

    current =
      e["hostPid"] == host_pid() and (blank?(e["hostStartedAt"]) or cur == "" or e["hostStartedAt"] == cur)

    {child_alive, reused} =
      if pid_alive?(e["pid"]) do
        case proc_start_time(e["pid"]) do
          {:ok, now} -> if now == e["procStart"] and now != "", do: {true, false}, else: {false, true}
          _ -> {false, false}
        end
      else
        {false, false}
      end

    %{
      pid: e["pid"],
      started_at: e["startedAt"],
      proc_start: e["procStart"],
      host_pid: e["hostPid"],
      host_started_at: e["hostStartedAt"],
      runtime: e["runtime"],
      runtime_version: e["runtimeVersion"],
      session_id: e["sessionId"],
      last_seen_at: e["lastSeenAt"],
      path: path,
      current: current,
      host_alive: host_alive?(e),
      child_alive: child_alive,
      pid_reused: reused
    }
  end

  defp blank?(v), do: v in [nil, ""]

  defp host_alive?(e) do
    cond do
      not pid_alive?(e["hostPid"]) -> false
      blank?(e["hostStartedAt"]) -> true
      true ->
        case proc_start_time(e["hostPid"]) do
          {:ok, cur} -> cur == e["hostStartedAt"]
          _ -> true
        end
    end
  end

  @doc """
  Every ledger entry under `state_dir` (default: the state dir), oldest first, each with what
  is true of it now: `:current`, `:host_alive`, `:child_alive`, `:pid_reused`.
  """
  @spec list_procs(String.t() | nil) :: [map()]
  def list_procs(state_dir \\ nil) do
    dir = procs_dir(state_dir)

    case File.ls(dir) do
      {:ok, names} ->
        names
        |> Enum.filter(&String.ends_with?(&1, ".json"))
        |> Enum.flat_map(fn n ->
          p = Path.join(dir, n)

          case read_entry(p) do
            {:ok, e} -> [info(p, e)]
            :error -> []
          end
        end)
        |> Enum.sort_by(& &1.started_at)

      {:error, _} ->
        []
    end
  end

  @doc """
  Kill children whose host is dead, or (with `:older_than_ms`) whose entry has not been refreshed
  for longer than that. Never touches this host's own children. A child is killed only when the
  live process's start time equals the recorded `procStart`; on mismatch (pid reuse) or when the
  process is gone the entry is just removed. Kill is SIGTERM, then SIGKILL after `:grace_ms`
  (default 2000).

  Options: `:state_dir`, `:older_than_ms` (0 = dead hosts only), `:dry_run`, `:grace_ms`. Returns one map
  per candidate: the `list_procs/1` fields plus `:action` (`"killed" | "would-kill" |
  "removed" | "would-remove"`) and `:reason`.
  """
  @spec reap_stale(keyword()) :: [map()]
  def reap_stale(opts \\ []) do
    older = Keyword.get(opts, :older_than_ms, 0)
    dry = Keyword.get(opts, :dry_run, false)
    grace = Keyword.get(opts, :grace_ms, 2000)

    opts
    |> Keyword.get(:state_dir)
    |> list_procs()
    |> Enum.reject(& &1.current)
    |> Enum.flat_map(fn p ->
      case stale_reason(p, older) do
        nil -> []
        reason -> [reap_one(p, reason, dry, grace)]
      end
    end)
  end

  defp stale_reason(%{host_alive: false}, _), do: "host is dead"

  defp stale_reason(p, older) when older > 0 do
    case DateTime.from_iso8601(p.last_seen_at || "") do
      {:ok, t, _} ->
        if DateTime.diff(DateTime.utc_now(), t, :millisecond) > older,
          do: "not seen for over #{older}ms"

      _ ->
        "not seen for over #{older}ms"
    end
  end

  defp stale_reason(_, _), do: nil

  defp reap_one(p, reason, dry, grace) do
    {kill?, reason} =
      cond do
        p.pid_reused ->
          {false, reason <> "; pid now belongs to another process (start time differs), nothing killed"}

        not p.child_alive ->
          {false, reason <> "; child already gone or not verifiable"}

        true ->
          {true, reason}
      end

    action =
      cond do
        kill? and dry -> "would-kill"
        kill? -> "killed"
        dry -> "would-remove"
        true -> "removed"
      end

    if action == "killed", do: kill_gracefully(p.pid, grace)
    unless dry, do: File.rm(p.path)
    p |> Map.put(:action, action) |> Map.put(:reason, reason)
  end

  defp kill_gracefully(pid, grace) do
    terminate(pid)
    deadline = System.monotonic_time(:millisecond) + grace
    wait_gone(pid, deadline) || force_kill(pid)
  end

  defp wait_gone(pid, deadline) do
    cond do
      not pid_alive?(pid) -> true
      System.monotonic_time(:millisecond) >= deadline -> false
      true ->
        Process.sleep(25)
        wait_gone(pid, deadline)
    end
  end

  @doc "The sweep run at runtime creation: dead hosts only, errors ignored."
  @spec sweep_quiet(String.t() | nil) :: :ok
  def sweep_quiet(state_dir \\ nil) do
    reap_stale(state_dir: state_dir)
    :ok
  rescue
    _ -> :ok
  end
end

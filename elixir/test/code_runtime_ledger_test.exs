defmodule Toolnexus.CodeRuntimeLedgerTest do
  use ExUnit.Case, async: false

  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.Ledger

  @moduletag :tmp_dir

  # a sleep reparented to init, like a child whose host died
  defp orphan_sleep(script \\ "sleep 300") do
    {out, 0} = System.cmd("sh", ["-c", script <> " >/dev/null 2>&1 & echo $!"])
    pid = out |> String.trim() |> String.to_integer()
    on_exit(fn -> Ledger.force_kill(pid) end)
    pid
  end

  defp dead_pid do
    {out, 0} = System.cmd("sh", ["-c", "echo $$"])
    pid = out |> String.trim() |> String.to_integer()
    Process.sleep(50)
    pid
  end

  defp seed(dir, e) do
    now = DateTime.utc_now() |> DateTime.truncate(:second) |> DateTime.to_iso8601()

    entry =
      Map.merge(
        %{
          "startedAt" => now,
          "lastSeenAt" => now,
          "procStart" => "",
          "hostPid" => 1,
          "hostStartedAt" => "",
          "runtime" => "node",
          "runtimeVersion" => "x",
          "sessionId" => "seed-#{e["pid"]}"
        },
        e
      )

    :ok = Ledger.write_entry(dir, entry)
  end

  defp ps(pid), do: elem(Ledger.proc_start_time(pid), 1)

  defp wait_dead(pid, ms) do
    cond do
      not Ledger.pid_alive?(pid) -> true
      ms <= 0 -> false
      true ->
        Process.sleep(20)
        wait_dead(pid, ms - 20)
    end
  end

  test "reap kills an orphan after its host died; dry run changes nothing", %{tmp_dir: dir} do
    pid = orphan_sleep()
    seed(dir, %{"pid" => pid, "procStart" => ps(pid), "hostPid" => dead_pid(), "hostStartedAt" => "2020-01-01T00:00:00Z"})

    assert [%{action: "would-kill", pid: ^pid}] = Ledger.reap_stale(state_dir: dir, dry_run: true, grace_ms: 300)
    assert Ledger.pid_alive?(pid)
    assert length(Ledger.list_procs(dir)) == 1

    assert [%{action: "killed", reason: "host is dead"}] = Ledger.reap_stale(state_dir: dir, grace_ms: 300)
    assert wait_dead(pid, 3000)
    assert Ledger.list_procs(dir) == []
  end

  test "reap escalates to SIGKILL for a child that ignores SIGTERM", %{tmp_dir: dir} do
    pid = orphan_sleep("(trap '' TERM; while :; do sleep 1; done)")
    seed(dir, %{"pid" => pid, "procStart" => ps(pid), "hostPid" => dead_pid()})
    Ledger.reap_stale(state_dir: dir, grace_ms: 400)
    assert wait_dead(pid, 3000)
  end

  test "pid reuse: a live process with a different start time is never killed", %{tmp_dir: dir} do
    pid = orphan_sleep()
    seed(dir, %{"pid" => pid, "procStart" => "2001-01-01T00:00:00Z", "hostPid" => dead_pid()})

    assert [%{action: "removed", pid_reused: true, reason: reason}] = Ledger.reap_stale(state_dir: dir, grace_ms: 200)
    assert reason =~ "nothing killed"
    Process.sleep(300)
    assert Ledger.pid_alive?(pid)
    assert Ledger.list_procs(dir) == []
  end

  test "never touches the current host or live fresh hosts; older_than reaps a silent live host", %{tmp_dir: dir} do
    mine = orphan_sleep()
    old = DateTime.utc_now() |> DateTime.add(-5 * 3600) |> DateTime.truncate(:second) |> DateTime.to_iso8601()

    seed(dir, %{
      "pid" => mine, "procStart" => ps(mine), "hostPid" => Ledger.host_pid(),
      "hostStartedAt" => Ledger.host_started_at(), "sessionId" => "mine", "lastSeenAt" => old
    })

    other = orphan_sleep()
    parent = System.pid() |> String.to_integer()
    # a live host that is not us: pid 1 (always alive, never ours)
    seed(dir, %{"pid" => other, "procStart" => ps(other), "hostPid" => 1, "hostStartedAt" => "", "sessionId" => "live-fresh"})

    assert Ledger.reap_stale(state_dir: dir, grace_ms: 200) == []
    assert Ledger.pid_alive?(mine) and Ledger.pid_alive?(other)
    assert Ledger.reap_stale(state_dir: dir, older_than_ms: 3_600_000, grace_ms: 200) == []

    three = DateTime.utc_now() |> DateTime.add(-3 * 3600) |> DateTime.truncate(:second) |> DateTime.to_iso8601()
    seed(dir, %{"pid" => other, "procStart" => ps(other), "hostPid" => 1, "hostStartedAt" => "", "sessionId" => "live-stale", "lastSeenAt" => three})

    assert [%{session_id: "live-stale", action: "killed", reason: r}] =
             Ledger.reap_stale(state_dir: dir, older_than_ms: 3_600_000, grace_ms: 200)

    assert r =~ "not seen for over"
    assert wait_dead(other, 3000)
    assert Ledger.pid_alive?(mine)
    assert is_integer(parent)

    # an unparsable lastSeenAt counts as stale
    seed(dir, %{"pid" => dead_pid(), "hostPid" => 1, "hostStartedAt" => "", "sessionId" => "garbled", "lastSeenAt" => "garbage"})
    assert [%{session_id: "garbled", action: "removed"}] = Ledger.reap_stale(state_dir: dir, older_than_ms: 1000)
  end

  test "a host pid that is alive but with another start time is a dead host", %{tmp_dir: dir} do
    pid = orphan_sleep()
    seed(dir, %{"pid" => pid, "procStart" => ps(pid), "hostPid" => Ledger.host_pid(), "hostStartedAt" => "1999-01-01T00:00:00Z"})
    assert [%{action: "killed"}] = Ledger.reap_stale(state_dir: dir, grace_ms: 200)
  end

  test "the quiet sweep at creation reaps dead hosts' children", %{tmp_dir: dir} do
    pid = orphan_sleep()
    seed(dir, %{"pid" => pid, "procStart" => ps(pid), "hostPid" => dead_pid()})
    assert :ok = Ledger.sweep_quiet(dir)
    assert wait_dead(pid, 3000)
  end

  test "list_procs skips unreadable entries; heartbeat only rewrites existing entries", %{tmp_dir: dir} do
    File.mkdir_p!(Ledger.procs_dir(dir))
    File.write!(Path.join(Ledger.procs_dir(dir), "bad.json"), "not json")
    File.write!(Path.join(Ledger.procs_dir(dir), "nopid.json"), ~s({"sessionId":"x"}))
    File.write!(Path.join(Ledger.procs_dir(dir), "ignored.txt"), "x")
    assert Ledger.list_procs(dir) == []
    assert {:error, :enoent} = Ledger.write_entry_if_present(dir, %{"sessionId" => "absent"})
    assert :ok = Ledger.remove_entry(dir, "absent")
    assert Ledger.entry_path(dir, "a/b c") |> Path.basename() == "a_b_c.json"
    assert Ledger.pid_alive?(-1) == false
    assert Ledger.proc_start_time(dead_pid()) == {:error, :no_such_process}
    assert Ledger.list_procs(Path.join(dir, "nowhere")) == []
  end

  test "heartbeat refreshes lastSeenAt while the session lives", %{tmp_dir: dir} do
    if System.find_executable("node") || System.find_executable("bun") do
      {:ok, rt} = CodeRuntime.new("auto", state_dir: dir, heartbeat_ms: 100)
      {:ok, _} = CodeRuntime.open(rt, [], id: "hb")
      [%{last_seen_at: before}] = Ledger.list_procs(dir)
      Process.sleep(1300)
      [%{last_seen_at: later}] = Ledger.list_procs(dir)
      assert later > before
      CodeRuntime.close(rt)
    end
  end

  test "a SIGKILLed Elixir host: its child exits on stdin EOF and the entry is reaped", %{tmp_dir: dir} do
    elixir = System.find_executable("elixir")

    if elixir && (System.find_executable("node") || System.find_executable("bun")) do
      pa = for p <- :code.get_path(), s = to_string(p), String.contains?(s, "_build"), do: ["-pa", s]

      script = """
      System.put_env("TOOLNEXUS_STATE_DIR", #{inspect(dir)})
      {:ok, rt} = Toolnexus.CodeRuntime.new("auto", state_dir: #{inspect(dir)})
      {:ok, _} = Toolnexus.CodeRuntime.open(rt, [], id: "fake-host-session")
      [p] = Toolnexus.CodeRuntime.list_procs(#{inspect(dir)})
      IO.puts("PIDS #{"#"}{p.pid} #{"#"}{System.pid()}")
      Process.sleep(:infinity)
      """

      port =
        Port.open({:spawn_executable, elixir}, [:binary, :exit_status, args: List.flatten(pa) ++ ["-e", script]])

      {child, host} = await_pids(port, "", 30_000)
      on_exit(fn -> Ledger.force_kill(child) end)

      System.cmd("kill", ["-KILL", Integer.to_string(host)])
      assert wait_dead(child, 5000), "child outlived its SIGKILLed host"

      assert [%{host_alive: false, child_alive: false, session_id: "fake-host-session"}] = Ledger.list_procs(dir)
      assert [%{action: "removed"}] = Ledger.reap_stale(state_dir: dir)
    end
  end

  defp await_pids(port, acc, ms) do
    receive do
      {^port, {:data, d}} ->
        acc = acc <> d

        case Regex.run(~r/PIDS (\d+) (\d+)/, acc) do
          [_, c, h] -> {String.to_integer(c), String.to_integer(h)}
          _ -> await_pids(port, acc, ms)
        end
    after
      ms -> flunk("the fake host printed no pids: #{inspect(acc)}")
    end
  end
end

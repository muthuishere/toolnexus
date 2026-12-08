defmodule Toolnexus.CodeRuntimeConformanceTest do
  @moduledoc """
  Replays conformance/code-runtime/cases/*.json against THIS port's host (Toolnexus.CodeRuntime.Session
  speaking protocol v1 to the embedded driver on node, and on bun when installed), the same way
  conformance/code-runtime/run.mjs does for the bare driver.
  """
  use ExUnit.Case, async: false

  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.{Driver, Ledger, Session}

  @dir Path.expand("../../conformance/code-runtime", __DIR__)
  @engines Enum.filter(["node", "bun"], &System.find_executable/1)
  @cases @dir |> Path.join("cases/*.json") |> Path.wildcard() |> Enum.sort()

  @moduletag timeout: 600_000

  test "the embedded driver is byte-identical to the canonical conformance driver" do
    canon = File.read!(Path.join(@dir, "driver.mjs"))
    assert Driver.source() == canon
    assert Driver.sha256() == :crypto.hash(:sha256, canon) |> Base.encode16(case: :lower)
    assert File.read!(Path.expand("../priv/code_runtime/driver.mjs", __DIR__)) == canon
  end

  test "ensure writes the driver by hash, atomically and idempotently", %{} do
    dir = Path.join(System.tmp_dir!(), "tn-driver-" <> Integer.to_string(System.unique_integer([:positive])))
    assert {:ok, path} = Driver.ensure(dir)
    assert Path.basename(path) == "driver-" <> Driver.sha256() <> ".mjs"
    assert File.read!(path) == Driver.source()
    assert {:ok, ^path} = Driver.ensure(dir)
    File.write!(path, "tampered")
    assert {:ok, ^path} = Driver.ensure(dir)
    assert File.read!(path) == Driver.source()
    assert {:error, _} = Driver.ensure("/dev/null/nope")
    File.rm_rf!(dir)
  end

  test "there are cases to replay" do
    assert length(@cases) == 42
  end

  for e <- @engines, file <- @cases do
    name = Path.basename(file, ".json")

    @tag engine: e
    @tag case_file: file
    test "#{e}: #{name}", %{engine: e, case_file: file} do
      kase = file |> File.read!() |> Jason.decode!()
      assert nil == play(e, kase), "case #{Path.basename(file)} (#{kase["name"]}) failed on #{e}"
    end
  end

  # ---- the player ------------------------------------------------------------

  defp play(engine, %{"kind" => "orphan"}), do: play_orphan(engine)

  defp play(engine, kase) do
    dir = Path.join(System.tmp_dir!(), "tn-conf-" <> Integer.to_string(System.unique_integer([:positive])))
    {:ok, rt} = CodeRuntime.new(engine, state_dir: dir, driver_path: System.get_env("TN_DRIVER"))
    {:ok, rec} = Agent.start_link(fn -> %{calls: [], logs: []} end)
    stubs = kase["stubs"] || %{}
    names = ((kase["ops"] || []) |> Enum.map(& &1["name"])) ++ Map.keys(stubs)

    ops =
      names
      |> Enum.uniq()
      |> Enum.map(fn n -> %{name: n, handler: stub(Map.get(stubs, n, %{"echo" => true}), rec)} end)

    on_log = fn _run, text -> Agent.update(rec, &%{&1 | logs: &1.logs ++ [text]}) end
    {:ok, s} = CodeRuntime.open(rt, ops, raw: true, on_log: on_log, id: "conf-" <> Path.basename(dir))

    try do
      if kase["setup"] != false do
        send_req(s, "create", reject_nil(%{"operations" => kase["ops"] || [], "limits" => kase["limits"]}), 4000)
        for sess <- kase["sessions"] || ["s1"], do: send_req(s, "session.open", %{"session" => sess}, 4000)
      end

      run_steps(s, rec, kase["steps"], %{}, 1)
    after
      CodeRuntime.close(rt)
      File.rm_rf(dir)
    end
  end

  defp reject_nil(m), do: m |> Enum.reject(fn {_, v} -> v == nil end) |> Map.new()

  defp stub(st, rec) do
    fn info, args ->
      Agent.update(rec, &%{&1 | calls: &1.calls ++ [info.raw]})
      if d = st["delay_ms"], do: Process.sleep(d)

      cond do
        Map.has_key?(st, "error") -> {:error, st["error"]}
        st["echo"] -> {:ok, args}
        Map.has_key?(st, "format") -> {:ok, Regex.replace(~r/\{(\w+)\}/, st["format"], fn _, k -> to_string(args[k]) end)}
        true -> {:ok, st["result"]}
      end
    end
  end

  defp send_req(s, method, params, ms), do: Session.raw_request(s, method, params, ms)

  defp run_steps(_s, _rec, [], _bg, _n), do: nil

  defp run_steps(s, rec, [st | rest], bg, n) do
    at = "step #{n}" <> if(st["label"], do: " (#{st["label"]})", else: "") <> ": "
    state = Agent.get(rec, & &1)

    result =
      cond do
        st["req"] -> step_req(s, st, bg, at)
        st["await"] -> step_await(st, bg, at)
        st["sleep_ms"] -> Process.sleep(st["sleep_ms"]) && {:ok, bg}
        st["expect_calls_include"] -> check_all(st["expect_calls_include"], at, fn c -> Enum.any?(state.calls, &(match(c, &1) == nil)) end, "no call matches", state.calls) |> ok(bg)
        st["expect_calls_exclude"] -> check_none(st["expect_calls_exclude"], at, state.calls) |> ok(bg)
        st["expect_calls"] -> prefix(at, match(st["expect_calls"], state.calls)) |> ok(bg)
        st["expect_logs"] -> prefix(at, match(st["expect_logs"], state.logs)) |> ok(bg)
        st["expect_logs_include"] -> check_all(st["expect_logs_include"], at, &(&1 in state.logs), "log missing", state.logs) |> ok(bg)
        st["expect_logs_exclude"] -> (Enum.find_value(st["expect_logs_exclude"], fn l -> if l in state.logs, do: at <> "unexpected log #{inspect(l)}" end)) |> ok(bg)
        st["stdin_close"] -> step_stdin(s, st, at) |> ok(bg)
        true -> {:error, at <> "unknown step #{inspect(Map.keys(st))}"}
      end

    case result do
      {:ok, bg} -> run_steps(s, rec, rest, bg, n + 1)
      {:error, msg} -> msg
    end
  end

  defp ok(nil, bg), do: {:ok, bg}
  defp ok(msg, _bg), do: {:error, msg}
  defp prefix(_at, nil), do: nil
  defp prefix(at, msg), do: at <> msg

  defp check_all(list, at, pred, what, seen) do
    Enum.find_value(list, fn c -> if not pred.(c), do: at <> "#{what} #{inspect(c)}; seen=#{inspect(seen)}" end)
  end

  defp check_none(list, at, calls) do
    Enum.find_value(list, fn c -> if Enum.any?(calls, &(match(c, &1) == nil)), do: at <> "unexpected call #{inspect(c)}" end)
  end

  defp step_req(s, st, bg, at) do
    %{"method" => m} = st["req"]
    p = st["req"]["params"]
    ms = st["timeout_ms"] || 4000

    cond do
      st["async"] ->
        task = Task.async(fn -> send_req(s, m, p, ms) end)
        {:ok, Map.put(bg, st["async"], task)}

      st["expect_no_reply"] ->
        case send_req(s, m, p, ms) do
          {:error, :no_reply} -> {:ok, bg}
          r -> {:error, at <> "expected no reply, got #{inspect(r)}"}
        end

      true ->
        case send_req(s, m, p, ms) do
          {:error, :no_reply} -> {:error, at <> "no reply within #{ms}ms"}
          {:ok, reply} -> check_reply(st["expect"], reply, at, bg)
        end
    end
  end

  defp step_await(st, bg, at) do
    case bg |> Map.fetch!(st["await"]) |> Task.await(30_000) do
      {:error, :no_reply} -> {:error, at <> "no reply"}
      {:ok, reply} -> check_reply(st["expect"], reply, at, bg)
    end
  end

  defp check_reply(expect, reply, at, bg) do
    case match(expect, reply) do
      nil -> {:ok, bg}
      e -> {:error, at <> e <> "  reply=" <> String.slice(inspect(reply), 0, 300)}
    end
  end

  defp step_stdin(s, st, at) do
    pid = Session.os_pid(s)
    Session.close_stdin(s)
    Process.sleep(st["exit_within_ms"] || 1500)
    if Ledger.pid_alive?(pid), do: at <> "driver still running after stdin closed"
  end

  # The driver is run by a host that is SIGKILLed; the driver must exit on its own. The host
  # here is node's orphan.mjs, as in run.mjs (the case is about the driver's stdin-EOF defence;
  # the Elixir host's own kill is covered in code_runtime_ledger_test).
  defp play_orphan(engine) do
    {:ok, driver} = Driver.ensure(Path.join(System.tmp_dir!(), "tn-orphan-" <> Integer.to_string(System.unique_integer([:positive])))) 
    node = System.find_executable("node")

    port =
      Port.open({:spawn_executable, node}, [:binary, :exit_status, args: [Path.join(@dir, "orphan.mjs"), engine, driver]])

    {pid, host_pid} =
      receive do
        {^port, {:data, d}} -> {String.to_integer(String.trim(d)), Port.info(port, :os_pid) |> elem(1)}
      after
        5000 -> raise "orphan host printed no pid"
      end

    Process.sleep(400)
    System.cmd("kill", ["-KILL", Integer.to_string(host_pid)])
    Process.sleep(1500)

    if Ledger.pid_alive?(pid) do
      Ledger.force_kill(pid)
      "driver child #{pid} survived its host being killed"
    end
  end

  # ---- matcher (run.mjs semantics) --------------------------------------------

  @undefined :__undefined__

  defp match(exp, act), do: match(exp, act, "$")

  defp match(%{"$any" => _}, act, path), do: if(act == @undefined, do: path <> ": expected a value")
  defp match(%{"$absent" => _}, act, path), do: if(act == @undefined, do: nil, else: path <> ": expected absent, got #{inspect(act)}")

  defp match(%{"$re" => re}, act, path) do
    if is_binary(act) and Regex.match?(Regex.compile!(re), act), do: nil, else: path <> ": #{inspect(act)} !~ /#{re}/"
  end

  defp match(%{"$type" => t}, act, path), do: if(js_typeof(act) == t, do: nil, else: path <> ": type #{js_typeof(act)} != #{t}")

  defp match(exp, act, path) when is_map(exp) do
    if is_map(act) do
      Enum.find_value(exp, fn {k, v} ->
        match(v, Map.get(act, k, @undefined), path <> "." <> k)
      end)
    else
      path <> ": expected object, got #{inspect(act)}"
    end
  end

  defp match(exp, act, path) when is_list(exp) do
    if is_list(act) and length(act) == length(exp) do
      exp |> Enum.zip(act) |> Enum.with_index() |> Enum.find_value(fn {{e, a}, i} -> match(e, a, "#{path}[#{i}]") end)
    else
      path <> ": expected array of #{length(exp)}, got #{inspect(act)}"
    end
  end

  defp match(exp, act, path), do: if(exp == act, do: nil, else: path <> ": expected #{inspect(exp)}, got #{inspect(act)}")

  defp js_typeof(@undefined), do: "undefined"
  defp js_typeof(v) when is_binary(v), do: "string"
  defp js_typeof(v) when is_number(v), do: "number"
  defp js_typeof(v) when is_boolean(v), do: "boolean"
  defp js_typeof(_), do: "object"
end

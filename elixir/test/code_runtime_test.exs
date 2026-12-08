defmodule Toolnexus.CodeRuntimeTest do
  use ExUnit.Case, async: false

  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.{Ledger, RuntimeUnavailableError, Session, SessionLostError}

  @engines Enum.filter(["node", "bun"], &System.find_executable/1)

  # ---- creation-time availability (no engine needed) -----------------------

  describe "creation-time availability" do
    test "missing, too old, broken, auto fallback, unknown" do
      missing = fn _ -> :error end
      assert {:error, %RuntimeUnavailableError{runtime: "bun", reason: "missing"} = e} = CodeRuntime.new("bun", look_path: missing)
      assert Exception.message(e) =~ "not found on PATH"

      found = fn n -> {:ok, "/x/" <> n} end

      assert {:error, %RuntimeUnavailableError{reason: "too-old", version: "16.20.0", min: "18.0.0"} = old} =
               CodeRuntime.new("node", look_path: found, exec: fn _, _ -> {:ok, "v16.20.0\n"} end)

      assert Exception.message(old) =~ "below the minimum"

      assert {:error, %RuntimeUnavailableError{reason: "broken"} = b} =
               CodeRuntime.new("node", look_path: found, exec: fn _, _ -> {:error, "segfault"} end)

      assert Exception.message(b) =~ "unusable"

      assert {:error, %RuntimeUnavailableError{reason: "broken"}} =
               CodeRuntime.new("node", look_path: found, exec: fn _, _ -> {:ok, "garbage"} end)

      bun_only = fn
        "bun" -> {:ok, "/x/bun"}
        _ -> :error
      end

      assert {:ok, rt} = CodeRuntime.new("auto", look_path: bun_only, exec: fn _, _ -> {:ok, "1.9.9\n"} end)
      assert {rt.name, rt.version} == {"bun", "1.9.9"}
      CodeRuntime.close(rt)

      assert {:error, %RuntimeUnavailableError{runtime: "auto"} = both} = CodeRuntime.new("auto", look_path: missing)
      assert Exception.message(both) =~ "node" and Exception.message(both) =~ "bun"
      assert {:error, %RuntimeUnavailableError{runtime: "auto"}} = CodeRuntime.new("", look_path: missing)
      assert {:error, %RuntimeUnavailableError{runtime: "auto"}} = CodeRuntime.new(nil, look_path: missing)

      assert {:error, %RuntimeUnavailableError{reason: "unknown"} = u} = CodeRuntime.new("deno")
      assert Exception.message(u) =~ "unknown runtime"
      assert_raise RuntimeUnavailableError, fn -> CodeRuntime.new!("bun", look_path: missing) end
      assert %CodeRuntime{} = rt2 = CodeRuntime.new!("node", look_path: found, exec: fn _, _ -> {:ok, "v22.1.0"} end)
      CodeRuntime.close(rt2)
    end

    test "the command override and the default look_path/exec" do
      assert {:error, %RuntimeUnavailableError{reason: "missing"}} = CodeRuntime.new("node", command: "/no/such/engine")
      broken = Path.join(System.tmp_dir!(), "tn-broken-engine-#{System.unique_integer([:positive])}")
      File.write!(broken, "#!/bin/sh\necho garbage\n")
      File.chmod!(broken, 0o755)
      on_exit(fn -> File.rm(broken) end)
      assert {:error, %RuntimeUnavailableError{reason: "broken"}} = CodeRuntime.new("node", command: broken)

      if @engines != [] do
        {:ok, rt} = CodeRuntime.new("auto")
        assert rt.version =~ ~r/^\d+\.\d+\.\d+$/
        CodeRuntime.close(rt)
      end
    end

    test "version parsing and constants" do
      assert CodeRuntime.parse_version("v26.7.0") == {26, 7, 0}
      assert CodeRuntime.parse_version("bun 1.2 (abc)") == {1, 2, 0}
      assert CodeRuntime.parse_version("garbage") == nil
      assert CodeRuntime.min_versions() == %{"node" => "18.0.0", "bun" => "1.3.14"}
      assert CodeRuntime.protocol_version() == 1
      assert CodeRuntime.names() == ["auto", "bun", "node"]

      assert CodeRuntime.diagnostic_to_string(%{line: 1, col: 7, message: "unknown operation raed", hint: "read"}) ==
               "1:7 unknown operation raed (did you mean read?)"

      assert CodeRuntime.diagnostic_to_string(%{line: 2, col: 1, message: "x", hint: nil}) == "2:1 x"
      assert CodeRuntime.driver_sha256() == Toolnexus.CodeRuntime.Driver.sha256()
    end

    test "the state dir resolves from the environment" do
      keep = for k <- ~w(TOOLNEXUS_STATE_DIR XDG_STATE_HOME), do: {k, System.get_env(k)}

      try do
        System.put_env("TOOLNEXUS_STATE_DIR", "/x/state")
        assert Ledger.state_dir() == "/x/state"
        assert Ledger.procs_dir() == "/x/state/procs"
        assert CodeRuntime.state_dir() == "/x/state"
        System.put_env("TOOLNEXUS_STATE_DIR", "")
        System.put_env("XDG_STATE_HOME", "/xdg")
        assert Ledger.state_dir() == "/xdg/toolnexus"
        System.delete_env("XDG_STATE_HOME")
        assert Ledger.state_dir() =~ "toolnexus"
      after
        for {k, v} <- keep, do: if(v, do: System.put_env(k, v), else: System.delete_env(k))
      end
    end
  end

  # ---- real engines --------------------------------------------------------

  defp ops(log) do
    rec = fn call -> Agent.update(log, &[call | &1]) end

    [
      %{name: "echo", handler: fn c, a -> rec.(c) && {:ok, a} end},
      %{name: "read", handler: fn c, a -> rec.(c) && "content:" <> to_string(a["path"]) end},
      %{
        name: "slow",
        handler: fn c, _ ->
          rec.(c)
          Process.sleep(1200)
          "late"
        end
      },
      %{
        name: "ask",
        waiting: true,
        handler: fn c, _ ->
          rec.(c)
          Process.sleep(700)
          "answer"
        end
      },
      %{name: "fail", handler: fn _c, _ -> {:error, "boom"} end},
      %{name: "crash", handler: fn _c, _ -> raise "kaboom" end},
      %{name: "throws", handler: fn _c, _ -> throw(:oops) end},
      %{name: "tuple_error", handler: fn _c, _ -> {:error, %{code: 1}} end},
      %{name: "bad", handler: fn _c, _ -> {:ok, self()} end},
      %{name: "nohandler"}
    ]
  end

  for e <- @engines do
    describe "#{e} session" do
      @describetag engine: e
      @describetag :tmp_dir

      setup %{tmp_dir: dir, engine: e} = ctx do
        cfg = [state_dir: dir, watchdog_grace_ms: 300, reply_timeout_ms: 2000] ++ (ctx[:cfg] || [])
        {:ok, rt} = CodeRuntime.new(e, cfg)
        {:ok, log} = Agent.start_link(fn -> [] end)
        on_exit(fn -> CodeRuntime.close(rt) end)
        {:ok, rt: rt, log: log, dir: dir}
      end

      test "ledger lifecycle, scope persistence, ops, attribution, check, vars, reset, close", %{rt: rt, log: log, dir: dir, engine: e} do
        {:ok, s} = CodeRuntime.open(rt, ops(log), id: "sess-1", limits: %{"max_events" => 1000})
        assert Session.id(s) == "sess-1"
        [p] = CodeRuntime.list_procs(dir)

        assert %{session_id: "sess-1", runtime: ^e, current: true, child_alive: true, host_alive: true} = p
        assert p.host_pid == Ledger.host_pid() and p.proc_start != "" and p.host_started_at != ""
        assert p.runtime_version == rt.version
        assert p.started_at =~ ~r/Z$/
        assert {:ok, _, _} = DateTime.from_iso8601(p.started_at)

        # the argv tag makes the child recognisable
        {out, _} = System.cmd("ps", ["-o", "command=", "-p", Integer.to_string(p.pid)])
        assert out =~ "--toolnexus-proc=sess-1"
        assert File.exists?(Path.join(dir, "driver-" <> Toolnexus.CodeRuntime.Driver.sha256() <> ".mjs"))

        assert {:ok, %{status: "done", value: [1, 2, 6]}} =
                 Session.run(s, "const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]")

        assert {:ok, %{value: "content:/x", events: ["hi"]}} =
                 Session.run(s, "const r = await ops.read({path:'/x'})\nprint('hi')\nr")

        [call | _] = Agent.get(log, & &1)
        assert %{session: "sess-1", name: "read", run: run, meta: nil} = call
        assert run != "" and call.raw["args"] == %{"path" => "/x"}

        assert {:ok, %{value: 23}} = Session.run(s, "a + b.x + f(10)")
        assert {:ok, %{value: "caught boom"}} = Session.run(s, "let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm")
        assert {:ok, %{value: v}} = Session.run(s, "let m = ''\ntry { await ops.crash({}) } catch (e) { m = e.message }\nm")
        assert v =~ "kaboom"
        assert {:ok, %{value: v}} = Session.run(s, "let m = ''\ntry { await ops.throws({}) } catch (e) { m = e.message }\nm")
        assert v =~ "panicked"
        assert {:ok, %{value: v}} = Session.run(s, "let m = ''\ntry { await ops.tuple_error({}) } catch (e) { m = e.message }\nm")
        assert v =~ "code"
        assert {:ok, %{value: v}} = Session.run(s, "let m = ''\ntry { await ops.bad({}) } catch (e) { m = e.message }\nm")
        assert v =~ "JSON"
        assert {:ok, %{value: v}} = Session.run(s, "let m = ''\ntry { await ops.nohandler({}) } catch (e) { m = e.message }\nm")
        assert v =~ "unavailable"

        assert {:ok, [%{line: 1, hint: "read"}]} = Session.check(s, "await ops.reaad({path:'x'})")
        assert {:ok, %{status: "check", diagnostics: [_]}} = Session.run(s, "await ops.reaad({})")
        assert {:ok, %{status: "error", error: err}} = Session.run(s, "throw new Error('nope')")
        assert err =~ "nope"

        assert {:ok, vars} = Session.vars(s)
        assert length(vars) >= 3 and Enum.any?(vars, &(&1["name"] == "a"))
        assert :ok = Session.reset(s)
        assert {:ok, %{value: v}} = Session.run(s, "typeof a")
        refute v == "number"

        pid = p.pid
        t0 = System.monotonic_time(:millisecond)
        assert :ok = Session.close(s)
        assert System.monotonic_time(:millisecond) - t0 < 3000
        assert CodeRuntime.list_procs(dir) == []
        refute Ledger.pid_alive?(pid)
        assert :ok = Session.close(s)
        assert {:error, :closed} = Session.run(s, "1")
      end

      test "detach, poll, cancel by handle, input and limits", %{rt: rt, log: log} do
        {:ok, s} = CodeRuntime.open(rt, ops(log))
        {:ok, _} = Session.run(s, "const keep = 41")

        {:ok, r} =
          Session.run(s, "print('start')\nconst v = await ops.slow({})\nprint('end')\nv", detach: true, detach_after_ms: 50)

        assert r.detached and r.handle != "" and r.status == "running"
        assert {:ok, %{done: false, status: "running", events: ["start"]}} = Session.poll(s, r.handle)
        assert {:ok, %{done: true, status: "done", value: "late", events: ["end"]}} = Session.poll(s, r.handle, 4000)

        assert {:ok, %{detached: false, value: 2}} = Session.run(s, "1+1", detach: true, detach_after_ms: 1000)

        {:ok, r} = Session.run(s, "try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')", detach: true)
        Process.sleep(150)
        assert {:ok, true} = Session.cancel(s, r.handle)
        assert {:ok, %{status: "cancelled", done: true, events: evs}} = Session.poll(s, r.handle, 1000)
        refute "caught" in evs or "after" in evs
        assert {:ok, %{value: 42}} = Session.run(s, "keep + 1")
        assert {:error, msg} = Session.poll(s, "nope")
        assert msg =~ "poll nope"

        assert {:ok, %{value: 9}} = Session.run(s, "input.n * 3", input: %{"n" => 3})
        assert {:ok, %{status: "limit", limit: lim}} = Session.run(s, "for (let i=0;i<5;i++) await ops.echo({}); 1", limits: %{"max_calls" => 2})
        assert lim != nil
      end

      test "a caller that dies cancels its run, never the session", %{rt: rt, log: log} do
        {:ok, s} = CodeRuntime.open(rt, ops(log))
        {:ok, _} = Session.run(s, "const keep = 1")
        parent = self()

        pid =
          spawn(fn ->
            send(parent, {:done, Session.run(s, "await ops.slow({})\n'unreachable'")})
          end)

        Process.sleep(250)
        t0 = System.monotonic_time(:millisecond)
        Process.exit(pid, :kill)
        refute_receive {:done, _}, 100
        assert {:ok, %{value: 1}} = Session.run(s, "keep")
        assert System.monotonic_time(:millisecond) - t0 < 2500
      end

      test "timeout keeps the session, a waiting op pauses the clock", %{rt: rt, log: log} do
        {:ok, s} = CodeRuntime.open(rt, ops(log))
        {:ok, _} = Session.run(s, "const keep = 5")
        assert {:ok, %{status: "done", value: "answer"}} = Session.run(s, "await ops.ask({})", timeout_ms: 300)
        assert {:ok, %{status: "timeout"}} = Session.run(s, "await ops.slow({})", timeout_ms: 300)
        assert {:ok, %{value: 5}} = Session.run(s, "keep")
      end

      test "the host watchdog kills a synchronous infinite loop and the session stays lost", %{rt: rt, log: log, dir: dir} do
        {:ok, s} = CodeRuntime.open(rt, ops(log))
        [%{pid: pid}] = CodeRuntime.list_procs(dir)
        t0 = System.monotonic_time(:millisecond)
        assert {:error, %SessionLostError{timeout: true} = lost} = Session.run(s, "while(true){}", timeout_ms: 300)
        assert System.monotonic_time(:millisecond) - t0 < 6000
        assert Exception.message(lost) =~ "lost"
        Process.sleep(300)
        refute Ledger.pid_alive?(pid)
        assert CodeRuntime.list_procs(dir) == []
        assert {:error, %SessionLostError{}} = Session.run(s, "1")
        assert {:error, %SessionLostError{}} = Session.check(s, "1")
        assert {:error, %SessionLostError{}} = Session.raw_request(s, "version", nil)
        Session.close(s)
        {:ok, s2} = CodeRuntime.open(rt, [])
        assert {:ok, %{value: 4}} = Session.run(s2, "2+2")
      end

      test "the watchdog pauses while a waiting call is outstanding", %{rt: rt, log: log} do
        {:ok, s} = CodeRuntime.open(rt, ops(log))
        assert {:ok, %{value: "answer"}} = Session.run(s, "await ops.ask({})", timeout_ms: 200)
      end

      test "set_operations teaches new names and keeps the scope", %{rt: rt} do
        {:ok, s} = CodeRuntime.open(rt, [])
        {:ok, _} = Session.run(s, "const n = 7")
        assert :ok = Session.set_operations(s, [%{name: "now", handler: fn _, _ -> 3 end}])
        assert {:ok, %{value: 10}} = Session.run(s, "n + await ops.now({})")
      end

      test "an op result is passed through; an owner's death closes the session", %{rt: rt, dir: dir} do
        owner = spawn(fn -> Process.sleep(:infinity) end)
        {:ok, s} = CodeRuntime.open(rt, [], owner: owner, id: "owned")
        assert [%{session_id: "owned", pid: pid}] = CodeRuntime.list_procs(dir)
        mon = Process.monitor(s)
        Process.exit(owner, :kill)
        assert_receive {:DOWN, ^mon, :process, _, _}, 5000
        Process.sleep(200)
        refute Ledger.pid_alive?(pid)
      end

      test "runtime close closes every session", %{rt: rt, dir: dir} do
        {:ok, _} = CodeRuntime.open(rt, [])
        {:ok, _} = CodeRuntime.open(rt, [])
        assert length(CodeRuntime.list_procs(dir)) == 2
        assert :ok = CodeRuntime.close(rt)
        assert CodeRuntime.list_procs(dir) == []
        assert :ok = CodeRuntime.close(rt)
      end
    end
  end

  test "open fails with a typed reason when the driver cannot run" do
    if @engines != [] do
      {:ok, rt} = CodeRuntime.new(hd(@engines), state_dir: System.tmp_dir!(), driver_path: "/no/such/driver.mjs")
      assert {:error, reason} = CodeRuntime.open(rt, [])
      assert is_binary(reason) or is_tuple(reason)
      CodeRuntime.close(rt)
    end
  end
end

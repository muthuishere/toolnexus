defmodule Toolnexus.CodeRuntimeFakeEngineTest do
  use ExUnit.Case, async: false
  import Toolnexus.TestHarnessHelpers

  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.{RuntimeUnavailableError, Session}
  alias Toolnexus.Harness.CodeMode

  # A shell script posing as node: --version prints a good version, otherwise it plays "body".
  defp fake(body, version \\ "v20.1.0") do
    dir = tmp_state("fake")
    path = Path.join(dir, "fakenode")
    File.write!(path, "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo #{version}; exit 0; fi\n" <> body <> "\n")
    File.chmod!(path, 0o755)
    {path, dir}
  end

  defp open(body) do
    {path, dir} = fake(body)
    {:ok, rt} = CodeRuntime.new("node", state_dir: dir, command: path)
    result = CodeRuntime.open(rt, [], id: "fake-sess")
    {rt, result}
  end

  test "version probing: a failing, a non-executable and a garbage binary are named, not crashed on" do
    dir = tmp_state("bad")
    failing = Path.join(dir, "failing")
    File.write!(failing, "#!/bin/sh\nexit 3\n")
    File.chmod!(failing, 0o755)
    assert {:error, %RuntimeUnavailableError{reason: "broken", detail: d}} = CodeRuntime.new("node", state_dir: dir, command: failing)
    assert d =~ "exit status 3"

    plain = Path.join(dir, "plain")
    File.write!(plain, "not executable")
    assert {:error, %RuntimeUnavailableError{reason: "broken"}} = CodeRuntime.new("node", state_dir: dir, command: plain)

    {garbage, gdir} = fake("exit 0", "banana")
    assert {:error, %RuntimeUnavailableError{reason: "broken"}} = CodeRuntime.new("node", state_dir: gdir, command: garbage)
  end

  test "handshake: an engine that exits at once is reported with its status" do
    {rt, result} = open("exit 4")
    assert {:error, msg} = result
    assert msg =~ "exited during handshake" or msg =~ "coderuntime"
    CodeRuntime.close(rt)
  end

  test "handshake: an engine speaking another protocol, an error reply and garbage are all refused" do
    {rt, r1} = open(~S(read l; echo '{"id":1,"ok":true,"result":{"protocol":2}}'; sleep 5))
    assert {:error, m1} = r1
    assert m1 =~ "protocol"
    CodeRuntime.close(rt)

    {rt2, r2} = open(~S(read l; echo '{"id":1,"ok":true,"result":{"protocol":1}}'; read l; echo '{"id":2,"ok":false,"error":"nope"}'; sleep 5))
    assert {:error, m2} = r2
    assert m2 =~ "handshake"
    CodeRuntime.close(rt2)

    {rt3, r3} = open(~S(read l; echo 'not json at all'; echo '{"id":1,"ok":false,"error":"x"}'; sleep 5))
    assert {:error, m3} = r3
    assert is_binary(m3)
    CodeRuntime.close(rt3)
  end

  test "a runtime whose engine cannot start fails at open, never raises" do
    {path, dir} = fake("exit 0")
    {:ok, rt} = CodeRuntime.new("node", state_dir: dir, command: path)
    File.rm!(path)
    assert {:error, _} = CodeRuntime.open(rt, [], id: "gone")
    CodeRuntime.close(rt)
  end

  test "a creation failure surfaces from CodeMode.new with a missing runtime command" do
    assert {:error, %RuntimeUnavailableError{reason: "missing"}} =
             CodeMode.new(runtime: "node", runtime_config: [command: "/no/such/engine"], acknowledge_trusted: true, state_dir: tmp_state("m"))
  end

  test "calls on a closed session answer closed" do
    if System.find_executable("node") do
      {:ok, rt} = CodeRuntime.new("node", state_dir: tmp_state("closed"))
      {:ok, s} = CodeRuntime.open(rt, [], id: "c1")
      assert Session.close(s) == :ok
      assert Session.close(s) == :ok
      assert {:error, _} = Session.raw_request(s, "version", nil)
      CodeRuntime.close(rt)
    end
  end

  test "a live session ignores stray messages and unknown run ids" do
    if System.find_executable("node") do
      {:ok, rt} = CodeRuntime.new("node", state_dir: tmp_state("stray"))
      {:ok, s} = CodeRuntime.open(rt, [], id: "stray")
      send(s, :stray)
      send(s, {:cancel_deadline, "no-such-run"})
      send(s, {:req_timeout, 99_999, :run, "run", 1})
      send(s, {:DOWN, make_ref(), :process, self(), :normal})
      assert GenServer.call(s, {:kill_handlers, "no-such-run"}) == :ok
      assert {:ok, %{"ok" => true}} = Session.raw_request(s, "version", nil)
      CodeRuntime.close(rt)
    end
  end

  test "delegates, diagnostics without a hint, and a missing shell" do
    dir = tmp_state("deleg")
    assert CodeRuntime.state_dir() |> is_binary()
    assert CodeRuntime.list_procs(dir) == []
    assert CodeRuntime.reap_stale(state_dir: dir, dry_run: true) == []
    assert CodeRuntime.diagnostic_to_string(%{line: 3, col: 4, message: "m"}) == "3:4 m"
    assert Toolnexus.Harness.chain_hooks([%{before_llm: nil}, %{before_llm: :x}]) == nil
    assert Toolnexus.Harness.Shell.run(["no-such-shell-xyz", "-c"], "echo", nil, 1000) =~ "executable file not found"
  end

  test "changing the toolkit between runs swaps the operations but keeps the scope" do
    if System.find_executable("node") do
      h = CodeMode.new!(acknowledge_trusted: true, state_dir: tmp_state("swap"))
      {gen, reqs} =
        scripted([
          fn _ -> call("a", "REPL", %{"code" => "const kept = 5
await ops.one({})"}) end,
          fn _ -> text("ok") end
        ])

      c = client(gen, harness: h)
      Toolnexus.Client.run(c, "go", toolkit([tool("one", fn _, _ -> "1" end)]))
      assert reqs.() |> List.last() |> tool_outputs() == ["1"]

      {gen2, reqs2} = scripted([fn _ -> call("b", "REPL", %{"code" => "kept + Number(await ops.two({}))"}) end])
      c2 = Toolnexus.Client.with_harness(client(gen2), h)
      Toolnexus.Client.run(c2, "go", toolkit([tool("two", fn _, _ -> "2" end)]))
      assert reqs2.() |> List.last() |> tool_outputs() == ["7"]
      Toolnexus.Harness.close_all([h])
    end
  end

  test "an engine killed under a detached script: Poll reports the lost session, the next REPL starts fresh" do
    if System.find_executable("node") do
      dir = tmp_state("lost")
      h = CodeMode.new!(acknowledge_trusted: true, state_dir: dir)
      tk = CodeMode.tools(h, %Toolnexus.Toolkit{})
      ctx = %Toolnexus.Context{call_id: "l"}
      det = Toolnexus.Toolkit.execute(tk, "REPL", %{"code" => "await new Promise(r => setTimeout(r, 30000))", "detach" => true}, ctx)
      assert det.output =~ "detached"
      [%{pid: pid}] = CodeRuntime.list_procs(dir)
      System.cmd("kill", ["-KILL", Integer.to_string(pid)])
      Process.sleep(500)
      lost = Toolnexus.Toolkit.execute(tk, "Poll", %{})
      assert lost.is_error and lost.output =~ "the session state was lost"
      again = Toolnexus.Toolkit.execute(tk, "REPL", %{"code" => "21 * 2"}, ctx)
      assert again.output == "42"
      Toolnexus.Harness.close_all([h])
    end
  end

  test "an engine killed under a running REPL call returns an error, not a hang" do
    if System.find_executable("node") do
      dir = tmp_state("lost2")
      h = CodeMode.new!(acknowledge_trusted: true, state_dir: dir)
      tk = CodeMode.tools(h, %Toolnexus.Toolkit{})
      ctx = %Toolnexus.Context{call_id: "l"}
      task = Task.async(fn -> Toolnexus.Toolkit.execute(tk, "REPL", %{"code" => "await new Promise(r => setTimeout(r, 30000))"}, ctx) end)
      Process.sleep(1000)
      [%{pid: pid}] = CodeRuntime.list_procs(dir)
      System.cmd("kill", ["-KILL", Integer.to_string(pid)])
      res = Task.await(task, 10_000)
      assert res.is_error and res.output =~ "engine process exited"
      Toolnexus.Harness.close_all([h])
    end
  end

  test "Poll for a handle with no live session just forgets it; ops with no toolkit explain themselves" do
    if System.find_executable("node") do
      h = CodeMode.new!(acknowledge_trusted: true, state_dir: tmp_state("p"), tools: toolkit([tool("add", fn _, _ -> "3" end)]))
      tk = CodeMode.tools(h, %Toolnexus.Toolkit{})
      out = Toolnexus.Toolkit.execute(tk, "Poll", %{"handle" => "77"})
      assert out.output == "(no pending events)"

      res = Toolnexus.Toolkit.execute(tk, "REPL", %{"code" => "await ops.add({})"}, %Toolnexus.Context{call_id: "k"})
      assert res.output == "3"
      Toolnexus.Harness.close_all([h])
    end
  end
end

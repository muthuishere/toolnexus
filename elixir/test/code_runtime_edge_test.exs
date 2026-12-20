defmodule Toolnexus.CodeRuntimeEdgeTest do
  # Hermetic edge cases for the code runtime and the code-mode harness: a shell script plays the
  # engine, so no node or bun is needed.
  use ExUnit.Case, async: false
  import Toolnexus.TestHarnessHelpers

  alias Toolnexus.{CodeRuntime, Toolkit}
  alias Toolnexus.CodeRuntime.{Driver, Ledger, Session}
  alias Toolnexus.Harness.{CodeMode, Freehand}

  @handshake ~S"""
  read l; echo '{"id":1,"ok":true,"result":{"protocol":1}}'
  read l; echo '{"id":2,"ok":true,"result":{}}'
  read l; echo '{"id":3,"ok":true,"result":{}}'
  """

  # arms: case arms over the request line `$l` (request id in `$id`); anything unmatched answers an error
  defp engine(arms, pre \\ "") do
    @handshake <>
      pre <>
      "while read l; do id=$(echo \"$l\" | sed 's/^{\"id\":\\([0-9]*\\).*/\\1/'); case \"$l\" in\n" <>
      arms <>
      "\n*) echo \"{\\\"id\\\":$id,\\\"ok\\\":false,\\\"error\\\":\\\"nope\\\"}\";;\nesac; done"
  end

  defp fake(body) do
    dir = tmp_state("edge")
    path = Path.join(dir, "fakenode")
    File.write!(path, "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo v20.1.0; exit 0; fi\n" <> body <> "\n")
    File.chmod!(path, 0o755)
    {path, dir}
  end

  defp runtime(body, cfg \\ []) do
    {path, dir} = fake(body)
    {:ok, rt} = CodeRuntime.new("node", [state_dir: dir, command: path] ++ cfg)
    {rt, dir}
  end

  defp open(body, cfg \\ [], id \\ nil) do
    {rt, dir} = runtime(body, cfg)
    {:ok, s} = CodeRuntime.open(rt, [], if(id, do: [id: id], else: []))
    {rt, s, dir}
  end

  @run_ok ~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"result\":\"fine\"}";;|

  test "a failing reply to session requests surfaces as an error string" do
    {rt, s, _} = open(engine(""))
    assert {:error, "coderuntime: session.vars" <> _} = Session.vars(s)
    assert {:error, "coderuntime: create:" <> _} = Session.set_operations(s, [])
    CodeRuntime.close(rt)
  end

  test "handshake: an error-less failure, an unrelated line and a stray map are tolerated or named" do
    {rt, r} =
      (
        {rt, _} = runtime("read l; echo '{\"id\":1,\"ok\":true,\"result\":{\"protocol\":1}}'; read l; echo '{\"id\":2,\"ok\":false}'; sleep 3")
        {rt, CodeRuntime.open(rt, [], id: "nohs")}
      )

    assert {:error, m} = r
    assert m =~ "handshake failed"
    CodeRuntime.close(rt)

    {rt2, _} =
      runtime("read l; echo '{\"foo\":1}'; sleep 0.2; echo '{\"id\":1,\"ok\":true,\"result\":{\"protocol\":1}}'; read l; echo '{\"id\":2,\"ok\":true,\"result\":{}}'; read l; echo '{\"id\":3,\"ok\":true,\"result\":{}}'; sleep 3")

    assert {:ok, s} = CodeRuntime.open(rt2, [], id: "stray-line")
    assert is_pid(s)
    CodeRuntime.close(rt2)
  end

  test "stray replies and unrecognised maps from the engine are ignored" do
    {rt, s, _} = open(engine(~S|*'"method":"version"'*) echo '{"id":999,"ok":true}'; echo '{"zzz":1}'; echo "{\"id\":$id,\"ok\":true,\"result\":{}}";;|))
    assert {:ok, %{"ok" => true}} = Session.raw_request(s, "version", nil)
    CodeRuntime.close(rt)
  end

  test "the driver cannot be written: open fails by name, the engine is never started" do
    {path, dir} = fake("exit 0")
    {:ok, rt} = CodeRuntime.new("node", state_dir: dir, command: path)
    File.rm_rf!(dir)
    File.write!(dir, "a file where the state dir should be")
    assert {:error, m} = CodeRuntime.open(rt, [], id: "nodriver")
    assert m =~ "driver"
    CodeRuntime.close(rt)
    File.rm(dir)
  end

  test "Driver.ensure fails cleanly in an unwritable directory" do
    dir = tmp_state("ro")
    File.chmod!(dir, 0o555)
    assert {:error, _} = Driver.ensure(dir)
    File.chmod!(dir, 0o755)
  end

  test "a ledger entry that cannot be written fails the open" do
    {path, dir} = fake(engine(""))
    {:ok, rt} = CodeRuntime.new("node", state_dir: dir, command: path)
    procs = Path.dirname(Ledger.entry_path(dir, "x"))
    File.mkdir_p!(procs)
    File.chmod!(procs, 0o555)
    assert {:error, m} = CodeRuntime.open(rt, [], id: "noledger")
    assert m =~ "ledger"
    File.chmod!(procs, 0o755)
    CodeRuntime.close(rt)
    assert {:error, _} = Ledger.write_entry(Path.join(dir, "driver-file-not-a-dir"), %{"sessionId" => "a"}) |> then(fn _ -> Ledger.write_entry(path, %{"sessionId" => "a"}) end)
  end

  test "the heartbeat stops quietly once its ledger entry is gone" do
    {rt, s, dir} = open(engine(""), [heartbeat_ms: 30], "hb")
    File.rm!(Ledger.entry_path(dir, "hb"))
    Process.sleep(150)
    assert Process.alive?(s)
    CodeRuntime.close(rt)
  end

  test "sweep_quiet swallows a bad state dir" do
    assert Ledger.sweep_quiet(123) == :ok
  end

  test "state_dir resolves from TOOLNEXUS_STATE_DIR, then XDG_STATE_HOME, then the home directory" do
    keys = ["TOOLNEXUS_STATE_DIR", "XDG_STATE_HOME"]
    saved = for k <- keys, do: {k, System.get_env(k)}

    try do
      System.put_env("TOOLNEXUS_STATE_DIR", "/x/explicit")
      assert Ledger.state_dir() == "/x/explicit"
      System.delete_env("TOOLNEXUS_STATE_DIR")
      System.put_env("XDG_STATE_HOME", "/x/xdg")
      assert Ledger.state_dir() == "/x/xdg/toolnexus"
      System.delete_env("XDG_STATE_HOME")
      assert Ledger.state_dir() =~ "toolnexus"
    after
      for {k, v} <- saved, do: if(v, do: System.put_env(k, v), else: System.delete_env(k))
    end
  end

  test "lost-session cleanup answers every parked waiter" do
    {rt, s, _} = open(engine(~S|*'"method":"session.vars"'*) exit 0;;
*'"method":"poll"'*) exit 0;;
*'"method":"run"'*) :;;|))

    assert {:error, _} = Session.vars(s)
    assert {:error, _} = Session.set_operations(s, [])
    CodeRuntime.close(rt)

    {rt2, s2, _} = open(engine(~S|*'"method":"poll"'*) exit 0;;|))
    assert {:error, _} = Session.poll(s2, "1", 0)
    CodeRuntime.close(rt2)
  end

  test "a poll the engine refuses is reported" do
    {rt, s, _} = open(engine(""))
    assert {:error, "coderuntime: poll 7" <> _} = Session.poll(s, "7", 0)
    CodeRuntime.close(rt)
  end

  test "a poll for a script the host no longer tracks is still answered" do
    {rt, s, _} = open(engine(~S|*'"method":"poll"'*) echo "{\"id\":$id,\"ok\":true,\"result\":{\"done\":true,\"status\":\"done\"}}";;|))
    assert {:ok, %{done: true}} = Session.poll(s, "9", 0)
    CodeRuntime.close(rt)
  end

  test "a log hook that raises never hurts the session; closing stdin twice is quiet" do
    {path, dir} = fake(engine(~S|*'"method":"ping"'*) echo '{"log":"hi","run":"1"}'; echo "{\"id\":$id,\"ok\":true}";;|))
    {:ok, rt} = CodeRuntime.new("node", state_dir: dir, command: path)
    {:ok, s} = CodeRuntime.open(rt, [], id: "logs", on_log: fn _, _ -> raise "boom" end)
    assert {:ok, %{"ok" => true}} = Session.raw_request(s, "ping", nil)
    assert Process.alive?(s)
    assert Session.close_stdin(s) == :ok
    assert Session.close_stdin(s) == :ok
    CodeRuntime.close(rt)
  end

  test "an engine that ignores a cancel is declared wedged after the cancel deadline" do
    {rt, s, _} = open(engine(~S|*'"method":"run"'*) :;;|), watchdog_grace_ms: 100_000)
    task = Task.async(fn -> Session.run(s, "while(1);", []) end)
    Process.sleep(150)
    Task.shutdown(task, :brutal_kill)
    Process.sleep(3400)
    assert {:error, %{__struct__: Toolnexus.CodeRuntime.SessionLostError}} = Session.vars(s)
    CodeRuntime.close(rt)
  end

  describe "watchdog" do
    defp watch(poll_reply) do
      arms = ~S|*'"method":"poll"'*) echo "{\"id\":$id,| <> poll_reply <> ~S|}";;
*'"method":"run"'*) :;;|
      {rt, s, _} = open(engine(arms), watchdog_grace_ms: 1)
      task = Task.async(fn -> Session.run(s, "while(1);", timeout_ms: 40) end)
      Process.sleep(400)
      assert Process.alive?(s)
      CodeRuntime.close(rt)
      Task.shutdown(task, :brutal_kill)
    end

    test "a probe answered done stops watching" do
      watch(~S|\"ok\":true,\"result\":{\"done\":true}|)
    end

    test "a probe answered running keeps the engine's own timer authoritative" do
      watch(~S|\"ok\":true,\"result\":{\"status\":\"running\"}|)
    end

    test "a probe answered with an error or a non-map stops or restarts the watch" do
      watch(~S|\"ok\":false,\"error\":\"x\"|)
      watch(~S|\"ok\":true,\"result\":5|)
    end

    test "a probe that cannot be written leaves the session to the lost-handling" do
      {rt, s, _} = open(engine(~S|*'"method":"run"'*) :;;|), watchdog_grace_ms: 1)
      task = Task.async(fn -> Session.run(s, "while(1);", timeout_ms: 40) end)
      Process.sleep(10)
      Session.close_stdin(s)
      Process.sleep(300)
      assert {:error, _} = Session.run(s, "1", [])
      CodeRuntime.close(rt)
      Task.shutdown(task, :brutal_kill)
    end
  end

  describe "code mode over a scripted engine" do
    defp mode(arms, cfg \\ [], opts \\ []) do
      {path, dir} = fake(engine(arms))

      h =
        CodeMode.new!(
          [runtime: "node", runtime_config: [command: path] ++ cfg, acknowledge_trusted: true, state_dir: dir] ++ opts
        )

      {h, CodeMode.tools(h, %Toolkit{}), dir}
    end

    defp repl(tk, code, extra \\ %{}),
      do: Toolkit.execute(tk, "REPL", Map.merge(%{"code" => code}, extra), %Toolnexus.Context{call_id: "c"})

    test "an operation called after the toolkit is gone says so" do
      log = Path.join(tmp_state("log"), "calls.txt")

      arms =
        ~S|*'"method":"run"'*) echo '{"call":{"id":7,"run":"1","name":"add","args":{}}}'; read r; echo "$r" > | <>
          log <> ~S|; echo "{\"id\":$id,\"ok\":true,\"result\":\"fine\"}";;|

      {h, tk, _} = mode(arms, [], tools: toolkit([tool("add", fn _, _ -> "3" end)]))
      Agent.update(h.st, &%{&1 | base: nil})
      assert repl(tk, "await ops.add({})").output == "fine"
      assert File.read!(log) =~ "no toolkit"
      CodeMode.close(h)
    end

    test "a session that cannot open is an error result" do
      {path, dir} = fake("read l; echo garbage; exit 1")
      h = CodeMode.new!(runtime: "node", runtime_config: [command: path], acknowledge_trusted: true, state_dir: dir)
      tk = CodeMode.tools(h, %Toolkit{})
      res = repl(tk, "1")
      assert res.is_error and res.output =~ "error:"
      CodeMode.close(h)
    end

    test "a run on a session whose pipe is gone is an error result" do
      {h, tk, _} = mode(~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"result\":\"fine\"}";;|)
      assert repl(tk, "1").output == "fine"
      sess = Agent.get(h.st, & &1.sess)
      Session.close_stdin(sess)
      res = repl(tk, "2")
      assert res.is_error and res.output =~ "error:"
      CodeMode.close(h)
    end

    test "changing operations on a session that refuses them is an error result" do
      {h, tk, _} = mode(@run_ok, [], tools: toolkit([tool("a", fn _, _ -> "1" end)]))
      assert repl(tk, "1").output == "fine"
      Agent.update(h.st, fn s -> %{s | tools: Map.put(s.tools, "b", tool("b", fn _, _ -> "2" end))} end)
      res = repl(tk, "1")
      assert res.is_error and res.output =~ "error:"
      CodeMode.close(h)
    end

    test "Poll with wait keeps polling a running script until it is done, then keeps its events" do
      arms = ~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"detached\":true}";;
*'"method":"poll"'*)
  n=$((n+1))
  if [ $n -lt 2 ]; then echo "{\"id\":$id,\"ok\":true,\"result\":{\"status\":\"running\",\"events\":[\"tick\"]}}"
  else echo "{\"id\":$id,\"ok\":true,\"result\":{\"status\":\"done\",\"done\":true,\"value\":\"fin\"}}"; fi;;|
      {h, tk, _} = mode(arms)
      assert repl(tk, "work()", %{"detach" => true}).output =~ "detached"
      res = Toolkit.execute(tk, "Poll", %{})
      assert res.output =~ "fin"
      CodeMode.close(h)
    end

    test "Poll that sees a script run on reports its events; a refused poll is reported per script" do
      arms = ~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"detached\":true}";;
*'"method":"poll"'*) echo "{\"id\":$id,\"ok\":true,\"result\":{\"status\":\"running\",\"events\":[\"tick\"]}}";;|
      {h, tk, _} = mode(arms)
      repl(tk, "work()", %{"detach" => true})
      res = Toolkit.execute(tk, "Poll", %{"wait" => false})
      assert res.output =~ "(running): tick"
      CodeMode.close(h)

      {h2, tk2, _} = mode(~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"detached\":true}";;|)
      repl(tk2, "work()", %{"detach" => true})
      res2 = Toolkit.execute(tk2, "Poll", %{"wait" => false})
      assert res2.output =~ "error:"
      CodeMode.close(h2)
    end

    test "operation lists tolerate tools without a description" do
      bare = %Toolnexus.Tool{name: "bare", description: nil, input_schema: %{}, source: "custom", execute: fn _, _ -> %Toolnexus.ToolResult{output: "x"} end}
      blank = %{bare | name: "blank", description: ""}
      {h, _tk, _} = mode(@run_ok, [], tools: toolkit([bare, blank]), runtime_config_unused: true)
      p = CodeMode.prompt(h, nil)
      assert p =~ "Operations"
      CodeMode.close(h)
    end

    test "a run on a session that was closed underneath the harness is an error result" do
      {h, tk, _} = mode(@run_ok)
      assert repl(tk, "1").output == "fine"
      Session.close(Agent.get(h.st, & &1.sess))
      res = repl(tk, "2")
      assert res.is_error and res.output =~ "error:"
      CodeMode.close(h)
    end

    test "Poll with wait reports a poll that is refused on the second round" do
      arms = ~S|*'"method":"run"'*) echo "{\"id\":$id,\"ok\":true,\"detached\":true}";;
*'"method":"poll"'*)
  n=$((n+1))
  if [ $n -lt 2 ]; then echo "{\"id\":$id,\"ok\":true,\"result\":{\"status\":\"running\"}}"
  else echo "{\"id\":$id,\"ok\":false,\"error\":\"gone\"}"; fi;;|
      {h, tk, _} = mode(arms)
      repl(tk, "work()", %{"detach" => true})
      assert Toolkit.execute(tk, "Poll", %{}).output =~ "error:"
      CodeMode.close(h)
    end

    test "closing a harness whose state is already gone is quiet" do
      {h, _tk, _} = mode(@run_ok)
      Agent.stop(h.st)
      assert CodeMode.close(h) == :ok
    end
  end

  test "small public helpers" do
    assert Toolnexus.ToolScheduling.schedule([], fn _ -> true end, 2, & &1) == []
    assert_raise RuntimeError, fn -> Toolnexus.Client.TurnGuard.run("t1", nil, "openai", fn -> raise "interrupted before any checkpoint" end) end
    assert Toolnexus.Classifier.Decisions.max_questions() == 400
    assert "user_id" in Toolnexus.ProviderError.account_keys()
    assert is_binary(Toolnexus.ProviderError.redacted())
    assert Toolnexus.ToolScheduling.default_max_tool_concurrency() == 10
    assert Toolnexus.Client.TurnGuard.tool_done(nil, "id", %{}) == :ok
    assert Toolnexus.PromptCache.apply(%{"messages" => []}, "anthropic", %{}) == %{"messages" => []}
    assert %{"tools" => ["plain"]} = Toolnexus.PromptCache.apply(%{"tools" => ["plain"]}, "anthropic", %{})
  end

  test "Freehand.create! builds a client; a missing shell is refused up front (SPEC 8D)" do
    client = [client: [model: "m", base_url: "http://127.0.0.1:1", api_key: "k"]]
    c = Toolnexus.Freehand.create!([acknowledge_trusted: true] ++ client)
    assert %Toolnexus.Freehand{} = c
    Toolnexus.Freehand.close(c)

    assert_raise Toolnexus.Harness.Freehand.ShellMissingError, ~r/no-such-shell-zz/, fn ->
      Toolnexus.Freehand.create!([acknowledge_trusted: true, shell: ["no-such-shell-zz", "-c"]] ++ client)
    end
  end

  test "stopping helpers whose process dies mid-stop never raise" do
    dying = spawn(fn -> receive do _ -> exit(:boom) end end)
    assert Freehand.Meter.stop(dying) == :ok
    dying2 = spawn(fn -> receive do _ -> exit(:boom) end end)
    assert Freehand.History.stop(dying2) == :ok
    dying3 = spawn(fn -> receive do _ -> exit(:boom) end end)
    assert CodeRuntime.close(%CodeRuntime{reg: dying3}) == :ok
  end

end

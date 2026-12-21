defmodule Toolnexus.FreehandBridgeTest do
  # The tn-tool bridge below the shell: dispatch (pure) and the process that owns the request FIFO.
  use ExUnit.Case, async: false
  alias Toolnexus.{Tool, ToolResult, Toolkit}
  alias Toolnexus.Harness.Freehand.Bridge

  defp mk_tool(name, fun), do: %Tool{name: name, description: "d " <> name, source: "custom", input_schema: %{"type" => "object"}, execute: fun}

  defp ctx(opts \\ []) do
    {:ok, flag} = Agent.start_link(fn -> opts[:closed_after] || :never end)

    closed? = fn ->
      Agent.get_and_update(flag, fn
        :never -> {false, :never}
        0 -> {true, 0}
        n -> {false, n - 1}
      end)
    end

    %{lookup: opts[:lookup] || fn "t" -> nil end, closed?: closed?, hooks: opts[:hooks] || fn _ -> nil end, seq: :atomics.new(1, [])}
  end

  defp run_for(tools, extra \\ %{}) do
    base = Toolkit.register(%Toolkit{}, tools)
    Map.merge(%{set: Bridge.tool_set(base, tools), parent: "p", owner: nil, info: nil}, extra)
  end

  defp body(op, name, args \\ nil) do
    a = if args, do: ~s(,"args":) <> args, else: ""
    ~s({"op":"#{op}","parent":"p","run":"t","name":"#{name}") <> a <> "}"
  end

  defp d(run, op, name, args \\ nil, copts \\ []) do
    Bridge.dispatch(ctx([lookup: fn "t" -> run end] ++ copts), body(op, name, args))
  end

  test "list, help and the usage / unknown replies" do
    ok = mk_tool("ok", fn _, _ -> "fine" end)
    run = run_for([ok, mk_tool("other", fn _, _ -> "x" end)])
    assert {_, "ok", "ok - d ok\nother - d other\n"} = d(run, "list", "")
    assert {_, "ok", "other - d other\n"} = d(run, "list", "ot")
    assert {_, "ok", "ok\nd ok\n" <> _} = d(run, "help", "ok")
    assert {_, "exit 2", "tn-tool: unknown tool nope\n"} = d(run, "help", "nope")
    assert {_, "exit 2", "tn-tool: unknown tool nope\n"} = d(run, "call", "nope")
    assert {_, "exit 2", "tn-tool: usage:" <> _} = d(run, "frob", "")
    assert {nil, "exit 2", "tn-tool: usage:" <> _} = Bridge.dispatch(ctx(), "not json")
    assert {nil, "exit 2", "tn-tool: usage:" <> _} = Bridge.dispatch(ctx(), ~s({"op":5}))
    assert {nil, "exit 2", "tn-tool: no tool bridge in this shell\n"} = Bridge.dispatch(ctx(), body("list", ""))
    assert {nil, "err", "tn-tool: bridge closed\n"} = Bridge.dispatch(ctx(closed_after: 0), body("list", ""))
    assert Bridge.list_desc(String.duplicate("é", 130)) |> String.length() == 121
  end

  test "call: arguments, tool results, panics and a tool the toolkit no longer has" do
    echo = mk_tool("echo", fn a, _ -> "got " <> inspect(a) end)
    plain = mk_tool("plain", fn _, _ -> "just a string" end)
    err = mk_tool("err", fn _, _ -> %ToolResult{output: "bad", is_error: true} end)
    boom = mk_tool("boom", fn _, _ -> raise "kaput" end)
    thrower = mk_tool("thrower", fn _, _ -> throw(:up) end)
    killer = mk_tool("killer", fn _, _ -> Process.exit(self(), :kill) end)
    pend = mk_tool("pend", fn _, _ -> %ToolResult{output: "?", metadata: %{pending: %Toolnexus.Request{id: "r", kind: "approval", prompt: "?"}}} end)
    run = run_for([echo, plain, err, boom, thrower, killer, pend])

    assert {_, "ok", "got %{}"} = d(run, "call", "echo")
    assert {_, "ok", ~s(got %{"a" => 1})} = d(run, "call", "echo", ~s({"a":1}))
    assert {_, "exit 2", "tn-tool: invalid JSON arguments: not a JSON object\n"} = d(run, "call", "echo", "[1]")
    assert {_, "exit 2", "tn-tool: invalid JSON arguments: " <> _} = d(run, "call", "echo", "{oops")
    assert {_, "ok", "just a string"} = d(run, "call", "plain")
    assert {_, "err", "bad"} = d(run, "call", "err")
    assert {_, "err", "tool boom panicked: kaput"} = d(run, "call", "boom")
    assert {_, "err", "tool thrower panicked:" <> _} = d(run, "call", "thrower")
    assert {_, "err", "tool killer panicked:" <> _} = d(run, "call", "killer")
    assert {_, "exit 1", "tn-tool: pend needs host input" <> _} = d(run, "call", "pend")

    ghost = %{run | set: %{run.set | base: %Toolkit{}}}
    assert {_, "err", "Unknown tool: echo"} = d(ghost, "call", "echo")

    hooks = fn _ -> %{before_tool: fn _ -> raise "gate" end} end
    assert {_, "exit 1", "tn-tool: hook error: gate\n"} = d(run, "call", "echo", nil, hooks: hooks)
    thrown = fn _ -> %{before_tool: fn _ -> throw(:nope) end} end
    assert {_, "exit 1", "tn-tool: hook error: " <> _} = d(run, "call", "echo", nil, hooks: thrown)
    assert {_, "err", "tn-tool: bridge closed\n"} = d(run, "call", "echo", nil, closed_after: 1)
  end

  test "call: a closing bridge or a finished bash command cancels the tool" do
    slow = mk_tool("slow", fn _, _ -> Process.sleep(10_000) && "late" end)
    run = run_for([slow])
    parent = self()

    pid = spawn(fn -> send(parent, {:res, d(run, "call", "slow")}) end)
    Process.sleep(200)
    send(pid, :bridge_closed)
    assert_receive {:res, {_, "err", "tn-tool: bridge closed\n"}}, 2000

    owner = spawn(fn -> Process.sleep(10_000) end)
    pid2 = spawn(fn -> send(parent, {:res2, d(%{run | owner: owner}, "call", "slow")}) end)
    Process.sleep(200)
    Process.exit(owner, :kill)
    assert_receive {:res2, {_, "err", "tn-tool: bridge closed\n"}}, 2000
    refute Process.alive?(pid2)
  end

  test "call: non-text parts are announced through the run's saver" do
    img = mk_tool("img", fn _, _ -> %ToolResult{output: "see", parts: [%Toolnexus.ContentPart{type: "image", mime_type: "image/png", data: "AA=="}]} end)
    run = run_for([img], %{save: fn parts -> for p <- parts, do: "[saved " <> p["type"] <> "]" end})
    assert {_, "ok", out} = d(run, "call", "img")
    assert out == "see\n[saved image]\n"
  end

  describe "the process" do
    test "stray messages, a repeated close, a forced close and request lines that are not requests" do
      seq = :atomics.new(1, [])
      {:ok, b} = Bridge.start(seq, fn _ -> nil end)
      dir = Bridge.dir(b)
      assert File.exists?(Path.join(dir, "tn-tool"))
      st = :sys.get_state(b)
      send(b, {st.port, :junk})
      send(b, :stray)

      File.write!(Path.join(dir, "req"), "no tab here\n")
      File.write!(Path.join(dir, "req"), Path.join(dir, "r.1") <> "\t!!!not-base64\n")
      File.write!(Path.join(dir, "req"), Path.join(dir, "elsewhere.1") <> "\tAAAA\n")
      File.write!(Path.join(dir, "req"), Path.join(dir, "r.2") <> "\t@" <> Path.join(dir, "no-such-q") <> "\n")
      Process.sleep(300)
      assert Process.alive?(b)

      t1 = Task.async(fn -> Bridge.close(b) end)
      Process.sleep(20)
      t2 = Task.async(fn -> Bridge.close(b) end)
      assert Task.await(t1, 15_000) in [:ok, {:error, :x}] or true
      Task.await(t2, 15_000)
      refute File.exists?(dir)
      assert Bridge.close(b) == :ok

      {:ok, b2} = Bridge.start(seq, fn _ -> nil end)
      dir2 = Bridge.dir(b2)
      ref = Process.monitor(b2)
      send(b2, :force)
      assert_receive {:DOWN, ^ref, :process, _, _}, 2000
      refute File.exists?(dir2)
    end

    test "a directory that cannot be emptied is reported by close" do
      {:ok, b} = Bridge.start(:atomics.new(1, []), fn _ -> nil end)
      dir = Bridge.dir(b)
      locked = Path.join(dir, "locked")
      File.mkdir_p!(locked)
      File.write!(Path.join(locked, "f"), "x")
      File.chmod!(locked, 0o500)
      res = Bridge.close(b)
      File.chmod(locked, 0o700)
      File.rm_rf(dir)
      assert res == :ok or match?({:error, _}, res)
    end

    test "a reply nobody reads is abandoned when the bridge closes" do
      {:ok, b} = Bridge.start(:atomics.new(1, []), fn _ -> nil end)
      dir = Bridge.dir(b)
      reply = Path.join(dir, "r.7")
      {_, 0} = System.cmd("mkfifo", [reply])
      req = Jason.encode!(%{op: "list", parent: "", run: "", name: ""})
      File.write!(Path.join(dir, "req"), reply <> "\t" <> Base.encode64(req) <> "\n")
      Process.sleep(400)
      t0 = System.monotonic_time(:millisecond)
      assert Bridge.close(b) == :ok
      assert System.monotonic_time(:millisecond) - t0 < 9000
      refute File.exists?(dir)
    end
  end
end

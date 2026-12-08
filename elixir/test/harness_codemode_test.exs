defmodule Toolnexus.HarnessCodeModeTest do
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  import Toolnexus.TestHarnessHelpers

  alias Toolnexus.{Client, Harness, ToolResult, Toolkit}
  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.{Ledger, RunResult, RuntimeUnavailableError}
  alias Toolnexus.Harness.CodeMode

  @engines Enum.filter(["node", "bun"], &System.find_executable/1)
  @moduletag skip: (if @engines == [], do: "no node or bun installed", else: false)

  defp new!(opts \\ []), do: CodeMode.new!([acknowledge_trusted: true, state_dir: tmp_state("cm")] ++ opts)

  defp repl(id, code, extra \\ %{}), do: call(id, "REPL", Map.merge(%{"code" => code}, extra))

  defp add_tool, do: tool("add", fn a, _ -> to_string(String.to_integer(a["a"]) + String.to_integer(a["b"])) end)
  defp host(tools \\ [add_tool()]), do: toolkit(tools)

  test "satisfies the harness conformance kit (hooks chain, cancellation reaches REPL, close idempotent)" do
    assert :ok =
             Harness.Kit.run(
               new: fn -> CodeMode.new(acknowledge_trusted: true, state_dir: tmp_state("kit")) end,
               cancel_tool: "REPL",
               cancel_args: %{"code" => "await new Promise(r => setTimeout(r, 30000))"}
             )
  end

  test "the model sees only REPL and Poll; the host prompt is appended; ops are listed" do
    h = new!(tools: host())
    {gen, reqs} = scripted([])
    c = client(gen, system_prompt: "HOST", harness: h)
    assert Client.run(c, "go", host()).status == "done"
    [r] = reqs.()
    assert Enum.sort(tool_names(r)) == ["Poll", "REPL"]
    sys = hd(r.messages)["content"]
    assert String.starts_with?(sys, "HOST\n\n" <> CodeMode.prompt_text())
    assert sys =~ "Operations:\n- ops.add({}) - test tool add" or sys =~ "- ops.add({x?}) - test tool add"
    repl = Enum.find(r.body["tools"], &(&1["function"]["name"] == "REPL"))
    assert repl["function"]["parameters"]["required"] == ["code"]
    Client.close(c)
  end

  test "without :tools the REPL description lists the operations of the run's toolkit" do
    h = new!()
    {gen, reqs} = scripted([])
    c = client(gen, harness: h)
    Client.run(c, "go", host())
    [r] = reqs.()
    repl = Enum.find(r.body["tools"], &(&1["function"]["name"] == "REPL"))
    assert repl["function"]["description"] =~ "ops.add("
    assert hd(r.messages)["content"] == CodeMode.prompt_text()
    Client.close(c)

    h2 = new!()
    {gen2, reqs2} = scripted([])
    c2 = client(gen2, harness: h2)
    Client.run(c2, "go", nil)
    repl2 = Enum.find(hd(reqs2.()).body["tools"], &(&1["function"]["name"] == "REPL"))
    refute repl2["function"]["description"] =~ "Operations:"
    Client.close(c2)
  end

  test "scope persists between calls and ops work, in parallel too" do
    h = new!()

    {gen, reqs} =
      scripted([
        fn _ -> repl("c1", "const x = 40\nfunction twice(n) { return n * 2 }\nprint('started')") end,
        fn _ -> repl("c2", "const [a, b] = await Promise.all([ops.add({a:'1', b:'2'}), ops.add({a:'3', b:'4'})])\ntwice(x) + Number(a) + Number(b)") end,
        fn _ -> repl("c3", "await ops.nope({})") end,
        fn _ -> repl("c4", "throw new Error('bad')") end,
        fn _ -> repl("c5", "await ops.add({a:'x', b:'y'})") end
      ])

    c = client(gen, harness: h)
    res = Client.run(c, "go", host())
    assert res.status == "done"
    outs = reqs.() |> List.last() |> tool_outputs()
    assert Enum.at(outs, 0) == "started"
    assert Enum.at(outs, 1) == "90"
    assert Enum.at(outs, 2) =~ "error: check failed"
    assert Enum.at(outs, 2) =~ "unknown operation nope"
    assert Enum.at(outs, 3) =~ "error: bad"
    assert Enum.at(outs, 4) =~ "error:"
    Client.close(c)
  end

  test "detach and Poll: handles, wait, peek, finished-fast scripts, nothing pending" do
    h = new!()

    {gen, reqs} =
      scripted([
        fn _ -> call("p0", "Poll", %{}) end,
        fn _ -> repl("c1", "print('start')\nawait new Promise(r => setTimeout(r, 400))\nprint('end')\n'slow-result'", %{"detach" => true}) end,
        fn _ -> call("p1", "Poll", %{"wait" => false}) end,
        fn _ -> call("p2", "Poll", %{}) end,
        fn _ -> repl("c2", "1 + 1", %{"detach" => true}) end,
        fn _ -> call("p3", "Poll", %{}) end,
        fn _ -> call("p4", "Poll", %{"handle" => "999"}) end,
        fn _ -> call("p5", "Poll", %{}) end
      ])

    c = client(gen, harness: h)
    assert Client.run(c, "go", host()).status == "done"
    outs = reqs.() |> List.last() |> tool_outputs()
    assert Enum.at(outs, 0) == "(no pending events)"
    assert Enum.at(outs, 1) =~ ~r/^script \d+ detached; call Poll$/
    assert Enum.at(outs, 2) =~ "(running): start"
    assert Enum.at(outs, 3) =~ ~r/script \d+: start\nend\nslow-result/ or Enum.at(outs, 3) =~ "slow-result"
    assert Enum.at(outs, 4) =~ "detached"
    assert Enum.at(outs, 5) =~ ~r/script \d+: 2/
    assert Enum.at(outs, 6) =~ "error:"
    assert Enum.at(outs, 7) == "(no pending events)"
    Client.close(c)
  end

  describe "inner hooks" do
    defp inner_run(opts, hooks, code) do
      h = new!([hooks: hooks, tools: host()] ++ opts)
      {gen, reqs} = scripted([fn _ -> repl("r1", code) end])
      c = client(gen, hooks: hooks, harness: h)
      assert Client.run(c, "go", host()).status == "done"
      out = reqs.() |> List.last() |> tool_outputs() |> hd()
      Client.close(c)
      out
    end

    defp spy_hooks do
      {:ok, log} = Agent.start_link(fn -> [] end)

      hooks = %{
        before_tool: fn ev -> Agent.update(log, &[{:before, ev.name, ev[:parent_id], ev.id} | &1]) && nil end,
        after_tool: fn ev -> Agent.update(log, &[{:after, ev.name, ev[:parent_id], ev.result.output} | &1]) && nil end
      }

      {hooks, fn -> Agent.get(log, &Enum.reverse/1) end}
    end

    test "on: each inner call passes before/after with the REPL call as parent" do
      {hooks, log} = spy_hooks()
      assert inner_run([inner_hooks: true], hooks, "await ops.add({a:'2', b:'3'})") == "5"
      events = log.()
      assert {:before, "REPL", nil, "r1"} in events
      assert {:before, "add", "r1", "r1.1"} in events
      assert {:after, "add", "r1", "5"} in events
    end

    test "off by default: inner calls skip the hooks" do
      {hooks, log} = spy_hooks()
      assert inner_run([], hooks, "await ops.add({a:'2', b:'3'})") == "5"
      refute Enum.any?(log.(), &match?({_, "add", _, _}, &1))
    end

    test "on: a before_tool args rewrite and a deny rule apply to inner calls" do
      rewrite = %{before_tool: fn ev -> if ev.name == "add", do: %{args: %{"a" => "10", "b" => "10"}} end}
      assert inner_run([inner_hooks: true], rewrite, "await ops.add({a:'1', b:'1'})") == "20"

      deny = %{before_tool: fn ev -> if ev.name == "add", do: %{result: %ToolResult{output: "denied: add", is_error: true}} end}
      out = inner_run([inner_hooks: true], deny, "let m = ''\ntry { await ops.add({a:'1', b:'1'}) } catch (e) { m = e.message }\nm")
      assert out =~ "denied: add"

      after_rewrite = %{after_tool: fn ev -> if ev.name == "add", do: %{result: %ToolResult{output: "patched"}} end}
      assert inner_run([inner_hooks: true], after_rewrite, "await ops.add({a:'1', b:'1'})") == "patched"
    end

    test "on without hooks configured runs the toolkit directly" do
      h = new!(inner_hooks: true, tools: host())
      {gen, reqs} = scripted([fn _ -> repl("r1", "await ops.add({a:'1', b:'2'})") end])
      c = client(gen, harness: h)
      Client.run(c, "go", host())
      assert reqs.() |> List.last() |> tool_outputs() == ["3"]
      Client.close(c)
    end
  end

  test "a cancelled turn stops the run; the session and its scope survive" do
    h = new!()
    {gen, _} = scripted([fn _ -> repl("c1", "const keep = 7") end, fn _ -> repl("c2", "await new Promise(r => setTimeout(r, 30000))") end])
    c = client(gen, harness: h)
    pid = spawn(fn -> Client.run(c, "go", host()) end)
    Process.sleep(1200)
    Process.exit(pid, :kill)
    Process.sleep(300)

    {gen2, reqs2} = scripted([fn _ -> repl("c3", "keep") end])
    c2 = Client.with_harness(client(gen2), h)
    Client.run(c2, "go", host())
    assert reqs2.() |> List.last() |> tool_outputs() == ["7"]
    Client.close(c)
  end

  test "a script that hangs is killed by the watchdog; the next call gets a fresh session" do
    h = new!(script_timeout_ms: 300, runtime_config: [watchdog_grace_ms: 300, reply_timeout_ms: 2000])

    {gen, reqs} =
      scripted([
        fn _ -> repl("c1", "const keep = 1") end,
        fn _ -> repl("c2", "while(true){}") end,
        fn _ -> repl("c3", "typeof keep") end,
        fn _ -> repl("c4", "await new Promise(r => setTimeout(r, 2000))") end
      ])

    c = client(gen, harness: h)
    Client.run(c, "go", host())
    outs = reqs.() |> List.last() |> tool_outputs()
    assert Enum.at(outs, 1) =~ "script timed out"
    assert Enum.at(outs, 1) =~ "the session state was lost"
    assert Enum.at(outs, 2) =~ "keep is not defined"
    assert Enum.at(outs, 3) =~ "script timed out"
    Client.close(c)
  end

  test "close kills the engine children and is idempotent" do
    dir = tmp_state("close")
    h = CodeMode.new!(acknowledge_trusted: true, state_dir: dir)
    {gen, _} = scripted([fn _ -> repl("c1", "1") end])
    c = client(gen, harness: h)
    Client.run(c, "go", nil)
    [%{pid: pid}] = CodeRuntime.list_procs(dir)
    assert Ledger.pid_alive?(pid)
    assert Client.close(c) == :ok
    assert Client.close(c) == :ok
    refute Ledger.pid_alive?(pid)
    assert CodeRuntime.list_procs(dir) == []

    # a closed harness answers with an error instead of reopening a child
    out = CodeMode.tools(h, %Toolkit{}) |> Toolkit.execute("REPL", %{"code" => "1"}, %Toolnexus.Context{call_id: "x"})
    assert out.is_error and out.output =~ "closed"
  end

  test "creation-time runtime check: missing and too-old engines fail before any script runs" do
    missing = [look_path: fn _ -> :error end]
    assert {:error, %RuntimeUnavailableError{reason: "missing"}} = CodeMode.new(runtime: "bun", runtime_config: missing, acknowledge_trusted: true)
    assert_raise RuntimeUnavailableError, fn -> CodeMode.new!(runtime: "bun", runtime_config: missing, acknowledge_trusted: true) end

    old = [look_path: fn n -> {:ok, "/x/" <> n} end, exec: fn _, _ -> {:ok, "v16.1.0"} end]
    assert {:error, %RuntimeUnavailableError{reason: "too-old", min: "18.0.0"}} = CodeMode.new(runtime: "node", runtime_config: old, acknowledge_trusted: true)

    assert_raise RuntimeUnavailableError, fn ->
      Client.create(base_url: "http://x", model: "m", harness_name: "codemode", harness_config: [runtime: "bun", runtime_config: missing, acknowledge_trusted: true])
    end
  end

  test "an injected runtime is used and left to its owner; the registry builds the adapter" do
    {:ok, rt} = CodeRuntime.new("auto", state_dir: tmp_state("inj"))
    {:ok, h} = CodeMode.new(code_runtime: rt, acknowledge_trusted: true, max_turns: 5)
    assert CodeMode.runtime(h) == rt
    c = Client.create_in_process(model: "m", generate: fn _ -> text("x") end, harness: h)
    assert c.max_turns == 5
    Client.close(c)
    assert Process.alive?(rt.reg)
    CodeRuntime.close(rt)

    assert {:ok, %CodeMode{}} = Harness.lookup("codemode", acknowledge_trusted: true, state_dir: tmp_state("reg"))
  end

  test "the trusted-mode warning prints once and states which calls skip the hooks" do
    CodeMode.reset_warning()
    dir = tmp_state("warn")

    err = capture_io(:stderr, fn ->
      {:ok, a} = CodeMode.new(state_dir: dir)
      {:ok, b} = CodeMode.new(state_dir: dir, inner_hooks: true)
      Harness.close_all([a, b])
    end)

    assert length(String.split(err, "trusted mode")) == 2
    assert err =~ "do not pass before_tool/after_tool"

    CodeMode.reset_warning()
    err2 = capture_io(:stderr, fn -> {:ok, a} = CodeMode.new(state_dir: dir, inner_hooks: true); Harness.close_all([a]) end)
    assert err2 =~ "inner ops calls pass"
    assert capture_io(:stderr, fn -> {:ok, a} = CodeMode.new(state_dir: dir, acknowledge_trusted: true); Harness.close_all([a]) end) == ""
  end

  test "output formatting" do
    f = &CodeMode.format/1
    assert f.(%RunResult{status: "done", value: nil, events: []}) == "(no output)"
    assert f.(%RunResult{status: "done", value: %{"a" => 1}, events: ["x"]}) == "x\n{\"a\":1}"
    assert f.(%RunResult{status: "done", value: "s", events: []}) == "s"
    assert f.(%RunResult{status: "timeout", events: ["p"]}) == "p\nerror: script timed out"
    assert f.(%RunResult{status: "cancelled", events: []}) == "error: cancelled"
    assert f.(%RunResult{status: "error", error: "boom", events: []}) == "error: boom"
    assert f.(%RunResult{status: "limit", error: nil, events: []}) == "error: limit"
    assert f.(%RunResult{status: "check", diagnostics: [%{line: 1, col: 2, message: "m", hint: "h"}], events: []}) ==
             "error: check failed\n1:2 m (did you mean h?)"
  end

  test "bun is used when selected and installed" do
    if System.find_executable("bun") do
      {:ok, h} = CodeMode.new(runtime: "bun", acknowledge_trusted: true, state_dir: tmp_state("bun"))
      assert CodeMode.runtime(h).name == "bun"
      {gen, reqs} = scripted([fn _ -> repl("c1", "1 + 1") end])
      c = client(gen, harness: h)
      Client.run(c, "go", nil)
      assert reqs.() |> List.last() |> tool_outputs() == ["2"]
      Client.close(c)
    end
  end

  test "toolkit helpers: ops come from the run's toolkit; REPL and Poll are never ops" do
    h = new!()
    out = CodeMode.tools(h, host([add_tool(), tool("REPL", fn _, _ -> "x" end)]))
    assert Enum.map(out.tools, & &1.name) |> Enum.sort() == ["Poll", "REPL"]
    assert CodeMode.prompt(h, "") == CodeMode.prompt_text()
    assert CodeMode.hooks(h) == nil
    Harness.close_all([h])
  end
end

defmodule Toolnexus.HarnessFreehandTest do
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  import Toolnexus.TestHarnessHelpers

  alias Toolnexus.{Client, Harness, ToolResult, Toolkit}
  alias Toolnexus.CodeRuntime.Ledger
  alias Toolnexus.Harness.Freehand
  alias Toolnexus.Harness.Freehand.{History, ShellMissingError}

  defp safe_tmp(name), do: tmp_state(name)

  # these tests pin the 0.32 surface, which the KeepTools option keeps; the default surface is in
  # harness_freehand_default_test.exs
  defp new!(opts \\ []), do: Freehand.new!([acknowledge_trusted: true, keep_tools: true] ++ opts)

  defp bash(id, cmd, extra \\ %{}), do: call(id, "bash", Map.merge(%{"command" => cmd}, extra))

  test "satisfies the harness conformance kit (hooks chain, cancellation reaches bash, close idempotent)" do
    pf = Path.join(safe_tmp("kit"), "kit.pid")

    assert :ok =
             Harness.Kit.run(
               new: fn -> Freehand.new(acknowledge_trusted: true) end,
               cancel_tool: "bash",
               cancel_args: %{"command" => "echo $$ > #{pf}; exec sleep 30"},
               cancelled?: fn -> not Ledger.pid_alive?(pf |> File.read!() |> String.trim() |> String.to_integer()) end
             )
  end

  defmodule Bad do
    @behaviour Toolnexus.Harness
    defstruct []
    def tools(_, b), do: b
    def prompt(_, _), do: "REPLACED"
    def hooks(_), do: nil
    def client_overrides(_), do: nil
    def close(_), do: {:error, :never}
  end

  test "the kit reports a harness that drops the host's hooks and prompt" do
    assert {:error, failures} = Harness.Kit.run(new: fn -> %Bad{} end)
    assert Enum.any?(failures, &(&1 =~ "system prompt was overwritten"))
    assert Enum.any?(failures, &(&1 =~ "not idempotent"))
  end

  test "bash runs through the same loop; MCP-style host tools stay callable; prompt is appended" do
    {gen, reqs} = scripted([fn _ -> bash("c1", "echo hello") end, fn _ -> call("c2", "host_echo", %{}) end])
    host = tool("host_echo", fn _, _ -> "host says hi" end)
    client = client(gen, system_prompt: "HOST", harness: new!())
    res = Client.run(client, "go", toolkit([host]))
    assert res.status == "done"
    [r1, r2, r3] = reqs.()
    assert Enum.sort(tool_names(r1)) == ["bash", "history", "host_echo"]
    assert hd(r1.messages)["content"] == "HOST\n\n" <> Freehand.adapter_prompt()
    assert tool_outputs(r2) == ["hello\n"]
    assert tool_outputs(r3) == ["hello\n", "host says hi"]
  end

  test "an in-process client with no toolkit still gets bash and history" do
    {gen, reqs} = scripted([fn _ -> bash("c1", "printf x") end])
    {:ok, c} = Freehand.attach(client(gen), acknowledge_trusted: true, keep_tools: true)
    assert Client.run(c, "go").status == "done"
    assert tool_outputs(Enum.at(reqs.(), 1)) == ["x"]
  end

  test "a deny rule blocks bash before it runs; after_tool sees the call id" do
    marker = Path.join(System.tmp_dir!(), "tn-deny-" <> Integer.to_string(System.unique_integer([:positive])))
    {:ok, seen} = Agent.start_link(fn -> [] end)

    hooks = %{
      before_tool: fn ev ->
        if ev.name == "bash", do: %{result: %ToolResult{output: "denied by rule", is_error: true}}
      end,
      after_tool: fn ev -> Agent.update(seen, &[{ev.name, ev.id} | &1]) && nil end
    }

    {gen, reqs} = scripted([fn _ -> bash("c1", "touch " <> marker) end])
    c = client(gen, hooks: hooks, harness: new!())
    assert Client.run(c, "go", nil).status == "done"
    refute File.exists?(marker)
    assert tool_outputs(Enum.at(reqs.(), 1)) == ["denied by rule"]
    # a short-circuited call skips after_tool, exactly like any tool
    assert Agent.get(seen, & &1) == []
  end

  test "bash timeouts and exit statuses" do
    dir = safe_tmp("dir")
    h = new!(dir: dir)
    tk = Harness.map_tools(Freehand.tools(h, nil), &{:keep, &1})
    run = fn args -> Toolkit.execute(tk, "bash", args).output end

    assert run.(%{"command" => "echo hello; pwd -P"}) =~ "hello\n"
    assert run.(%{"command" => "pwd -P"}) |> String.trim() |> Path.basename() == Path.basename(dir)

    assert run.(%{"command" => "echo oops; exit 3"}) =~ "oops\n\n[exit: exit status 3]"
    t0 = System.monotonic_time(:millisecond)
    assert run.(%{"command" => "sleep 5", "timeout_seconds" => 0.3}) =~ "[exit: signal: killed]"
    assert System.monotonic_time(:millisecond) - t0 < 3000
    assert run.(%{"command" => "echo $0 $((1+2))"}) =~ "3"
  end

  test "bash replaces the builtin in place, keeping its hints; hide_other_builtins keeps custom tools" do
    base = Toolnexus.create_toolkit!()
    builtin = Toolkit.get(base, "bash")
    assert builtin.source == "builtin"
    extra = tool("mine", fn _, _ -> "m" end)
    base = Toolkit.register(base, extra)
    idx = Enum.find_index(base.tools, &(&1.name == "bash"))

    out = Freehand.tools(new!(), base)
    swapped = Toolkit.get(out, "bash")
    assert swapped.source == "custom" and swapped.hints == builtin.hints
    assert Enum.find_index(out.tools, &(&1.name == "bash")) == idx
    assert Toolkit.get(out, "read") != nil and Toolkit.get(out, "history") != nil
    assert Toolkit.get(base, "bash") == builtin

    hidden = Freehand.tools(new!(hide_other_builtins: true), base)
    names = Enum.map(hidden.tools, & &1.name)
    assert "bash" in names and "history" in names and "mine" in names
    refute "read" in names
    assert Freehand.prompt(new!(hide_other_builtins: true), "") == Freehand.prompt()
  end

  test "history drops by call id: only the chosen result is stubbed, applied in batches" do
    {:ok, pruned} = Agent.start_link(fn -> [] end)
    on_prune = fn ev -> Agent.update(pruned, &[ev | &1]) end

    steps = [
      fn _ -> bash("c1", "echo AAA") end,
      fn _ -> bash("c2", "echo BBB") end,
      fn _ -> call("c3", "history", %{"drop" => ["c1"]}) end,
      fn _ -> bash("c4", "echo CCC") end,
      fn _ -> bash("c5", "echo DDD") end
    ]

    {gen, reqs} = scripted(steps)
    c = client(gen, harness: new!(prune_every_turns: 4, on_prune: on_prune))
    assert Client.run(c, "go", nil).status == "done"
    rs = reqs.()
    assert length(rs) == 6
    # nothing stubbed before the batch boundary (call 4 is the 4th model call)
    for i <- 0..2, do: refute(Enum.any?(tool_outputs(Enum.at(rs, i)), &(&1 =~ "pruned")))
    # call 4 (index 3): c1 is a stub, c2 intact
    assert tool_outputs(Enum.at(rs, 3)) |> Enum.take(2) == ["[pruned by model: call c1]", "BBB\n"]
    # the stub stays in place afterwards (prefix stability)
    assert tool_outputs(Enum.at(rs, 5)) |> hd() == "[pruned by model: call c1]"
    assert Agent.get(pruned, & &1) == [%{turn: 4, stubbed: ["c1"]}]
  end

  test "the deprecated prune flag stubs everything outside the last two messages; empty drops are refused" do
    steps = [
      fn _ -> bash("c1", "echo AAA") end,
      fn _ -> bash("c2", "echo BBB") end,
      fn _ -> call("c3", "history", %{"prune" => true}) end,
      fn _ -> call("c4", "history", %{}) end,
      fn _ -> text("fin") end
    ]

    {gen, reqs} = scripted(steps)
    c = client(gen, harness: new!(prune_every_turns: 1))
    assert Client.run(c, "go", nil).text == "fin"
    outs = reqs.() |> Enum.at(3) |> tool_outputs()
    assert Enum.take(outs, 2) == ["[pruned by model: call c1]", "[pruned by model: call c2]"]
    assert reqs.() |> Enum.at(4) |> tool_outputs() |> Enum.at(3) == "nothing to drop: pass drop=[call ids]"
  end

  test "after_tool sees the history call's own id and the ids the model dropped" do
    {:ok, seen} = Agent.start_link(fn -> nil end)

    hooks = %{
      after_tool: fn ev ->
        if ev.name == "history", do: Agent.update(seen, fn _ -> {ev.id, ev.result.metadata} end)
        nil
      end
    }

    {gen, _} = scripted([fn _ -> bash("c1", "echo x") end, fn _ -> call("h9", "history", %{"drop" => ["c1", " "]}) end])
    c = client(gen, hooks: hooks, harness: new!())
    Client.run(c, "go", nil)
    assert {"h9", %{history: %{drop: ["c1"], pruneAll: false}}} = Agent.get(seen, & &1)
  end

  test "history hook handles the anthropic transcript shape" do
    msgs = [
      %{"role" => "user", "content" => [%{"type" => "tool_result", "tool_use_id" => "t1", "content" => "big"}, %{"type" => "text", "text" => "x"}, %{"type" => "tool_result"}]},
      %{"role" => "assistant", "content" => "plain"},
      %{"role" => "user", "content" => "str"},
      %{"role" => "tool"},
      :odd
    ]

    assert History.result_ids(msgs) == ["t1"]
    {out, 1} = History.stub_messages(msgs, MapSet.new(["t1"]))
    assert [%{"content" => [%{"content" => "[pruned by model: call t1]"} | _]} | _] = out
    assert {^msgs, 0} = History.stub_messages(msgs, MapSet.new(["zzz"]))
  end

  test "prompt modes" do
    assert Freehand.prompt(new!(), "") == Freehand.adapter_prompt()
    assert Freehand.prompt(new!(), "HOST") == "HOST\n\n" <> Freehand.adapter_prompt()
    assert Freehand.prompt(new!(prompt_mode: :prepend), "HOST") == Freehand.adapter_prompt() <> "\n\nHOST"
    assert Freehand.prompt(new!(prompt_mode: :replace), "HOST") == Freehand.adapter_prompt()
    assert Freehand.prompt(new!(prompt: "MINE"), "HOST") == "HOST\n\nMINE"
  end

  test "meter: n/a when fields are missing, cost when the host prices it, never added before the first call" do
    steps = fn ->
      [
        fn _ -> Map.put(bash("c1", "echo x"), :usage, %{prompt_tokens: 1500, completion_tokens: 10}) end,
        fn _ -> text("done") end
      ]
    end

    {gen, reqs} = scripted(steps.())
    c = client(gen, harness: new!(meter: true))
    Client.run(c, "go", nil)
    [r1, r2] = reqs.()
    refute List.last(r1.messages)["content"] =~ "[meter]"
    assert List.last(r2.messages) == %{"role" => "user", "content" => "[meter] context 1.5k tokens | cache hit n/a | cost n/a"}

    {gen, reqs} = scripted(steps.())
    cost = fn u -> {:ok, u.prompt_tokens * 0.000002} end
    c = client(gen, harness: new!(meter: %{cost: cost}))
    Client.run(c, "go", nil)
    assert List.last(Enum.at(reqs.(), 1).messages)["content"] =~ "cost $0.0030"

    {gen, reqs} = scripted(steps.())
    c = client(gen, harness: new!(meter: %{cost: fn _ -> :unknown end}))
    Client.run(c, "go", nil)
    assert List.last(Enum.at(reqs.(), 1).messages)["content"] =~ "cost n/a"
  end

  test "meter derives context from the cache-hit share and formats small counts" do
    alias Toolnexus.Harness.Freehand.Meter
    m = Meter.start(nil)
    Meter.observe(m, %{event: "llm", status: "ok", model: "x", prompt_tokens: 10, completion_tokens: 1, cache_read_tokens: 800, cache_write_tokens: 0, cache_hit_share: 0.8})
    assert Meter.line(m) == "[meter] context 1k tokens | cache hit 80% | cost n/a"
    Meter.observe(m, %{event: "llm", status: "error"})
    Meter.observe(m, %{event: "tool"})
    Meter.observe(m, %{event: "llm", status: "ok", prompt_tokens: 42})
    assert Meter.line(m) == "[meter] context 42 tokens | cache hit n/a | cost n/a"
    assert Meter.line(Meter.start(nil)) == ""
    assert :ok = Meter.stop(m)
    assert :ok = Meter.stop(m)
  end

  test "streaming still emits text deltas and tool events with prune and meter on" do
    {:ok, n} = Agent.start_link(fn -> 0 end)

    gen_stream = fn _req, emit ->
      case Agent.get_and_update(n, &{&1, &1 + 1}) do
        0 -> %{tool_calls: [%{id: "c1", name: "bash", arguments: %{"command" => "echo streamed"}}], usage: %{prompt_tokens: 100, completion_tokens: 5}}
        _ ->
          emit.(%{type: "text", delta: "all "})
          emit.(%{type: "text", delta: "done"})
          %{content: "all done"}
      end
    end

    c = Client.create_in_process(model: "m", generate_stream: gen_stream, harness: new!(meter: true, prune_every_turns: 1))
    events = c |> Client.stream("go", nil) |> Enum.to_list()
    types = Enum.map(events, & &1.type)
    assert "tool_call" in types and "tool_result" in types and "text" in types and List.last(types) == "done"
    assert Enum.filter(events, &(&1.type == "text")) |> Enum.map_join(& &1.delta) == "all done"
    assert Enum.find(events, &(&1.type == "tool_result")).output == "streamed\n"
  end

  test "a missing shell is typed at creation; the warning prints once unless acknowledged" do
    assert {:error, %ShellMissingError{shell: "no-such-shell-xyz"} = e} = Freehand.new(shell: ["no-such-shell-xyz", "-c"])
    assert Exception.message(e) =~ "no-such-shell-xyz"
    assert_raise ShellMissingError, fn -> Freehand.new!(shell: ["no-such-shell-xyz"]) end
    assert {:error, %ShellMissingError{}} = Freehand.attach(client(fn _ -> text("x") end), shell: ["no-such-shell-xyz"])

    Freehand.reset_warning()
    err = capture_io(:stderr, fn -> {:ok, _} = Freehand.new(); {:ok, _} = Freehand.new() end)
    assert err =~ "trusted mode" and length(String.split(err, "trusted mode")) == 2
    Freehand.reset_warning()
    # acknowledging trusted mode does not silence the separate hooks notice (once per process, only when
    # no :hooks is set and the 0.32 surface is not kept); attach never prints it
    notice = capture_io(:stderr, fn -> {:ok, _} = Freehand.new(acknowledge_trusted: true) end)
    assert notice == Freehand.hooks_notice() <> "\n"
    assert capture_io(:stderr, fn -> {:ok, _} = Freehand.new(acknowledge_trusted: true) end) == ""
    Freehand.reset_warning()
    assert capture_io(:stderr, fn -> {:ok, _} = Freehand.new(acknowledge_trusted: true, hooks: %{}) end) == ""
    assert capture_io(:stderr, fn -> {:ok, _} = Freehand.new(acknowledge_trusted: true, keep_tools: true) end) == ""
    assert capture_io(:stderr, fn -> {:ok, _} = Freehand.attach(client(fn _ -> text("x") end), acknowledge_trusted: true) end) == ""
  end

  test "the registry builds it by name" do
    c = Client.create(base_url: "http://x", model: "m", harness_name: "freehand", harness_config: [acknowledge_trusted: true, max_turns: 6])
    assert [%Freehand{}] = c.harnesses
    assert c.max_turns == 6
    assert Client.close(c) == :ok
    assert Client.close(c) == :ok
  end

  test "host budgets win; freehand turns compaction and stop recovery off unless kept" do
    compact = fn _ -> nil end
    mk = fn extra -> Client.create(base_url: "http://x", model: "m", compact_on_overflow: compact, stop_recovery: true, harness: new!(extra)) end
    c = mk.([])
    assert c.compact_on_overflow == nil and c.stop_recovery == false
    kept = mk.(keep_host_compaction: true)
    assert kept.compact_on_overflow == compact and kept.stop_recovery == true
    assert mk.(max_turns: 4).max_turns == 4
    assert Client.create(base_url: "http://x", model: "m", max_turns: 2, harness: new!(max_turns: 4)).max_turns == 2
  end

  test "killing the turn kills the shell's process tree" do
    pf = Path.join(safe_tmp("tree"), "tree.pids")
    {gen, _} = scripted([fn _ -> bash("c1", "sleep 30 & echo $! > #{pf}; wait") end])
    c = client(gen, harness: new!())
    pid = spawn(fn -> Client.run(c, "go", nil) end)

    wait_file = fn f, n -> Enum.find_value(1..n, fn _ -> if File.exists?(f) and File.read!(f) != "", do: File.read!(f), else: (Process.sleep(50) && nil) end) end
    child = wait_file.(pf, 60) |> String.trim() |> String.to_integer()
    assert Ledger.pid_alive?(child)
    Process.exit(pid, :kill)
    assert Enum.any?(1..60, fn _ -> if Ledger.pid_alive?(child), do: Process.sleep(50) && false, else: true end)
  end
end

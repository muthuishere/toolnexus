defmodule Toolnexus.HarnessTest do
  use ExUnit.Case, async: false

  alias Toolnexus.{Client, Harness, HarnessApiError, ToolResult, Toolkit, UnknownHarnessError}
  import Toolnexus.TestHarnessHelpers

  # A minimal harness: adds one tool, appends to the prompt, chains a before_llm hook.
  defmodule Spy do
    @behaviour Toolnexus.Harness
    defstruct [:log, :overrides, name: "spy"]

    @impl true
    def tools(%{log: log, name: name}, base) do
      Agent.update(log, &[{:tools, name} | &1])
      t = Toolnexus.TestHarnessHelpers.tool("from_" <> name, fn _, _ -> "hello from " <> name end)
      Toolnexus.Toolkit.register(base, t)
    end

    @impl true
    def prompt(%{name: name}, base), do: base <> "|" <> name

    @impl true
    def hooks(%{log: log, name: name}) do
      %{before_llm: fn _ev -> Agent.update(log, &[{:before_llm, name} | &1]) && nil end}
    end

    @impl true
    def client_overrides(%{overrides: o}), do: o

    @impl true
    def close(%{log: log, name: name}) do
      Agent.update(log, &[{:close, name} | &1])
      if name == "bad", do: {:error, :boom}, else: :ok
    end
  end

  defmodule NilHarness do
    @behaviour Toolnexus.Harness
    defstruct []
    def tools(_, _), do: nil
    def prompt(_, b), do: b
    def hooks(_), do: nil
    def client_overrides(_), do: nil
    def close(_), do: :ok
  end

  defp spy(opts \\ []) do
    {:ok, log} = Agent.start_link(fn -> [] end)
    struct(Spy, [log: log] ++ opts)
  end

  defp events(%{log: log}), do: Agent.get(log, &Enum.reverse/1)

  describe "registry" do
    test "freehand and codemode are always listed, with the harness api" do
      assert Harness.api() == 1
      assert %{name: "codemode", api: 1} in Harness.list()
      assert %{name: "freehand", api: 1} in Harness.list()
      assert Enum.map(Harness.list(), & &1.name) == Enum.sort(Enum.map(Harness.list(), & &1.name))
      assert {:ok, %Toolnexus.Harness.Freehand{}} = Harness.lookup("freehand", acknowledge_trusted: true)
      assert {:ok, h} = Harness.lookup("freehand", acknowledge_trusted: true)
      Harness.close_all([h])
    end

    test "register, lookup, replace, unregister; another api is refused" do
      assert :ok = Harness.register("spy-x", 1, fn cfg -> {:ok, spy(name: cfg || "spy")} end)
      assert %{name: "spy-x", api: 1} in Harness.list()
      assert {:ok, %Spy{name: "cfgd"}} = Harness.lookup("spy-x", "cfgd")
      assert :ok = Harness.register("spy-x", 1, fn _ -> {:ok, spy(name: "replaced")} end)
      assert {:ok, %Spy{name: "replaced"}} = Harness.lookup("spy-x")
      assert :ok = Harness.unregister("spy-x")
      assert {:error, %UnknownHarnessError{name: "spy-x"}} = Harness.lookup("spy-x")

      assert {:error, %HarnessApiError{name: "old", got: 0, want: 1} = e} = Harness.register("old", 0, fn _ -> :x end)
      assert Exception.message(e) =~ "harnessApi 0"
    end

    test "an unknown harness fails at creation, naming it" do
      e = assert_raise UnknownHarnessError, fn -> Client.create(base_url: "http://x", harness_name: "nope") end
      assert e.name == "nope" and e.registered != []
      assert Exception.message(e) =~ "\"nope\""
    end

    test "harness_name resolves from the registry; a failing factory raises" do
      Harness.register("spy-named", 1, fn cfg -> {:ok, spy(name: cfg)} end)
      on_exit(fn -> Harness.unregister("spy-named") end)
      c = Client.create(base_url: "http://x", model: "m", system_prompt: "host", harness_name: "spy-named", harness_config: "named")
      assert c.system_prompt == "host|named"
      assert [%Spy{name: "named"}] = c.harnesses

      Harness.register("spy-bad", 1, fn _ -> {:error, "no way"} end)
      on_exit(fn -> Harness.unregister("spy-bad") end)
      assert_raise ArgumentError, ~r/no way/, fn -> Client.create(base_url: "http://x", harness_name: "spy-bad") end
    end
  end

  describe "chain_hooks" do
    test "nothing, one, and composed sets" do
      assert Harness.chain_hooks([]) == nil
      assert Harness.chain_hooks([nil, %{}, nil]) == nil
      one = %{before_llm: fn _ -> nil end}
      assert Harness.chain_hooks([nil, one]) == one
    end

    test "before_llm runs in order, each seeing the previous rewrite; an error aborts" do
      a = %{before_llm: fn ev -> %{messages: ev.messages ++ ["a"]} end}
      b = %{before_llm: fn ev -> %{messages: ev.messages ++ ["b"], model: "m2"} end}
      c = %{before_llm: fn _ -> nil end}
      %{before_llm: f} = Harness.chain_hooks([a, b, c])
      assert %{messages: ["x", "a", "b"], model: "m2"} = f.(%{messages: ["x"], tools: nil, model: "m", turn: 0})

      e = %{before_llm: fn _ -> {:error, :nope} end}
      %{before_llm: g} = Harness.chain_hooks([a, e, b])
      assert {:error, :nope} = g.(%{messages: [], tools: nil, model: "m", turn: 0})
      %{before_llm: h} = Harness.chain_hooks([c, c])
      assert h.(%{messages: [], tools: nil, model: "m", turn: 0}) == nil
    end

    test "before_tool: args rewrite chains, a result short-circuits; after_tool rewrites chain" do
      denied = %ToolResult{output: "denied", is_error: true}
      a = %{before_tool: fn ev -> %{args: Map.put(ev.args, "a", 1)} end, after_tool: fn ev -> %{result: %{ev.result | output: ev.result.output <> "+a"}} end}
      b = %{before_tool: fn ev -> if ev.args["a"] == 1, do: %{result: denied} end, after_tool: fn ev -> %{result: %{ev.result | output: ev.result.output <> "+b"}} end}
      never = %{before_tool: fn _ -> raise "must not run" end}
      %{before_tool: bt, after_tool: at} = Harness.chain_hooks([a, b, never])
      assert %{result: ^denied, args: %{"a" => 1}} = bt.(%{name: "t", args: %{}, id: "1"})
      assert %{result: %ToolResult{output: "r+a+b"}} = at.(%{name: "t", args: %{}, id: "1", result: %ToolResult{output: "r"}})
      %{before_tool: only_args} = Harness.chain_hooks([a, %{before_tool: fn _ -> nil end}])
      assert %{args: %{"a" => 1}} = only_args.(%{name: "t", args: %{}, id: "1"})
      assert only_args.(%{name: "t", args: %{}, id: "1"}) |> Map.has_key?(:result) == false
      assert Harness.chain_hooks([%{before_tool: fn _ -> nil end}, %{before_tool: fn _ -> nil end}]).before_tool.(%{name: "t", args: %{}}) == nil
      %{after_tool: na} = Harness.chain_hooks([%{after_tool: fn _ -> nil end}, %{after_tool: fn _ -> nil end}])
      assert na.(%{result: 1}) == nil
    end

    test "after_llm all run; after_round injections concatenate; an error aborts" do
      {:ok, n} = Agent.start_link(fn -> 0 end)
      al = %{after_llm: fn _ -> Agent.update(n, &(&1 + 1)) end}
      %{after_llm: f} = Harness.chain_hooks([al, al])
      assert f.(%{}) == :ok
      assert Agent.get(n, & &1) == 2

      ar1 = %{after_round: fn _ -> %{inject: ["one"]} end}
      ar2 = %{after_round: fn _ -> %{inject: ["two"]} end}
      skip = %{after_round: fn _ -> nil end}
      %{after_round: r} = Harness.chain_hooks([ar1, skip, ar2])
      assert %{inject: ["one", "two"]} = r.(%{})
      %{after_round: r2} = Harness.chain_hooks([ar1, %{after_round: fn _ -> {:error, :x} end}])
      assert {:error, :x} = r2.(%{})
      %{after_round: r3} = Harness.chain_hooks([skip, skip])
      assert r3.(%{}) == nil
    end
  end

  describe "applying a harness" do
    test "no harness is byte-identical: same request, same toolkit object" do
      tk = toolkit([tool("t", fn _, _ -> "ok" end)])
      {g1, reqs1} = scripted([fn _ -> call("c1", "t", %{}) end])
      {g2, reqs2} = scripted([fn _ -> call("c1", "t", %{}) end])
      c1 = client(g1, system_prompt: "host")
      c2 = client(g2, system_prompt: "host", harness: nil)
      assert c1.harnesses == [] and c2.harnesses == []
      assert Harness.tools(c1, tk) === tk
      assert Harness.tools(c1, nil) === nil
      r1 = Client.run(c1, "go", tk)
      r2 = Client.run(c2, "go", tk)
      assert reqs1.() == reqs2.()
      assert r1.text == r2.text and r1.messages == r2.messages
      assert Client.close(c1) == :ok
    end

    test "with_harness: tools added, prompt appended, hooks chained host first; receiver untouched" do
      h = spy()
      {gen, reqs} = scripted([fn _ -> call("c1", "from_spy", %{}) end])
      {:ok, host_log} = Agent.start_link(fn -> [] end)
      host = %{before_llm: fn _ -> Agent.update(host_log, &[:host | &1]) && nil end}
      base = client(gen, system_prompt: "host", hooks: host)
      layered = Client.with_harness(base, h)

      assert base.harnesses == [] and base.system_prompt == "host"
      assert layered.system_prompt == "host|spy"
      assert Client.with_harness(base, nil) === base

      res = Client.run(layered, "go", toolkit([tool("t", fn _, _ -> "x" end)]))
      assert res.status == "done"
      [first | _] = reqs.()
      assert hd(first.messages)["content"] == "host|spy"
      assert Enum.sort(tool_names(first)) == ["from_spy", "t"]
      assert [%{} | _] = reqs.()
      assert Enum.at(reqs.(), 1) |> tool_outputs() == ["hello from spy"]
      assert Agent.get(host_log, & &1) |> length() == 2
      assert {:before_llm, "spy"} in events(h)
    end

    test "layered harnesses apply in call order; close closes all and returns the first error" do
      a = spy(name: "a")
      b = spy(name: "bad")
      {gen, _} = scripted([])
      c = client(gen, system_prompt: "p") |> Client.with_harness(a) |> Client.with_harness(b)
      assert c.system_prompt == "p|a|bad"
      Client.run(c, "go", nil)
      assert {:tools, "a"} in events(a) and {:tools, "bad"} in events(b)
      assert {:error, :boom} = Harness.close_all(c.harnesses)
      assert {:close, "a"} in events(a)
      assert Client.close(client(gen)) == :ok
    end

    test "overrides: compaction and stop recovery off, suggested max_turns only when the host set none, metrics chained" do
      {:ok, seen} = Agent.start_link(fn -> [] end)
      host_metric = fn ev -> Agent.update(seen, &[{:host, ev.event} | &1]) end
      mine = fn ev -> Agent.update(seen, &[{:mine, ev.event} | &1]) end
      ov = %{disable_compaction: true, disable_stop_recovery: true, max_turns: 7, on_metric: mine}
      compact = fn _ -> nil end

      c = Client.create(base_url: "http://x", model: "m", compact_on_overflow: compact, stop_recovery: true, on_metric: host_metric, harness: spy(overrides: ov))
      assert c.compact_on_overflow == nil and c.stop_recovery == false and c.max_turns == 7
      c.on_metric.(%{event: "llm"})
      assert Agent.get(seen, &Enum.reverse/1) == [host: "llm", mine: "llm"]

      host_set = Client.create(base_url: "http://x", model: "m", max_turns: 3, harness: spy(overrides: ov))
      assert host_set.max_turns == 3

      no_ov = Client.create(base_url: "http://x", model: "m", compact_on_overflow: compact, stop_recovery: true, harness: spy(overrides: nil))
      assert no_ov.compact_on_overflow == compact and no_ov.stop_recovery == true and no_ov.max_turns == 10

      only_mine = Client.create(base_url: "http://x", model: "m", harness: spy(overrides: %{on_metric: mine}))
      assert is_function(only_mine.on_metric, 1)
      only_mine.on_metric.(%{event: "run"})
      assert {:mine, "run"} in Agent.get(seen, & &1)
    end

    test "to_toolkit and map_tools accept lists, maps, toolkits and nil" do
      t = tool("a", fn _, _ -> "1" end)
      assert %Toolkit{tools: []} = Harness.to_toolkit(nil)
      assert %Toolkit{tools: [^t]} = Harness.to_toolkit([t])
      assert %Toolkit{tools: [^t], prompt: "p"} = Harness.to_toolkit(%{tools: [t], prompt: "p"})
      assert %Toolkit{tools: []} = Harness.to_toolkit(:weird)
      tk = toolkit([t])
      assert Harness.to_toolkit(tk) === tk
      assert %Toolkit{tools: [], by_name: by} = Harness.map_tools(tk, fn _ -> :drop end)
      assert by == %{}
      assert tk.tools == [t]
    end

    test "a harness whose tools/2 returns nil leaves the toolkit alone" do
      c = Client.create(base_url: "http://x", model: "m", harness: %NilHarness{})
      tk = toolkit([])
      assert Harness.tools(c, tk) === tk
    end
  end
end

defmodule Toolnexus.CovHarness do
  @moduledoc false
  @behaviour Toolnexus.Harness
  defstruct [:rej]
  def tools(_h, tk), do: tk
  def prompt(_h, s), do: s
  def hooks(_h), do: %{}
  def client_overrides(%{rej: rej}), do: %{on_rejected: rej, on_metric: fn _ -> :ok end}
  def close(_h), do: :ok
end

defmodule Toolnexus.FreehandCoverage3Test do
  use ExUnit.Case, async: false
  import Toolnexus.TestHarnessHelpers
  alias Toolnexus.Client
  alias Toolnexus.Harness.Freehand.{Attach, Bash, ContextBlock, Items}
  alias Toolnexus.Harness.Shell

  test "Attach.blob_ext and Items numeric parts" do
    assert Attach.blob_ext("image/gif") == "gif"
    assert Attach.blob_ext("image/webp") == "webp"
    assert Attach.blob_ext("text/plain") == "txt"
    assert Attach.blob_ext("application/pdf") == "pdf"
    assert Attach.blob_ext("audio/wav") == "wav"
    assert {:ok, [%{"parts" => [%{"bytes" => 5}]}]} = Items.normalize([%{"role" => "user", "parts" => [%{"type" => "image", "bytes" => 5}]}])
    assert {:error, _} = Items.normalize([%{"role" => "user", "parts" => [nil]}])
  end

  test "a shell that cannot start in its directory is a failed exec, not a crash" do
    assert Shell.run([System.tmp_dir!(), "-c"], "true", nil, 5) =~ "[exit:"
    assert %{code: -1} = Bash.run([System.tmp_dir!(), "-c"], "true", nil, 1, [])
  end

  test "without git on PATH the context block has no git root" do
    path = System.get_env("PATH")
    System.put_env("PATH", "/nonexistent-bin-dir")

    try do
      assert ContextBlock.git_root(File.cwd!()) == ""
    after
      System.put_env("PATH", path)
    end
  end

  test "bridged calls: null fields, an after_tool hook that answers nothing, a saver with nothing to say" do
    alias Toolnexus.Harness.Freehand.Bridge
    t = %Toolnexus.Tool{name: "t", description: "d", source: "custom", input_schema: %{}, execute: fn _, _ -> %Toolnexus.ToolResult{output: "o", parts: [%Toolnexus.ContentPart{type: "image", mime_type: "image/png", data: "AA=="}]} end}
    base = Toolnexus.Toolkit.register(%Toolnexus.Toolkit{}, [t])
    run = %{set: Bridge.tool_set(base, [t]), parent: "p", owner: nil, info: nil, save: fn _ -> [] end}
    ctx = %{lookup: fn _ -> run end, closed?: fn -> false end, hooks: fn _ -> %{after_tool: fn _ -> nil end} end, seq: :atomics.new(1, [])}
    assert {_, "ok", "o"} = Bridge.dispatch(ctx, ~s({"op":"call","name":"t","parent":null,"run":null,"args":{}}))
    assert {_, "ok", "t - d\n"} = Bridge.dispatch(ctx, ~s({"op":"list","name":null}))
  end

  test "stacked harnesses: the first answer to a refused request wins; a toolkit-returning harness" do
    {:ok, n} = Agent.start_link(fn -> 0 end)

    transport = fn req ->
      case Agent.get_and_update(n, &{&1, &1 + 1}) do
        0 -> {:ok, %{status: 400, headers: %{}, body: "bad"}}
        _ -> {:ok, %{status: 200, headers: %{}, body: %{"choices" => [%{"message" => %{"role" => "assistant", "content" => "fine #{length(req.body["messages"])}"}}], "usage" => %{}}}}
      end
    end

    first = %Toolnexus.CovHarness{rej: fn ev -> %{send: ev.messages} end}
    second = %Toolnexus.CovHarness{rej: fn _ -> nil end}

    c =
      Client.create(base_url: "http://x", api_key: "k", model: "m", transport: transport, retries: 0)
      |> Client.with_harness(first)
      |> Client.with_harness(second)

    assert Client.run(c, "go", toolkit([])).text =~ "fine"

    # nothing answers => the original error surfaces
    Agent.update(n, fn _ -> 0 end)
    c2 = Client.create(base_url: "http://x", api_key: "k", model: "m", transport: transport, retries: 0) |> Client.with_harness(second)
    assert_raise Toolnexus.ProviderError, fn -> Client.run(c2, "go", toolkit([])) end
  end

  describe "tool calls on the wire" do
    defp wire_calls(calls, hooks \\ %{}) do
      {:ok, n} = Agent.start_link(fn -> 0 end)

      transport = fn _req ->
        msg =
          case Agent.get_and_update(n, &{&1, &1 + 1}) do
            0 -> %{"role" => "assistant", "content" => nil, "tool_calls" => calls}
            _ -> %{"role" => "assistant", "content" => "done"}
          end

        {:ok, %{status: 200, headers: %{}, body: %{"choices" => [%{"message" => msg}], "usage" => %{}}}}
      end

      c = Client.create(base_url: "http://x", api_key: "k", model: "m", transport: transport, hooks: hooks)
      Client.run(c, "go", toolkit([tool("t", fn a, _ -> "ran " <> inspect(a) end)]))
    end

    test "arguments that are missing, already decoded or not JSON objects" do
      for args <- [nil, %{"x" => "1"}, "[1]", "{broken"] do
        res = wire_calls([%{"id" => "c1", "type" => "function", "function" => %{"name" => "t", "arguments" => args}}])
        assert res.text == "done"
      end
    end

    test "an unknown tool and an after_tool hook that answers nothing" do
      res = wire_calls([%{"id" => "c1", "type" => "function", "function" => %{"name" => "ghost", "arguments" => "{}"}}], %{after_tool: fn _ -> nil end})
      assert res.text == "done"
      assert hd(res.tool_calls).output =~ "ghost"
      res2 = wire_calls([%{"id" => "c1", "type" => "function", "function" => %{"name" => "t", "arguments" => "{}"}}], %{after_tool: fn _ -> :ignored end})
      assert hd(res2.tool_calls).output =~ "ran"
    end

    test "an in-process answer with no arguments, and a body_transform that answers nothing usable" do
      {gen, _} = scripted([fn _ -> %{tool_calls: [%{id: "c1", name: "t"}]} end])
      c = Client.create_in_process(model: "m", generate: gen, body_transform: fn _ -> :nope end)
      assert Client.run(c, "go", toolkit([tool("t", fn a, _ -> "ran " <> inspect(a) end)])).text == "done"
    end
  end

  describe "anthropic tool calls" do
    test "an unknown tool, an after_tool that answers nothing, input that is missing or not an object" do
      for input <- [%{}, nil, 5, "text"] do
        {:ok, n} = Agent.start_link(fn -> 0 end)

        transport = fn _ ->
          body =
            case Agent.get_and_update(n, &{&1, &1 + 1}) do
              0 -> %{"content" => [%{"type" => "tool_use", "id" => "u1", "name" => "ghost", "input" => input}, %{"type" => "tool_use", "id" => "u2", "name" => "t", "input" => input}], "stop_reason" => "tool_use", "usage" => %{"input_tokens" => 1, "output_tokens" => 1}}
              _ -> %{"content" => [%{"type" => "text", "text" => "done"}], "stop_reason" => "end_turn", "usage" => %{"input_tokens" => 1, "output_tokens" => 1}}
            end

          {:ok, %{status: 200, headers: %{}, body: body}}
        end

        c = Client.create(base_url: "http://x", api_key: "k", model: "m", style: "anthropic", transport: transport, hooks: %{after_tool: fn _ -> :ignored end})
        assert Client.run(c, "go", toolkit([tool("t", fn _, _ -> "ran" end)])).text == "done"
      end
    end
  end

  test "small helpers: kill_tree(nil), fixed-point extremes" do
    assert Shell.kill_tree(nil) == :ok
    assert is_binary(Toolnexus.Harness.Freehand.Fmt.fixed(1.0e22, 2))
    assert is_binary(Toolnexus.Harness.Freehand.Fmt.fixed(5.0e-324, 2))
    assert is_binary(Toolnexus.Harness.Freehand.Fmt.fixed(123_456_789.987654321, 3))
  end

  describe "verify" do
    defp run_verify(v) do
      {gen, _} = scripted([])
      c = Client.create_in_process(model: "m", generate: gen, verify: v, max_turns: 6)
      Client.run(c, "go", toolkit([]))
    end

    test "every answer shape of a verify function" do
      assert run_verify(fn _ -> {true, "fine"} end).verify.passed
      assert run_verify(fn _ -> true end).verify.passed
      refute run_verify(fn _ -> :weird end).verify.passed
      refute run_verify(fn _ -> false end).verify.passed
      refute run_verify(fn _ -> raise "verifier broke" end).verify.passed
      assert run_verify(fn _ -> throw(:nope) end).verify.output =~ "verify throw"
      assert_raise ArgumentError, ~r/:verify must be a function/, fn -> run_verify(5) end
    end
  end

  describe "translate" do
    defp ok_openai, do: fn _ -> {:ok, %{status: 200, headers: %{}, body: %{"choices" => [%{"message" => %{"role" => "assistant", "content" => "hi"}, "finish_reason" => "stop"}], "usage" => %{}}}} end
    defp ok_anthropic, do: fn _ -> {:ok, %{status: 200, headers: %{}, body: %{"content" => [%{"type" => "text", "text" => "hi"}], "stop_reason" => "end_turn", "usage" => %{"input_tokens" => 1, "output_tokens" => 1}}}} end

    test "toolkit, tool_choice, max_tokens and system reach each style's body" do
      {:ok, seen} = Agent.start_link(fn -> [] end)
      spy = fn inner -> fn req -> Agent.update(seen, &(&1 ++ [req.body])) && inner.(req) end end
      tk = toolkit([tool("t", fn _, _ -> "x" end)])
      msgs = [%{"role" => "user", "content" => "q"}]

      oa = Client.create(base_url: "http://x", api_key: "k", model: "m", style: "openai", transport: spy.(ok_openai()))
      assert %{} = Client.translate(oa, msgs, toolkit: tk, tool_choice: "auto", max_tokens: 7)
      an = Client.create(base_url: "http://x", api_key: "k", model: "m", style: "anthropic", transport: spy.(ok_anthropic()), system_prompt: "CLIENT SYSTEM")
      assert %{} = Client.translate(an, msgs, toolkit: tk, max_tokens: 9)
      assert %{} = Client.translate(an, msgs, system: "OPT SYSTEM")
      [b1, b2, b3] = Agent.get(seen, & &1)
      assert b1["tool_choice"] == "auto" and b1["max_tokens"] == 7 and length(b1["tools"]) == 1
      assert b2["max_tokens"] == 9 and b2["system"] =~ "CLIENT SYSTEM" and length(b2["tools"]) == 1
      assert b3["system"] =~ "OPT SYSTEM"
    end
  end
end

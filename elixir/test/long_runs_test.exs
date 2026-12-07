defmodule Toolnexus.LongRunsTest do
  @moduledoc """
  SPEC 8E long autonomous runs: verify-and-retry, resume after a limit stop (turn-atomic
  stored history), cache_hit_share on the "llm" metric event, and a stable system+tools
  prefix under compaction. Hermetic: an injected transport answers every request.
  """
  use ExUnit.Case, async: false

  alias Toolnexus.Agents.Compaction
  alias Toolnexus.Client
  alias Toolnexus.Client.InMemoryConversationStore

  # ---- scripted wire ------------------------------------------------------------

  # script: list of response specs consumed in order (the last one repeats).
  defp start_script(script), do: elem(Agent.start_link(fn -> {script, []} end), 1)

  defp requests(agent), do: Agent.get(agent, fn {_, reqs} -> Enum.reverse(reqs) end)

  defp transport(agent, style, stream?) do
    fn req ->
      spec =
        Agent.get_and_update(agent, fn {script, reqs} ->
          case script do
            [one] -> {one, {script, [req.body | reqs]}}
            [h | t] -> {h, {t, [req.body | reqs]}}
          end
        end)

      {:ok, %{status: 200, headers: %{}, body: render(style, stream?, spec)}}
    end
  end

  # spec: {:text, "t"} | {:text, "t", usage} | {:tool, id, name}
  defp render("openai", false, {:text, t}), do: render("openai", false, {:text, t, nil})

  defp render("openai", false, {:text, t, usage}) do
    b = %{
      "choices" => [
        %{"message" => %{"role" => "assistant", "content" => t}, "finish_reason" => "stop"}
      ]
    }

    if usage, do: Map.put(b, "usage", usage), else: b
  end

  defp render("openai", false, {:tool, id, name}) do
    %{
      "choices" => [
        %{
          "message" => %{
            "role" => "assistant",
            "content" => nil,
            "tool_calls" => [
              %{
                "id" => id,
                "type" => "function",
                "function" => %{"name" => name, "arguments" => "{}"}
              }
            ]
          },
          "finish_reason" => "tool_calls"
        }
      ]
    }
  end

  defp render("anthropic", false, {:text, t}), do: render("anthropic", false, {:text, t, nil})

  defp render("anthropic", false, {:text, t, usage}) do
    b = %{"content" => [%{"type" => "text", "text" => t}], "stop_reason" => "end_turn"}
    if usage, do: Map.put(b, "usage", usage), else: b
  end

  defp render("anthropic", false, {:tool, id, name}) do
    %{
      "content" => [%{"type" => "tool_use", "id" => id, "name" => name, "input" => %{}}],
      "stop_reason" => "tool_use"
    }
  end

  defp render("openai", true, {:text, t}) do
    sse([
      ~s({"choices":[{"delta":{"content":#{Jason.encode!(t)}},"finish_reason":"stop"}]}),
      "[DONE]"
    ])
  end

  defp render("openai", true, {:tool, id, name}) do
    sse([
      ~s({"choices":[{"delta":{"tool_calls":[{"index":0,"id":"#{id}","function":{"name":"#{name}","arguments":"{}"}}]}}]}),
      "[DONE]"
    ])
  end

  defp render("anthropic", true, {:text, t}) do
    sse([
      ~s({"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}),
      ~s({"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":#{Jason.encode!(t)}}}),
      ~s({"type":"message_delta","delta":{"stop_reason":"end_turn"}})
    ])
  end

  defp render("anthropic", true, {:tool, id, name}) do
    sse([
      ~s({"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"#{id}","name":"#{name}"}}),
      ~s({"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}),
      ~s({"type":"message_delta","delta":{"stop_reason":"tool_use"}})
    ])
  end

  defp sse(payloads), do: Enum.map_join(payloads, "\n\n", &("data: " <> &1))

  defp client(style, agent, opts \\ [], stream? \\ false) do
    Client.create(
      [
        base_url: "http://transport.invalid",
        style: style,
        model: "m",
        api_key: "YOUR_KEY_HERE",
        transport: transport(agent, style, stream?),
        retries: 0
      ] ++ opts
    )
  end

  defp tool(name, fun \\ fn _ -> "ok" end) do
    Toolnexus.Native.define_tool(
      name: name,
      description: name,
      input_schema: %{"type" => "object", "properties" => %{}},
      execute: fun
    )
  end

  defp stream_result(c, prompt, tk, opts \\ []) do
    c
    |> Client.stream(prompt, tk, opts)
    |> Enum.reduce(nil, fn
      %{type: "done", result: r}, _ -> r
      _, acc -> acc
    end)
  end

  # a verify fn that fails n times then passes; records the calls
  defp flaky_verify(fail_n) do
    {:ok, calls} = Agent.start_link(fn -> [] end)

    f = fn ev ->
      n = Agent.get_and_update(calls, fn l -> {length(l), l ++ [ev]} end)
      if n < fail_n, do: %{ok: false, output: "fix #{n + 1}"}, else: %{ok: true, output: "good"}
    end

    {f, calls}
  end

  defp go(c, prompt, tk, true), do: stream_result(c, prompt, tk)
  defp go(c, prompt, tk, false), do: Client.run(c, prompt, tk)

  # ---- 1. verify ----------------------------------------------------------------

  for style <- ["openai", "anthropic"], stream? <- [false, true] do
    @style style
    @stream stream?
    tag = "#{style}#{if stream?, do: " stream", else: ""}"

    test "#{tag}: verify fails once, retry message is a plain user message, then passes" do
      agent = start_script([{:text, "draft"}, {:text, "final"}])
      {f, calls} = flaky_verify(1)
      c = client(@style, agent, [verify: f], @stream)

      r = go(c, "task", [], @stream)
      assert r.status == "done"
      assert r.text == "final"
      assert r.limit == nil
      assert r.verify == %{passed: true, retries: 1, output: "good"}
      assert %{"role" => "user", "content" => "fix 1"} in r.messages
      [e1, e2] = Agent.get(calls, & &1)
      assert e1.text == "draft" and e1.turn == 0 and is_list(e1.messages)
      assert e2.text == "final" and e2.turn == 1
      # the second request carried the verify message
      assert length(requests(agent)) == 2
    end

    test "#{tag}: retries exhausted is incomplete/verify and resumable, never a silent done" do
      agent = start_script([{:text, "nope"}])
      {f, _} = flaky_verify(100)
      c = client(@style, agent, [verify: f, max_verify_retries: 2, max_turns: 10], @stream)

      r = go(c, "task", [], @stream)
      assert r.status == "incomplete"
      assert r.limit == "verify"
      assert r.resumable == true
      assert r.verify.passed == false
      assert r.verify.retries == 2
      assert length(requests(agent)) == 3
    end

    test "#{tag}: verify runs on the last allowed turn (no turn left => incomplete/verify)" do
      {f, calls} = flaky_verify(100)
      agent = start_script([{:text, "x"}])
      c = client(@style, agent, [verify: f, max_turns: 1], @stream)
      r = go(c, "task", [], @stream)
      assert {r.status, r.limit, r.verify.retries} == {"incomplete", "verify", 0}
      assert length(Agent.get(calls, & &1)) == 1

      {g, _} = flaky_verify(0)
      agent = start_script([{:text, "x"}])
      c = client(@style, agent, [verify: g, max_turns: 1], @stream)
      r = go(c, "task", [], @stream)
      assert {r.status, r.verify.passed} == {"done", true}
    end
  end

  test "a verify that raises counts as ok:false with the error text as output" do
    agent = start_script([{:text, "a"}, {:text, "b"}])

    {:ok, n} = Agent.start_link(fn -> 0 end)

    f = fn _ ->
      if Agent.get_and_update(n, &{&1, &1 + 1}) == 0,
        do: raise("boom"),
        else: %{ok: true, output: ""}
    end

    r = Client.run(client("openai", agent, verify: f), "go", [])
    assert r.status == "done"
    assert %{"role" => "user", "content" => "boom"} in r.messages
    assert r.verify.retries == 1
  end

  test "verify absent: result is byte-identical (no verify, done, not resumable)" do
    for style <- ["openai", "anthropic"] do
      agent = start_script([{:text, "hi"}])
      r = Client.run(client(style, agent), "go", [])
      assert r.status == "done"
      assert r.verify == nil
      assert r.limit == nil
      assert r.resumable == false
      assert r.conversation_id == ""
      assert length(r.messages) == if(style == "openai", do: 2, else: 2)
      refute Enum.any?(requests(agent), &Map.has_key?(&1, "verify"))
    end
  end

  # ---- 2. resume + turn-atomic history ---------------------------------------------

  for style <- ["openai", "anthropic"] do
    @style style

    test "#{style}: a max_turns stop persists history; ask with the same id resumes" do
      agent = start_script([{:tool, "c1", "echo"}, {:text, "all done"}])
      store = InMemoryConversationStore.new()
      c = client(@style, agent, store: store, max_turns: 1)
      {:ok, tk} = Toolnexus.create_toolkit(builtins: false, extra_tools: [tool("echo")])

      r1 = Client.ask(c, "start", tk, id: "conv")
      assert r1.status == "incomplete"
      assert r1.limit == "maxTurns"
      assert r1.resumable == true
      assert r1.conversation_id == "conv"
      stored = InMemoryConversationStore.get(store, "conv")
      assert stored == r1.messages
      assert atomic?(stored)

      r2 = Client.ask(c, "continue", tk, id: "conv")
      assert r2.status == "done"
      assert r2.resumable == false
      assert r2.conversation_id == "conv"
      assert r2.text == "all done"
      # the second request carried the first run's history
      [_, req2] = requests(agent)
      assert inspect(req2) =~ "start"
      assert inspect(req2) =~ "c1"
    end

    test "#{style}: stream with an id reports conversation_id and resumable" do
      agent = start_script([{:tool, "c1", "echo"}])
      c = client(@style, agent, [max_turns: 1], true)
      {:ok, tk} = Toolnexus.create_toolkit(builtins: false, extra_tools: [tool("echo")])
      r = stream_result(c, "go", tk, id: "sid")
      assert {r.status, r.resumable, r.conversation_id} == {"incomplete", true, "sid"}
      assert atomic?(InMemoryConversationStore.get(c.store, "sid"))
    end

    test "#{style}: a turn cancelled mid-tool never stores a tool call without its results" do
      me = self()
      agent = start_script([{:tool, "c1", "slow"}])
      store = InMemoryConversationStore.new()
      c = client(@style, agent, store: store)

      slow =
        tool("slow", fn _ ->
          send(me, :slow_started)
          Process.sleep(:infinity)
        end)

      {:ok, tk} = Toolnexus.create_toolkit(builtins: false, extra_tools: [slow])
      {pid, mon} = spawn_monitor(fn -> Client.ask(c, "go", tk, id: "t") end)
      assert_receive :slow_started, 2_000
      Process.sleep(100)
      Process.exit(pid, :shutdown)
      assert_receive {:DOWN, ^mon, :process, ^pid, :shutdown}

      stored = await_saved(store, "t")
      assert atomic?(stored)
      assert Enum.any?(stored, &(inspect(&1) =~ "interrupted"))
    end

    test "#{style}: a provider failure after a tool round leaves a complete transcript" do
      {:ok, n} = Agent.start_link(fn -> 0 end)
      store = InMemoryConversationStore.new()

      t = fn _ ->
        case Agent.get_and_update(n, &{&1, &1 + 1}) do
          0 ->
            {:ok,
             %{status: 200, headers: %{}, body: render(@style, false, {:tool, "c1", "echo"})}}

          _ ->
            {:ok, %{status: 401, headers: %{}, body: %{"error" => "bad"}}}
        end
      end

      c =
        Client.create(
          base_url: "http://transport.invalid",
          style: @style,
          model: "m",
          api_key: "k",
          transport: t,
          store: store,
          retries: 0
        )

      {:ok, tk} = Toolnexus.create_toolkit(builtins: false, extra_tools: [tool("echo")])
      assert_raise Toolnexus.ProviderError, fn -> Client.ask(c, "go", tk, id: "f") end
      stored = InMemoryConversationStore.get(store, "f")
      assert atomic?(stored)
      assert Enum.any?(stored, &(inspect(&1) =~ "c1"))
    end
  end

  defp await_saved(store, id, tries \\ 100) do
    case InMemoryConversationStore.get(store, id) do
      nil when tries > 0 ->
        Process.sleep(10)
        await_saved(store, id, tries - 1)

      msgs ->
        msgs
    end
  end

  # every assistant tool call (openai tool_calls / anthropic tool_use) has its result
  defp atomic?(msgs) do
    calls =
      Enum.flat_map(msgs, fn
        %{"role" => "assistant", "tool_calls" => cs} when is_list(cs) ->
          Enum.map(cs, & &1["id"])

        %{"role" => "assistant", "content" => cs} when is_list(cs) ->
          for %{"type" => "tool_use", "id" => id} <- cs, do: id

        _ ->
          []
      end)

    results =
      Enum.flat_map(msgs, fn
        %{"role" => "tool", "tool_call_id" => id} ->
          [id]

        %{"role" => "user", "content" => cs} when is_list(cs) ->
          for %{"type" => "tool_result", "tool_use_id" => id} <- cs, do: id

        _ ->
          []
      end)

    Enum.all?(calls, &(&1 in results))
  end

  test "atomic?/1 detects a stored call without its result (the checker itself)" do
    refute atomic?([
             %{"role" => "assistant", "tool_calls" => [%{"id" => "x"}]},
             %{"role" => "user", "content" => "next"}
           ])
  end

  # ---- 3. cache_hit_share ----------------------------------------------------------

  defp llm_events(style, usage) do
    {:ok, evs} = Agent.start_link(fn -> [] end)
    agent = start_script([{:text, "hi", usage}])

    c =
      client(style, agent,
        on_metric: fn ev -> if ev.event == "llm", do: Agent.update(evs, &(&1 ++ [ev])) end
      )

    Client.run(c, "x", [])
    Agent.get(evs, & &1)
  end

  test "cache_hit_share: anthropic total input = prompt + read + write" do
    [ev] =
      llm_events("anthropic", %{
        "input_tokens" => 100,
        "output_tokens" => 5,
        "cache_read_input_tokens" => 800,
        "cache_creation_input_tokens" => 100
      })

    assert_in_delta ev.cache_hit_share, 0.8, 1.0e-9
  end

  test "cache_hit_share: openai prompt_tokens already includes the cached part" do
    [ev] =
      llm_events("openai", %{
        "prompt_tokens" => 1000,
        "completion_tokens" => 5,
        "total_tokens" => 1005,
        "prompt_tokens_details" => %{"cached_tokens" => 900}
      })

    assert_in_delta ev.cache_hit_share, 0.9, 1.0e-9
  end

  test "cache_hit_share is 0.0 when there is no cache data, and on a failed call" do
    [ev] = llm_events("openai", %{"prompt_tokens" => 10, "completion_tokens" => 1})
    assert ev.cache_hit_share == 0.0
    [ev] = llm_events("anthropic", nil)
    assert ev.cache_hit_share == 0.0
  end

  # ---- 4. compaction keeps the system + tools prefix byte-identical -----------------

  test "compaction rewrites only the history: system prompt and tools stay byte-identical" do
    agent =
      start_script([
        {:tool, "c1", "echo"},
        {:tool, "c2", "echo"},
        {:tool, "c3", "echo"},
        {:text, "done"}
      ])

    compactor =
      Compaction.compactor(
        max_tokens: 60,
        keep_tail: 20,
        summarize: fn _older -> "earlier work" end
      )

    c =
      client("openai", agent,
        system_prompt: "You are a stable system prompt.",
        hooks: %{before_llm: compactor}
      )

    {:ok, tk} =
      Toolnexus.create_toolkit(
        builtins: false,
        extra_tools: [tool("echo", fn _ -> String.duplicate("x", 400) end)]
      )

    r = Client.run(c, "do it", tk)
    assert r.status == "done"

    reqs = requests(agent)
    assert length(reqs) == 4
    assert Enum.any?(reqs, &(inspect(&1["messages"]) =~ "Summary of earlier conversation"))
    [first | _] = reqs
    prefix = fn req -> {hd(req["messages"]), Jason.encode!(req["tools"])} end

    for req <- reqs do
      assert prefix.(req) == prefix.(first)
    end

    assert hd(first["messages"]) == %{
             "role" => "system",
             "content" => "You are a stable system prompt."
           }
  end
end

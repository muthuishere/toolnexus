defmodule Toolnexus.MetricCacheTokensTest do
  @moduledoc """
  Issue #261 item 1 — the "llm" metric event and the Prometheus registry carry per-call
  prompt-cache tokens. prompt_tokens stays provider-reported (anthropic EXCLUDES cache
  tokens, openai INCLUDES the cached part). Cache series render only when > 0.
  """
  use ExUnit.Case, async: true

  alias Toolnexus.{Client, Native}

  defp data(m), do: "data: " <> Jason.encode!(m) <> "\n\n"

  defp make_client(style, body_fun) do
    {:ok, events} = Agent.start_link(fn -> [] end)
    {:ok, n} = Agent.start_link(fn -> 0 end)

    transport = fn _req ->
      i = Agent.get_and_update(n, fn i -> {i, i + 1} end)
      {:ok, %{status: 200, headers: %{}, body: body_fun.(i)}}
    end

    client =
      Client.create(
        base_url: "http://fake.invalid",
        style: style,
        model: "m",
        api_key: "YOUR_KEY_HERE",
        transport: transport,
        on_metric: fn ev -> if ev.event == "llm", do: Agent.update(events, &(&1 ++ [ev])) end
      )

    {client, events}
  end

  defp echo do
    Native.define_tool(
      name: "echo",
      description: "echo",
      input_schema: %{"type" => "object", "properties" => %{}},
      execute: fn _ -> "ok" end
    )
  end

  test "anthropic: cache read/write on the event and in Prometheus" do
    {client, events} =
      make_client("anthropic", fn _ ->
        %{
          "content" => [%{"type" => "text", "text" => "hi"}],
          "stop_reason" => "end_turn",
          "usage" => %{
            "input_tokens" => 100,
            "output_tokens" => 5,
            "cache_read_input_tokens" => 900,
            "cache_creation_input_tokens" => 40
          }
        }
      end)

    Client.run(client, "x", [])
    [ev] = Agent.get(events, & &1)
    assert ev.prompt_tokens == 100
    assert ev.cache_read_tokens == 900
    assert ev.cache_write_tokens == 40
    prom = Client.metrics(client)
    assert prom =~ ~s(type="cache_read"} 900)
    assert prom =~ ~s(type="cache_write"} 40)
  end

  test "openai: cached_tokens is cache_read, prompt_tokens keeps the cached part" do
    {client, events} =
      make_client("openai", fn _ ->
        %{
          "choices" => [
            %{"message" => %{"role" => "assistant", "content" => "hi"}, "finish_reason" => "stop"}
          ],
          "usage" => %{
            "prompt_tokens" => 1000,
            "completion_tokens" => 5,
            "total_tokens" => 1005,
            "prompt_tokens_details" => %{"cached_tokens" => 900}
          }
        }
      end)

    Client.run(client, "x", [])
    [ev] = Agent.get(events, & &1)
    assert ev.prompt_tokens == 1000
    assert ev.cache_read_tokens == 900
    assert ev.cache_write_tokens == 0
    refute Client.metrics(client) =~ ~s(type="cache_write")
  end

  test "no cache data: zeros on the event and no cache_ text in Prometheus" do
    {client, events} =
      make_client("openai", fn _ ->
        %{
          "choices" => [
            %{"message" => %{"role" => "assistant", "content" => "hi"}, "finish_reason" => "stop"}
          ],
          "usage" => %{"prompt_tokens" => 10, "completion_tokens" => 2, "total_tokens" => 12}
        }
      end)

    Client.run(client, "x", [])
    [ev] = Agent.get(events, & &1)
    assert ev.cache_read_tokens == 0 and ev.cache_write_tokens == 0
    refute Client.metrics(client) =~ "cache_"
  end

  test "anthropic streaming: per-call delta across two turns" do
    turn = fn tool?, cache_read ->
      stop = if tool?, do: "tool_use", else: "end_turn"

      block =
        if tool? do
          [
            %{
              "type" => "content_block_start",
              "index" => 0,
              "content_block" => %{
                "type" => "tool_use",
                "id" => "t0",
                "name" => "echo",
                "input" => %{}
              }
            },
            %{
              "type" => "content_block_delta",
              "index" => 0,
              "delta" => %{"type" => "input_json_delta", "partial_json" => "{}"}
            },
            %{"type" => "content_block_stop", "index" => 0}
          ]
        else
          []
        end

      ([
         %{
           "type" => "message_start",
           "message" => %{
             "usage" => %{
               "input_tokens" => 10,
               "cache_read_input_tokens" => cache_read,
               "cache_creation_input_tokens" => 7
             }
           }
         }
       ] ++
         block ++
         [
           %{
             "type" => "message_delta",
             "delta" => %{"stop_reason" => stop},
             "usage" => %{"output_tokens" => 2}
           },
           %{"type" => "message_stop"}
         ])
      |> Enum.map_join(&data/1)
    end

    {client, events} =
      make_client("anthropic", fn i ->
        if i == 0, do: turn.(true, 900), else: turn.(false, 100)
      end)

    client |> Client.stream("go", [echo()]) |> Enum.to_list()
    evs = Agent.get(events, & &1)
    assert Enum.map(evs, & &1.cache_read_tokens) == [900, 100]
    assert Enum.map(evs, & &1.cache_write_tokens) == [7, 7]
    assert Client.metrics(client) =~ ~s(type="cache_read"} 1000)
  end
end

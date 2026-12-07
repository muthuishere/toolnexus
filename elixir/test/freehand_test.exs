defmodule Toolnexus.FreehandTest do
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  alias Toolnexus.{Client, Freehand, Toolkit}
  alias Toolnexus.TestScriptedLlm, as: M

  setup do
    Freehand.reset_warning()
    :ok
  end

  defp big_cmd, do: "head -c 4000 /dev/zero | tr '\\0' x"

  defp mk(steps, extra \\ []) do
    mock = M.start(steps)
    on_exit(fn -> M.stop(mock) end)

    {:ok, fh} =
      Freehand.create([client: M.client_opts(mock.url) ++ [max_turns: 10], acknowledge_trusted: true] ++ extra)

    {mock, fh}
  end

  test "exposes exactly bash + history and the tiny prompt" do
    {mock, fh} = mk([fn _ -> M.text("hi") end])
    assert Toolkit.tools(fh.toolkit) |> Enum.map(& &1.name) |> Enum.sort() == ["bash", "history"]
    res = Freehand.run(fh, "go")
    assert res.status == "done"
    [req] = M.reqs(mock)
    assert req["tools"] |> Enum.map(& &1["function"]["name"]) |> Enum.sort() == ["bash", "history"]
    [sys | _] = req["messages"]
    assert sys["role"] == "system" and sys["content"] == Freehand.prompt()

    bash = Enum.find(req["tools"], &(&1["function"]["name"] == "bash"))
    assert bash["function"]["parameters"]["required"] == ["command"]
    assert Map.keys(bash["function"]["parameters"]["properties"]) |> Enum.sort() == ["command", "timeout_seconds"]
  end

  test "trusted-mode warning prints once and acknowledge silences it" do
    err =
      capture_io(:stderr, fn ->
        {:ok, _} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"))
        {:ok, _} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"))
      end)

    assert err =~ "trusted mode"
    assert length(String.split(err, "trusted mode")) == 2

    Freehand.reset_warning()

    quiet =
      capture_io(:stderr, fn ->
        {:ok, _} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"), acknowledge_trusted: true)
      end)

    assert quiet == ""
  end

  test "bash runs, reports exit status, and a timeout kills it" do
    {_mock, fh} = mk([])
    bash = Toolkit.get(fh.toolkit, "bash")
    assert bash.execute.(%{"command" => "echo hello"}, nil).output == "hello\n"
    assert bash.execute.(%{"command" => "echo oops; exit 3"}, nil).output =~ "oops\n\n[exit: exit status 3]"
    t0 = System.monotonic_time(:millisecond)
    out = bash.execute.(%{"command" => "sleep 5", "timeout_seconds" => 0.3}, nil).output
    assert out =~ "[exit: signal: killed]"
    assert System.monotonic_time(:millisecond) - t0 < 3000
  end

  test "prune stubs old tool output, keeps prefix byte-identical, never orphans a result" do
    bash = fn id -> fn _ -> M.call(id, "bash", %{"command" => big_cmd()}) end end

    steps = [
      bash.("c1"),
      bash.("c2"),
      fn _ -> M.call("c3", "history", %{"prune" => true}) end,
      bash.("c4"),
      fn _ -> M.text("finished") end
    ]

    {mock, fh} = mk(steps)
    res = Freehand.run(fh, "work")
    assert res.status == "done" and res.text == "finished"
    reqs = M.reqs(mock)
    sizes = M.sizes(mock)
    assert length(reqs) == 5

    # prefix (system message + tool schemas) byte-identical on every request
    [r0 | rest] = reqs

    for r <- rest do
      assert hd(r["messages"]) == hd(r0["messages"])
      assert Jason.encode!(r["tools"]) == Jason.encode!(r0["tools"])
    end

    # nothing pruned before history ran: request 3 (index 2) carries both full outputs
    r3 = Enum.at(reqs, 2)
    assert r3["messages"] |> Enum.filter(&(&1["role"] == "tool")) |> Enum.all?(&(&1["content"] == String.duplicate("x", 4000)))

    # request 4 (index 3): older tool outputs stubbed, the last two messages untouched
    r4 = Enum.at(reqs, 3)
    tools4 = Enum.filter(r4["messages"], &(&1["role"] == "tool"))
    assert Enum.map(tools4, & &1["content"]) |> Enum.take(2) == ["[pruned by model]", "[pruned by model]"]
    assert List.last(tools4)["content"] == "ok: older tool output will be stubbed"
    assert Enum.at(sizes, 3) < Enum.at(sizes, 2)

    # request 5 (index 4): newest bash output (last msg) kept in full, old ones stubbed
    r5 = Enum.at(reqs, 4)
    assert List.last(r5["messages"])["content"] == String.duplicate("x", 4000)
    assert Enum.count(r5["messages"], &(&1["content"] == "[pruned by model]")) == 3

    # never orphan: every assistant tool_call id has a tool message with the same id, in every request
    for r <- reqs do
      msgs = r["messages"]
      call_ids = for m <- msgs, c <- m["tool_calls"] || [], do: c["id"]
      result_ids = for m <- msgs, m["role"] == "tool", do: m["tool_call_id"]
      done = Enum.filter(call_ids, &(&1 in result_ids))
      assert Enum.sort(result_ids) == Enum.sort(done)
    end
  end

  test "default client is unchanged: no hooks, no style prompt, same tools" do
    mock = M.start([fn _ -> M.text("hi") end])
    on_exit(fn -> M.stop(mock) end)
    {:ok, _} = Freehand.create(client: M.client_opts(mock.url), acknowledge_trusted: true)
    c = Client.create(M.client_opts(mock.url))
    assert c.hooks == %{}
    assert c.system_prompt in [nil, ""]
    tk = Toolnexus.create_toolkit!(builtins: false) |> Toolkit.register([M.tool("t", "d", %{}, fn _ -> "x" end)])
    res = Client.run(c, "go", tk)
    assert res.status == "done"
    [req] = M.reqs(mock)
    assert M.tool_names(req) == ["t"]
    refute Enum.any?(req["messages"], &(&1["role"] == "system" and is_binary(&1["content"]) and &1["content"] =~ "bash"))
  end
end

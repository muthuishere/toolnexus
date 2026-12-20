defmodule Toolnexus.FreehandTest do
  # The deprecated stand-alone client is a thin wrapper over the harness adapter (SPEC 8D, task 3.9).
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  alias Toolnexus.{Client, Freehand}
  alias Toolnexus.TestScriptedLlm, as: M

  setup do
    Freehand.reset_warning()
    :ok
  end

  defp mk(steps, extra \\ []) do
    mock = M.start(steps)
    on_exit(fn -> M.stop(mock) end)

    {:ok, fh} =
      Freehand.create([client: M.client_opts(mock.url) ++ [max_turns: 10], acknowledge_trusted: true] ++ extra)

    on_exit(fn -> Freehand.close(fh) end)
    {mock, fh}
  end

  test "offers bash and history over the adapter's pinned prompt" do
    {mock, fh} = mk([fn _ -> M.text("hi") end])
    res = Freehand.run(fh, "go")
    assert res.status == "done"
    [req] = M.reqs(mock)
    assert req["tools"] |> Enum.map(& &1["function"]["name"]) |> Enum.sort() == ["bash", "history"]
    [sys, ctx, prompt] = req["messages"]
    assert sys["role"] == "system"
    assert String.replace(sys["content"], ~r{\S+/transcript\.json}, "{transcript_path}") == Freehand.prompt()
    assert ctx["content"] =~ "Environment: cwd "
    assert prompt["content"] == "go"
  end

  test "create! returns the client and the prompt is the history variant" do
    mock = M.start([])
    on_exit(fn -> M.stop(mock) end)
    fh = Freehand.create!(client: M.client_opts(mock.url), acknowledge_trusted: true)
    assert %Freehand{} = fh
    assert Freehand.prompt() == Toolnexus.Harness.Freehand.system_prompt_with_history()
    Freehand.close(fh)
  end

  test "trusted-mode warning prints once and acknowledge silences it" do
    err =
      capture_io(:stderr, fn ->
        {:ok, a} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"))
        {:ok, b} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"))
        Freehand.close(a)
        Freehand.close(b)
      end)

    assert err =~ "trusted mode"
    assert length(String.split(err, "trusted mode")) == 2

    Freehand.reset_warning()

    quiet =
      capture_io(:stderr, fn ->
        {:ok, a} = Freehand.create(client: M.client_opts("http://127.0.0.1:1"), acknowledge_trusted: true)
        Freehand.close(a)
      end)

    assert quiet == ""
  end

  test "bash runs, reports its exit and elapsed time, and a timeout kills it" do
    steps = [
      fn _ -> M.call("c1", "bash", %{"command" => "echo oops; exit 3"}) end,
      fn _ -> M.call("c2", "bash", %{"command" => "sleep 5", "timeout_s" => 1}) end,
      fn _ -> M.text("done") end
    ]

    {mock, fh} = mk(steps)
    t0 = System.monotonic_time(:millisecond)
    assert Freehand.run(fh, "go").status == "done"
    assert System.monotonic_time(:millisecond) - t0 < 4000
    [_, r2, r3] = M.reqs(mock)
    tool = fn r -> r["messages"] |> Enum.filter(&(&1["role"] == "tool")) |> Enum.map(& &1["content"]) end
    assert hd(tool.(r2)) =~ ~r/^oops\n\n\[exit 3, \d+\.\ds\]$/
    assert List.last(tool.(r3)) == "[killed after 1s timeout]"
  end

  test "history prune stubs old tool output, never orphans a result" do
    cmd = "head -c 4000 /dev/zero | tr '\\0' x"
    bash = fn id -> fn _ -> M.call(id, "bash", %{"command" => cmd}) end end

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
    assert length(reqs) == 5

    # every request lists the same tools, and no tool call is ever left without its result
    [r0 | rest] = reqs
    for r <- rest, do: assert(Jason.encode!(r["tools"]) == Jason.encode!(r0["tools"]))

    for r <- reqs do
      msgs = r["messages"]
      call_ids = for m <- msgs, c <- m["tool_calls"] || [], do: c["id"]
      result_ids = for m <- msgs, m["role"] == "tool", do: m["tool_call_id"]
      assert Enum.sort(call_ids) == Enum.sort(result_ids)
    end

    # the old outputs are gone from the last request, the newest is kept
    last = List.last(reqs)
    tools = Enum.filter(last["messages"], &(&1["role"] == "tool"))
    assert length(tools) == 4
    assert Enum.count(tools, &String.contains?(&1["content"], String.duplicate("x", 4000))) < 4
  end

  test "default client is unchanged: no hooks, no style prompt, same tools" do
    mock = M.start([fn _ -> M.text("hi") end])
    on_exit(fn -> M.stop(mock) end)
    {:ok, fh} = Freehand.create(client: M.client_opts(mock.url), acknowledge_trusted: true)
    Freehand.close(fh)
    c = Client.create(M.client_opts(mock.url))
    assert c.hooks == %{}
    assert c.system_prompt in [nil, ""]
    tk = Toolnexus.create_toolkit!(builtins: false) |> Toolnexus.Toolkit.register([M.tool("t", "d", %{}, fn _ -> "x" end)])
    res = Client.run(c, "go", tk)
    assert res.status == "done"
    [req] = M.reqs(mock)
    assert M.tool_names(req) == ["t"]
    refute Enum.any?(req["messages"], &(&1["role"] == "system" and is_binary(&1["content"]) and &1["content"] =~ "bash"))
  end
end

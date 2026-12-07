defmodule Toolnexus.CodeModeTest do
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  alias Toolnexus.{Client, CodeMode, Toolkit}
  alias Toolnexus.TestScriptedLlm, as: M

  @moduletag skip: (if System.find_executable("node"), do: false, else: "node not installed")

  setup do
    CodeMode.reset_warning()
    :ok
  end

  defp add_tool,
    do:
      M.tool("add", "add two numbers", %{"a" => %{"type" => "number"}, "b" => %{"type" => "number"}}, fn a ->
        to_string(a["a"] + a["b"])
      end)

  defp inner(tools), do: Toolnexus.create_toolkit!(builtins: false) |> Toolkit.register(tools)

  defp mk(steps, tools \\ [add_tool()], extra \\ [], client_extra \\ []) do
    mock = M.start(steps)
    on_exit(fn -> M.stop(mock) end)

    {:ok, cm} =
      CodeMode.create(
        [tools: inner(tools), client: M.client_opts(mock.url) ++ [max_turns: 10] ++ client_extra, acknowledge_trusted: true] ++
          extra
      )

    {mock, cm}
  end

  defp tool_outputs(req), do: for(m <- req["messages"], m["role"] == "tool", do: m["content"])

  test "the model sees exactly REPL and Poll; real tool names go in the prompt" do
    {mock, cm} = mk([fn _ -> M.text("hi") end])
    assert Toolkit.tools(cm.front) |> Enum.map(& &1.name) |> Enum.sort() == ["Poll", "REPL"]
    assert CodeMode.run(cm, "go").status == "done"
    [req] = M.reqs(mock)
    assert req["tools"] |> Enum.map(& &1["function"]["name"]) |> Enum.sort() == ["Poll", "REPL"]
    repl = Enum.find(req["tools"], &(&1["function"]["name"] == "REPL"))
    assert repl["function"]["parameters"]["required"] == ["code"]
    assert repl["function"]["parameters"]["properties"] |> Map.keys() |> Enum.sort() == ["code", "detach"]
    assert hd(req["messages"])["content"] == CodeMode.prompt() <> "add"
  end

  test "trusted-mode warning prints once and acknowledge silences it" do
    mk = fn extra -> CodeMode.create([tools: inner([])] ++ extra) end

    err =
      capture_io(:stderr, fn ->
        {:ok, _} = mk.([])
        {:ok, _} = mk.([])
      end)

    assert err =~ "trusted mode"
    assert length(String.split(err, "trusted mode")) == 2
    CodeMode.reset_warning()
    assert capture_io(:stderr, fn -> {:ok, _} = mk.(acknowledge_trusted: true) end) == ""
  end

  test "missing runtime gives a clear error" do
    assert {:error, msg} = CodeMode.create(tools: inner([]), node: "definitely-not-a-node-binary", acknowledge_trusted: true)
    assert msg =~ "runtime" and msg =~ "definitely-not-a-node-binary" and msg =~ "not found"
    assert_raise ArgumentError, ~r/not found/, fn -> CodeMode.create!(tools: inner([]), node: "nope-nope", acknowledge_trusted: true) end
  end

  test "Promise.all fan-out through the toolkit RPC" do
    js = "const xs=await Promise.all([tools.add({a:1,b:2}),tools.add({a:10,b:20}),tools.add({a:100,b:200})]);log('sum',xs.join(','))"
    {mock, cm} = mk([fn _ -> M.call("c1", "REPL", %{"code" => js}) end, fn _ -> M.text("ok") end])
    assert CodeMode.run(cm, "go").status == "done"
    assert tool_outputs(Enum.at(M.reqs(mock), 1)) == ["sum 3,30,300"]
  end

  test "detach returns at once; Poll collects the output" do
    js = "await new Promise(r=>setTimeout(r,300));const x=await tools.add({a:100,b:200});log('detached sum',x)"

    steps = [
      fn _ -> M.call("c1", "REPL", %{"code" => js, "detach" => true}) end,
      fn _ -> M.call("c2", "Poll", %{}) end,
      fn _ -> M.call("c3", "Poll", %{}) end,
      fn _ -> M.text("ok") end
    ]

    {mock, cm} = mk(steps)
    t0 = System.monotonic_time(:millisecond)
    assert CodeMode.run(cm, "go").status == "done"
    [_, r2, r3, r4] = M.reqs(mock)
    assert tool_outputs(r2) == ["script 1 detached; call Poll"]
    assert tool_outputs(r3) |> List.last() == "script 1: detached sum 300"
    assert tool_outputs(r4) |> List.last() == "(no pending events)"
    assert System.monotonic_time(:millisecond) - t0 >= 250
  end

  test "a throwing script returns its error and does not wedge the client" do
    steps = [
      fn _ -> M.call("c1", "REPL", %{"code" => "log('before'); throw new Error('boom')"}) end,
      fn _ -> M.call("c2", "REPL", %{"code" => "log('still alive')"}) end,
      fn _ -> M.text("ok") end
    ]

    {mock, cm} = mk(steps)
    assert CodeMode.run(cm, "go").status == "done"
    outs = tool_outputs(Enum.at(M.reqs(mock), 2))
    assert outs == ["before\nerror: boom", "still alive"]
  end

  test "unknown tool and raising tool come back as error strings inside the script" do
    boom = M.tool("boom", "raises", %{}, fn _ -> raise "kaput" end)
    js = "log(await tools.nope({}));log(await tools.boom({}))"
    {mock, cm} = mk([fn _ -> M.call("c1", "REPL", %{"code" => js}) end, fn _ -> M.text("ok") end], [boom])
    CodeMode.run(cm, "go")
    [out] = tool_outputs(Enum.at(M.reqs(mock), 1))
    assert out =~ "Unknown tool: nope"
    assert out =~ "kaput"
  end

  test "a hanging script times out and its child process is killed" do
    js = "console.log('PID='+process.pid);setInterval(()=>{},1000);await new Promise(()=>{})"
    {mock, cm} = mk([fn _ -> M.call("c1", "REPL", %{"code" => js}) end, fn _ -> M.text("ok") end], [add_tool()], script_timeout_ms: 4000)
    t0 = System.monotonic_time(:millisecond)
    assert CodeMode.run(cm, "go").status == "done"
    assert System.monotonic_time(:millisecond) - t0 < 15_000
    [out] = tool_outputs(Enum.at(M.reqs(mock), 1))
    assert out =~ "error: script timed out"
    [_, pid] = Regex.run(~r/PID=(\d+)/, out)
    Process.sleep(100)
    {_, status} = System.cmd("kill", ["-0", pid], stderr_to_stdout: true)
    assert status != 0, "node child #{pid} is still alive (orphan)"
  end

  test "inner tool calls skip hooks; only the outer REPL call passes them" do
    {:ok, n} = Agent.start_link(fn -> [] end)
    hook = fn ev -> Agent.update(n, &[ev[:name] || ev[:tool] || inspect(Map.keys(ev)) | &1]); nil end
    js = "log(await tools.add({a:1,b:1}))"
    steps = [fn _ -> M.call("c1", "REPL", %{"code" => js}) end, fn _ -> M.text("ok") end]
    {_mock, cm} = mk(steps, [add_tool()], [], hooks: %{before_tool: hook})
    assert CodeMode.run(cm, "go").status == "done"
    assert length(Agent.get(n, & &1)) == 1
  end

  test "default client is unchanged" do
    c = Client.create(M.client_opts("http://127.0.0.1:1"))
    assert c.hooks == %{}
    assert c.system_prompt in [nil, ""]
  end
end

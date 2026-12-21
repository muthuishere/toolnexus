defmodule Toolnexus.FreehandCoverage2Test do
  # End-to-end and lifecycle branches of the freehand adapter: skills, resume, reuse, a closed adapter.
  use ExUnit.Case, async: false
  import Toolnexus.TestHarnessHelpers
  alias Toolnexus.Client
  alias Toolnexus.Harness.Freehand
  alias Toolnexus.Harness.Freehand.{Transcript, Wire}

  @skills Path.expand("../../examples/skills", __DIR__)

  defp bash(id, cmd), do: call(id, "bash", %{"command" => cmd})
  defp attach!(c, opts \\ []), do: elem(Freehand.attach(c, [acknowledge_trusted: true] ++ opts), 1)
  defp host_echo, do: tool("host_echo", fn args, _ -> "echo " <> to_string(args["x"]) end)
  defp sys(req), do: hd(req.messages)["content"]

  test "skills reach the context block, and the 0.32 fallback appends the skills catalog" do
    tk = Toolnexus.create_toolkit!(builtins: false, skills_dir: [@skills]) |> Toolnexus.Toolkit.register([host_echo()])
    {gen, reqs} = scripted([])
    c = attach!(client(gen))
    assert Client.run(c, "go", tk).status == "done"
    [r1] = reqs.()
    assert Enum.at(r1.messages, 1)["content"] =~ "hello-world"
    Client.close(c)

    {:ok, h} = Freehand.new(acknowledge_trusted: true, hooks: %{})
    Agent.update(h.ast, &%{&1 | bridge_err: :boom})
    {gen2, reqs2} = scripted([])
    c2 = Client.with_harness(client(gen2), h)
    ExUnit.CaptureIO.capture_io(:stderr, fn -> assert Client.run(c2, "go", tk).status == "done" end)
    assert sys(hd(reqs2.())) =~ "hello-world"
    Client.close(c2)

    {:ok, h3} = Freehand.new(acknowledge_trusted: true, hooks: %{}, hide_other_builtins: true)
    Agent.update(h3.ast, &%{&1 | bridge_err: :boom})
    {gen3, reqs3} = scripted([])
    c3 = Client.with_harness(client(gen3, system_prompt: "HOST"), h3)
    ExUnit.CaptureIO.capture_io(:stderr, fn -> Client.run(c3, "go", tk) end)
    assert sys(hd(reqs3.())) =~ "HOST"
    Client.close(c3)
  end

  test "a resumed conversation: the stored transcript is reloaded and a shorter host history rebuilds from c0" do
    state = tmp_state("resume")
    {gen, _} = scripted([fn _ -> bash("c1", "echo one") end])
    c = attach!(client(gen), state_dir: state)
    assert Client.run(c, "first", nil, conversation_id: "conv").status == "done"
    Client.close(c)
    path = Path.join([state, "conv", "transcript.json"])
    assert File.exists?(path)

    {gen2, reqs2} = scripted([])
    c2 = attach!(client(gen2), state_dir: state)
    assert Client.run(c2, "second", nil, conversation_id: "conv").status == "done"
    [r] = reqs2.()
    assert Enum.any?(r.messages, &(&1["content"] == "second"))
    Client.close(c2)
  end

  test "one adapter serves several runs and reuses its bridge" do
    {gen, reqs} = scripted([fn _ -> bash("c1", "tn-tool call host_echo '{\"x\":\"1\"}'") end, fn _ -> text("one") end, fn _ -> bash("c2", "tn-tool call host_echo '{\"x\":\"2\"}'") end])
    c = attach!(client(gen))
    tk = toolkit([host_echo()])
    assert Client.run(c, "a", tk).status == "done"
    [h] = c.harnesses
    dir1 = Freehand.bridge_dir(h)
    assert Client.run(c, "b", tk).status == "done"
    assert Freehand.bridge_dir(h) == dir1
    assert length(reqs.()) == 4
    Client.close(c)
  end

  test "attach_run is idempotent per run id; run_for finds it; a closed adapter degrades quietly" do
    {:ok, h} = Freehand.new(acknowledge_trusted: true, hooks: %{})
    tk = toolkit([])
    run = %{id: "r1", style: "openai", pid: self(), conversation_id: "same"}
    rs = Freehand.attach_run(h, run, tk, nil, false)
    assert is_pid(rs)
    assert Freehand.attach_run(h, run, tk, nil, false) == rs
    assert Freehand.run_for(h, run) == rs
    rs2 = Freehand.attach_run(h, %{run | id: "r2"}, tk, %{by_key: %{}}, true)
    assert is_pid(rs2)
    assert Freehand.end_run(h, run) == :ok
    assert Freehand.end_run(h, %{run | id: "r2"}) == :ok
    assert Freehand.end_run(h, %{run | id: "never"}) == :ok
    assert Freehand.close(h) == :ok
    assert Freehand.run_for(h, run) == nil
    assert Freehand.attach_run(h, run, tk, nil, false) == nil
    assert Freehand.end_run(h, run) == :ok
    assert Freehand.bridge_dir(h) == nil
    assert Freehand.close(h) == :ok
  end

  test "Transcript helpers: trailing_turn, current_system, a save that cannot write" do
    msgs = [%{"role" => "user", "content" => "a"}, %{"role" => "assistant", "content" => "b"}, %{"role" => "user", "content" => "c"}]
    assert Transcript.trailing_turn(msgs) == [List.last(msgs)]
    assert Transcript.trailing_turn([%{"role" => "user", "content" => "only"}]) == [%{"role" => "user", "content" => "only"}]
    tr = [%{"role" => "user", "content" => [%{"type" => "tool_result"}]}, %{"role" => "user", "content" => "z"}]
    assert Transcript.trailing_turn(tr) == [List.last(tr)]
    assert Transcript.trailing_turn([hd(msgs), "odd"]) == [hd(msgs), "odd"]

    h = Freehand.new!(acknowledge_trusted: true, hooks: %{})
    st = Transcript.new(h.cfg, "/dev/null/never", "openai", nil)
    assert Transcript.current_system(st, %{"role" => "system", "content" => ["not text"]}) == %{"role" => "system", "content" => ["not text"]}
    assert %{} = Transcript.save(st)
    assert Wire.has_tool_result?(%{"content" => []}) == false
  end
end

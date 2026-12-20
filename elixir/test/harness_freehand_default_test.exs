defmodule Toolnexus.HarnessFreehandDefaultTest do
  # The default freehand surface (SPEC 8D): ONE model tool, the other tools bridged through tn-tool,
  # transcript.json as the model's context, the meter note, edits adopted / refused / rolled back.
  use ExUnit.Case, async: false
  import ExUnit.CaptureIO
  import Toolnexus.TestHarnessHelpers

  alias Toolnexus.{Client, ContentPart, Harness, Request, ToolResult}
  alias Toolnexus.Harness.Freehand

  @elapsed ~r/\[exit (-?\d+), \d+\.\ds\]/

  defp bash(id, cmd, extra \\ %{}), do: call(id, "bash", Map.merge(%{"command" => cmd}, extra))
  defp norm(s), do: Regex.replace(@elapsed, s, "[exit \\1, <S>s]")
  defp outs(req), do: Enum.map(tool_outputs(req), &norm/1)

  defp sys(req), do: hd(req.messages)["content"]
  defp sys_path(req), do: Regex.run(~r{(\S+/transcript\.json)}, sys(req)) |> List.last()

  defp attach!(c, opts \\ []) do
    {:ok, c2} = Freehand.attach(c, [acknowledge_trusted: true] ++ opts)
    c2
  end

  defp host_echo, do: tool("host_echo", fn args, _ -> "host says hi " <> to_string(args["x"]) end)

  describe "the default surface" do
    test "the model sees ONE tool and the pinned prompt; the host tools are reachable through tn-tool" do
      {:ok, log} = Agent.start_link(fn -> [] end)

      hooks = %{
        before_tool: fn ev ->
          Agent.update(log, &[{ev.name, ev.id, Map.get(ev, :parent_id)} | &1])
          nil
        end
      }

      {gen, reqs} =
        scripted([
          fn _ -> bash("c1", "tn-tool call host_echo '{\"x\":\"1\"}'") end,
          fn _ -> bash("c2", "tn-tool list; tn-tool help host_echo") end,
          fn _ -> bash("c3", "tn-tool call nope; echo rc=$?") end
        ])

      c = attach!(client(gen, system_prompt: "HOST", hooks: hooks))
      res = Client.run(c, "go", toolkit([host_echo()]))
      assert res.status == "done"
      [r1, r2, r3, r4] = reqs.()

      assert tool_names(r1) == ["bash"]
      core = String.replace(sys(r1), ~r{\S+/transcript\.json}, "{transcript_path}")
      assert core == "HOST\n\n" <> Freehand.system_prompt()

      # the first message carries the context block, the second is the prompt
      [_, ctx, prompt | _] = r1.messages
      assert ctx["content"] =~ ~r/^Environment: cwd .* \| OS \w+ \| shell bash \| date \d{4}-\d\d-\d\d/
      assert ctx["content"] =~ "1 more tools are reachable from bash: tn-tool list [PREFIX]"
      assert prompt["content"] == "go"

      assert outs(r2) == ["host says hi 1\n[exit 0, <S>s]"]
      assert Enum.at(outs(r3), 1) =~ "host_echo - test tool host_echo\n"
      assert Enum.at(outs(r3), 1) =~ ~s(host_echo\ntest tool host_echo\n{"properties":{"x":{"type":"string"}},"type":"object"}\n)
      assert List.last(outs(r4)) =~ "tn-tool: unknown tool nope\nrc=2\n\n[exit 0, <S>s]"

      # the bridged call passed the host's hooks: id <bash call id>.<n>, parent the bash call
      assert Agent.get(log, &Enum.reverse/1) == [
               {"bash", "c1", nil},
               {"host_echo", "c1.1", "c1"},
               {"bash", "c2", nil},
               {"bash", "c3", nil}
             ]

      Client.close(c)
    end

    test "a host rule gates calls made from bash; :hooks overrides the host's hooks" do
      deny = %{
        before_tool: fn ev ->
          if ev.name == "host_echo", do: %{result: %ToolResult{output: "denied by rule", is_error: true}}
        end
      }

      run = fn opts ->
        {gen, reqs} = scripted([fn _ -> bash("c1", "tn-tool call host_echo '{}'; echo rc=$?") end])
        c = attach!(client(gen, hooks: deny), opts)
        assert Client.run(c, "go", toolkit([host_echo()])).status == "done"
        Client.close(c)
        norm(hd(tool_outputs(Enum.at(reqs.(), 1))))
      end

      assert run.([]) == "denied by rulerc=1\n\n[exit 0, <S>s]"
      assert run.(hooks: %{}) == "host says hi rc=0\n\n[exit 0, <S>s]"
    end

    test "a hook error, a suspension and a bad argument are reported by tn-tool, never fatal" do
      pending = tool("needs_input", fn _, _ -> %ToolResult{output: "?", metadata: %{pending: %Request{id: "r", kind: "approval", prompt: "ok?"}}} end)
      boom = tool("boom", fn _, _ -> raise "kaput" end)
      hooks = %{before_tool: fn ev -> if ev.name == "host_echo", do: raise("gate broke") end}

      cmds =
        "tn-tool call needs_input '{}'; echo rc=$?; tn-tool call boom '{}'; echo rc=$?; " <>
          "tn-tool call host_echo '{}'; echo rc=$?; tn-tool call host_echo 'not json'; echo rc=$?; " <>
          "tn-tool call host_echo '[1]'; echo rc=$?; tn-tool; echo rc=$?"

      {gen, reqs} = scripted([fn _ -> bash("c1", cmds) end])
      c = attach!(client(gen, hooks: hooks))
      assert Client.run(c, "go", toolkit([host_echo(), pending, boom])).status == "done"
      out = norm(hd(tool_outputs(Enum.at(reqs.(), 1))))
      Client.close(c)

      assert out =~ "tn-tool: needs_input needs host input and cannot run from bash\nrc=1\n"
      assert out =~ "tool boom panicked: kaputrc=1\n"
      assert out =~ "tn-tool: hook error: gate broke\nrc=1\n"
      assert out =~ "tn-tool: invalid JSON arguments: "
      assert out =~ "tn-tool: invalid JSON arguments: not a JSON object\nrc=2\n"
      assert out =~ "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\nrc=2\n"
    end

    test "a long request line goes through a file; non-text parts are saved and announced" do
      img = tool("shot", fn _, _ -> %ToolResult{output: "see", parts: [%ContentPart{type: "image", mime_type: "image/png", data: Base.encode64("PNGDATA"), name: "s.png"}]} end)
      echo = tool("echo_x", fn args, _ -> String.length(args["x"] || "") |> to_string() end)
      long = String.duplicate("a", 2000)
      state = tmp_state("long")

      {gen, reqs} =
        scripted([
          fn _ -> bash("c1", "tn-tool call echo_x '{\"x\":\"#{long}\"}'") end,
          fn _ -> bash("c2", "tn-tool call shot '{}'") end
        ])

      c = attach!(client(gen), state_dir: state)
      assert Client.run(c, "go", toolkit([echo, img])).status == "done"
      [_, r2, r3] = reqs.()
      assert outs(r2) == ["2000\n[exit 0, <S>s]"]
      out = List.last(outs(r3))
      assert out =~ ~r|^see\n\[image saved: \S+/blobs/[0-9a-f]{64}\.png image/png 7 bytes; add it to transcript.json to view it\]\n|
      Client.close(c)
    end

    test "ModelTools and KeepHistoryTool change the surface; relay tools stay model tools" do
      relay = %{tool("relay_t", fn _, _ -> "r" end) | source: "relay"}

      {gen, reqs} = scripted([])
      c = attach!(client(gen), model_tools: ["host_echo", "bash", "nope"], keep_history_tool: true)
      assert Client.run(c, "go", toolkit([host_echo(), tool("other", fn _, _ -> "o" end), relay])).status == "done"
      [r1] = reqs.()
      assert Enum.sort(tool_names(r1)) == ["bash", "history", "host_echo", "relay_t"]
      assert sys(r1) =~ Freehand.history_sentence()
      # 'other' is bridged: counted in the tools line
      assert Enum.at(r1.messages, 1)["content"] =~ "1 more tools are reachable"
      Client.close(c)
    end

    test "host hooks are per client for one adapter: each run's tn-tool calls pass the hooks of the client running it" do
      {:ok, ran} = Agent.start_link(fn -> 0 end)
      guarded = tool("guarded", fn _, _ -> Agent.update(ran, &(&1 + 1)) && "ran" end)

      deny = %{
        before_tool: fn ev ->
          if ev.name == "guarded", do: %{result: %ToolResult{output: "client A denies", is_error: true}}
        end
      }

      cmd = "tn-tool call guarded 2>&1; echo rc=$?"
      {gen_a, reqs_a} = scripted([fn _ -> bash("c1", cmd) end])
      {gen_b, reqs_b} = scripted([fn _ -> bash("c1", cmd) end])
      h = Freehand.new!(acknowledge_trusted: true)
      ca = Client.with_harness(client(gen_a, hooks: deny), h)
      cb = Client.with_harness(client(gen_b), h)
      tk = toolkit([guarded])

      assert Client.run(ca, "go", tk).status == "done"
      assert Client.run(cb, "go", tk).status == "done"
      out_a = norm(hd(tool_outputs(Enum.at(reqs_a.(), 1))))
      out_b = norm(hd(tool_outputs(Enum.at(reqs_b.(), 1))))
      Client.close(ca)

      assert out_a == "client A deniesrc=1\n\n[exit 0, <S>s]", "client A's run must pass client A's hooks: #{inspect(out_a)}"
      assert out_b =~ ~r/^ranrc=0\n/, "client B's run must not pass client A's hooks: #{inspect(out_b)}"
      assert Agent.get(ran, & &1) == 1
    end

    test "ModelTools stay model tools beside bash; bash and history in ModelTools are ignored" do
      mk = fn n -> tool(n, fn _, _ -> n <> " ran" end) end

      {gen, reqs} =
        scripted([fn _ -> call("c1", "write_plan", %{}) end, fn _ -> bash("c2", "tn-tool list") end])

      c = attach!(client(gen), model_tools: ["write_plan", "bash", "history", "missing"])
      assert Client.run(c, "go", toolkit([mk.("write_plan"), mk.("other_a"), mk.("other_b")])).status == "done"
      [r1 | _] = rs = reqs.()
      assert Enum.sort(tool_names(r1)) == ["bash", "write_plan"]
      assert Enum.at(r1.messages, 1)["content"] =~ "2 more tools are reachable from bash"
      last = List.last(rs)
      assert [first, listed] = Enum.take(tool_outputs(last), 2)
      assert first == "write_plan ran"
      refute listed =~ "write_plan"
      assert listed =~ "other_a"
      Client.close(c)
    end

    test "the built-in tools other than bash are dropped; bash keeps its hints" do
      {gen, reqs} = scripted([])
      c = attach!(client(gen))
      tk = Toolnexus.create_toolkit!(builtins: true)
      assert Client.run(c, "go", tk).status == "done"
      assert tool_names(hd(reqs.())) == ["bash"]
      Client.close(c)
    end

    test "bash: timeout aliases, exit status, the output cap with the full output on disk, ExcludeEnv" do
      System.put_env("FH_TEST_SECRET_KEY", "hunter2")
      on_exit(fn -> System.delete_env("FH_TEST_SECRET_KEY") end)

      {gen, reqs} =
        scripted([
          fn _ -> bash("c1", "sleep 5", %{"timeout_s" => 1}) end,
          fn _ -> bash("c2", "sleep 5", %{"timeout_seconds" => 1}) end,
          fn _ -> bash("c3", "echo out; echo err >&2; exit 3") end,
          fn _ -> bash("c4", "echo \"[$FH_TEST_SECRET_KEY]\"") end,
          fn _ -> bash("c5", "head -c 300 /dev/zero | tr '\\0' z") end
        ])

      c = attach!(client(gen), exclude_env: ["*_SECRET_*"], tool_output_max_chars: 100, default_timeout_s: 30)
      assert Client.run(c, "go", nil).status == "done"
      [_, r2, r3, r4, r5, r6] = reqs.()
      assert outs(r2) == ["[killed after 1s timeout]"]
      assert outs(r3) |> List.last() == "[killed after 1s timeout]"
      assert outs(r4) |> List.last() == "out\nerr\n\n[exit 3, <S>s]"
      assert outs(r5) |> List.last() == "[]\n\n[exit 0, <S>s]"
      capped = List.last(outs(r6))
      assert capped =~ ~r|^z{50}\n…\[200 chars truncated; full output: \S+/outputs/t005_c1\.txt\]…\nz{50}\n\[exit 0, <S>s\]$|
      [_, file] = Regex.run(~r{full output: (\S+)\]}, capped)
      assert File.read!(file) == String.duplicate("z", 300)
      Client.close(c)
    end

    test "a shell that is not POSIX still gets the bridge on PATH" do
      {gen, reqs} = scripted([fn _ -> bash("c1", "tn-tool call host_echo '{\"x\":\"y\"}'") end])
      c = attach!(client(gen), shell: ["env", "sh", "-c"])
      assert Client.run(c, "go", toolkit([host_echo()])).status == "done"
      assert outs(Enum.at(reqs.(), 1)) == ["host says hi y\n[exit 0, <S>s]"]
      Client.close(c)
    end

    test "cancelling the turn kills the shell's process tree" do
      marker = Path.join(System.tmp_dir!(), "fh-cancel-" <> Integer.to_string(System.unique_integer([:positive])))
      {gen, _} = scripted([fn _ -> bash("c1", "(sleep 3; touch #{marker}) & wait") end])
      c = attach!(client(gen))
      pid = spawn(fn -> Client.run(c, "go", nil) end)
      Process.sleep(600)
      Process.exit(pid, :kill)
      Process.sleep(3600)
      refute File.exists?(marker)
      Client.close(c)
    end
  end

  describe "transcript.json" do
    test "the meter note follows every call; OnMeter and the cost option" do
      {:ok, meters} = Agent.start_link(fn -> [] end)

      gen = fn req ->
        case Enum.count(req.messages, &(&1["role"] == "tool")) do
          0 -> %{tool_calls: [%{id: "c1", name: "bash", arguments: %{"command" => "echo hi"}}], usage: %{prompt_tokens: 1200, completion_tokens: 80}}
          _ -> %{content: "done", usage: %{prompt_tokens: 1500, completion_tokens: 20}}
        end
      end

      reqs = :ets.new(:reqs, [:public, :bag])
      gen2 = fn req -> :ets.insert(reqs, {:r, req.messages}) && gen.(req) end

      c =
        attach!(client(gen2),
          cost: fn _ -> {:ok, 0.125} end,
          context_window: 200_000,
          on_meter: fn m -> Agent.update(meters, &(&1 ++ [m])) end
        )

      assert Client.run(c, "go", nil).status == "done"
      [{:r, m1}, {:r, m2}] = :ets.lookup(reqs, :r) |> Enum.sort_by(fn {_, m} -> length(m) end)
      assert List.last(m1)["content"] == "go"

      assert List.last(m2)["content"] =~
               ~r/^\[harness\] turn 1 \| context 1,200 \/ 200,000 tokens \| total in 1,200 \(cached 0\) out 80 \| \$0\.12 \| \d+\.\d min elapsed$/

      assert [%{turn: 1, context_tokens: 1200, completion_tokens: 80}, %{turn: 2, context_tokens: 1500}] = Agent.get(meters, & &1)
      Client.close(c)
    end

    test "no_meter turns the note off" do
      gen = fn req ->
        if Enum.any?(req.messages, &(&1["role"] == "tool")),
          do: %{content: "done"},
          else: %{tool_calls: [%{id: "c1", name: "bash", arguments: %{"command" => "true"}}], usage: %{prompt_tokens: 5, completion_tokens: 1}}
      end

      seen = :ets.new(:seen, [:public, :bag])
      c = attach!(client(fn r -> :ets.insert(seen, {:m, r.messages}) && gen.(r) end), no_meter: true)
      assert Client.run(c, "go", nil).status == "done"
      for {:m, msgs} <- :ets.tab2list(seen), do: refute(Enum.any?(msgs, &(is_binary(&1["content"]) and &1["content"] =~ "[harness]")))
      Client.close(c)
    end

    test "the model edits transcript.json: adopted, the host's history stays unedited" do
      {:ok, edits} = Agent.start_link(fn -> [] end)

      edit = fn req ->
        path = sys_path(req)
        tf = path |> File.read!() |> Jason.decode!()

        items =
          for it <- tf["items"] do
            if it["role"] == "tool", do: Map.put(it, "parts", [%{"type" => "text", "text" => "SHORT"}]), else: it
          end

        File.write!(path, Jason.encode!(%{"items" => items}))
        bash("c2", "echo two")
      end

      {gen, reqs} = scripted([fn _ -> bash("c1", "echo a-very-long-output") end, edit])
      c = attach!(client(gen), on_transcript_edit: fn e -> Agent.update(edits, &(&1 ++ [e])) end)
      res = Client.run(c, "go", nil)
      assert res.status == "done"
      [_, _, r3] = reqs.()
      assert Enum.at(tool_outputs(r3), 0) == "SHORT"
      assert Enum.any?(r3.messages, &(is_binary(&1["content"]) and &1["content"] =~ "[harness] loaded your edited transcript.json (4 -> 4 items"))
      assert [%{result: "adopted", when: "after-round", items_before: 4, items_after: 4}] = Agent.get(edits, & &1)
      # the host's own message list is not the edited one
      assert Enum.any?(res.messages, &(&1["role"] == "tool" and &1["content"] =~ "a-very-long-output"))
      Client.close(c)
    end

    test "a file that cannot be loaded is refused with a note and the previous transcript is used" do
      {:ok, edits} = Agent.start_link(fn -> [] end)

      steps = [
        fn _ -> bash("c1", "echo one") end,
        fn req ->
          File.write!(sys_path(req), "{this is not json")
          bash("c2", "echo two")
        end
      ]

      {gen, reqs} = scripted(steps)
      c = attach!(client(gen), on_transcript_edit: fn e -> Agent.update(edits, &(&1 ++ [e])) end)
      assert Client.run(c, "go", nil).status == "done"
      [_, _, r3] = reqs.()
      assert Enum.any?(r3.messages, &(is_binary(&1["content"]) and &1["content"] =~ "could not be loaded (not valid JSON: "))
      assert [%{result: "refused", reason: "not valid JSON: " <> _}] = Agent.get(edits, & &1)
      Client.close(c)
    end

    test "files that are JSON but not a transcript are refused with the reason" do
      {:ok, edits} = Agent.start_link(fn -> [] end)
      bad = ["[1, 2]", ~s({"items": []}), ~s({"items": [5]}), ~s({"items": [{"id": "x", "role": "assistant"}]})]

      steps =
        [fn _ -> bash("c0", "echo start") end] ++
          for {content, i} <- Enum.with_index(bad, 1) do
            fn req ->
              File.write!(sys_path(req), content)
              bash("c#{i}", "echo #{i}")
            end
          end

      {gen, _} = scripted(steps)
      c = attach!(client(gen, max_turns: 20), on_transcript_edit: fn e -> Agent.update(edits, &(&1 ++ [e])) end)
      Client.run(c, "go", nil)
      reasons = Agent.get(edits, & &1) |> Enum.filter(&(&1.result == "refused")) |> Enum.map(& &1.reason)
      assert length(reasons) == 4
      assert Enum.at(reasons, 1) == "no items"
      assert Enum.at(reasons, 3) == "the first item is not a user item"
      Client.close(c)
    end

    test "tn-tool without a tool name reports usage" do
      {gen, reqs} = scripted([fn _ -> bash("c1", "tn-tool help; echo rc=$?; tn-tool call; echo rc=$?; tn-tool frob; echo rc=$?") end])
      c = attach!(client(gen))
      assert Client.run(c, "go", toolkit([host_echo()])).status == "done"
      out = norm(hd(tool_outputs(Enum.at(reqs.(), 1))))
      assert out =~ "usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]\nrc=2\n"
      assert length(String.split(out, "rc=2")) == 4
      Client.close(c)
    end

    test "a provider 400 after an adopted edit rolls the file back and retries the call once" do
      {:ok, st} = Agent.start_link(fn -> %{n: 0, bodies: []} end)
      {:ok, edits} = Agent.start_link(fn -> [] end)
      path = :atomics.new(1, [])

      ok = fn msg -> %{"choices" => [%{"message" => msg}], "usage" => %{"prompt_tokens" => 10, "completion_tokens" => 2}} end

      transport = fn req ->
        n = Agent.get_and_update(st, fn s -> {s.n + 1, %{s | n: s.n + 1, bodies: s.bodies ++ [req.body["messages"]]}} end)
        msgs = req.body["messages"]
        text = Jason.encode!(msgs)

        cond do
          n == 1 ->
            {:ok, %{status: 200, headers: %{}, body: ok.(%{"role" => "assistant", "tool_calls" => [%{"id" => "c1", "type" => "function", "function" => %{"name" => "bash", "arguments" => ~s({"command":"echo one"})}}]})}}

          n == 2 ->
            [p] = Regex.run(~r{(/\S+/transcript\.json)}, hd(msgs)["content"], capture: :all_but_first)
            :atomics.put(path, 1, 1)
            tf = p |> File.read!() |> Jason.decode!()
            items = Enum.map(tf["items"], fn it -> if it["role"] == "tool", do: Map.put(it, "parts", [%{"type" => "text", "text" => "EDITED"}]), else: it end)
            File.write!(p, Jason.encode!(%{"items" => items}))

            {:ok, %{status: 200, headers: %{}, body: ok.(%{"role" => "assistant", "tool_calls" => [%{"id" => "c2", "type" => "function", "function" => %{"name" => "bash", "arguments" => ~s({"command":"echo two"})}}]})}}

          String.contains?(text, "EDITED") ->
            {:ok, %{status: 400, headers: %{}, body: "invalid messages: bad tool result"}}

          true ->
            {:ok, %{status: 200, headers: %{}, body: ok.(%{"role" => "assistant", "content" => "finished"})}}
        end
      end

      {:ok, h} = Freehand.new(acknowledge_trusted: true, hooks: %{}, on_transcript_edit: fn e -> Agent.update(edits, &(&1 ++ [e])) end)
      c = Client.create(base_url: "http://x", api_key: "k", model: "m", transport: transport, retries: 0) |> Client.with_harness(h)
      res = Client.run(c, "go", nil)
      assert res.status == "done" and res.text == "finished"

      bodies = Agent.get(st, & &1.bodies)
      assert length(bodies) == 4
      last = List.last(bodies)
      refute Jason.encode!(last) =~ "EDITED"
      assert Enum.any?(last, &(is_binary(&1["content"]) and &1["content"] =~ "provider rejected your edited transcript.json; restored the last accepted version"))
      assert [%{result: "adopted"}, %{result: "rolled back", when: "rejected"}] = Agent.get(edits, & &1)
      Client.close(c)
    end

    test "a 400 with no adopted edit is not retried" do
      transport = fn _req -> {:ok, %{status: 400, headers: %{}, body: "bad"}} end
      {:ok, h} = Freehand.new(acknowledge_trusted: true, hooks: %{})
      c = Client.create(base_url: "http://x", api_key: "k", model: "m", transport: transport, retries: 0) |> Client.with_harness(h)
      assert_raise Toolnexus.ProviderError, fn -> Client.run(c, "go", nil) end
      Client.close(c)
    end

    test "the state dir: private per run and removed on close; a host state_dir is kept, per conversation" do
      {gen, _} = scripted([fn _ -> bash("c1", "echo hi") end])
      c = attach!(client(gen))
      {:ok, dirs} = Agent.start_link(fn -> nil end)

      c2 = %{c | hooks: Harness.chain_hooks([c.hooks, %{before_llm: fn ev -> Agent.update(dirs, fn _ -> ev.run end) && nil end}])}
      assert Client.run(c2, "go", nil).status == "done"
      assert %Toolnexus.RunInfo{} = Agent.get(dirs, & &1)
      [h] = c.harnesses
      assert Freehand.bridge_dir(h) == nil
      Client.close(c)

      state = tmp_state("kept")
      {gen2, _} = scripted([fn _ -> bash("c1", "echo hi") end])
      k = attach!(client(gen2), state_dir: state)
      assert Client.run(k, "go", nil, conversation_id: "conv/1").status == "done"
      dir = Path.join(state, Freehand.safe_dir_name("conv/1"))
      assert %{"items" => [%{"id" => "c0"} | _]} = dir |> Path.join("transcript.json") |> File.read!() |> Jason.decode!()
      assert File.exists?(Path.join(dir, "freehand.json"))
      assert File.exists?(Path.join([dir, "outputs", "t001_c1.txt"]))
      Client.close(k)
      assert File.dir?(dir)
    end

    test "an unusable state dir only costs the transcript file" do
      {gen, reqs} = scripted([])
      err = capture_io(:stderr, fn ->
        c = attach!(client(gen), state_dir: "/dev/null/nope")
        assert Client.run(c, "go", nil).status == "done"
        Client.close(c)
      end)

      assert err =~ "cannot create the state directory"
      assert tool_names(hd(reqs.())) == ["bash"]
    end

    test "transcript_path_in_shell names the path the shell sees; prompt and prompt_mode" do
      {gen, reqs} = scripted([])
      c = attach!(client(gen, system_prompt: "HOST"), transcript_path_in_shell: "/work/state/transcript.json", prompt: "CTX at {transcript_path} end", prompt_mode: :prepend)
      assert Client.run(c, "go", nil).status == "done"
      assert sys(hd(reqs.())) == "CTX at /work/state/transcript.json end\n\nHOST"
      Client.close(c)
    end
  end

  describe "the adapter" do
    test "the kit passes; overrides: stop recovery off, reactive compaction kept, max_turns suggested" do
      assert :ok = Harness.Kit.run(new: fn -> Freehand.new!(acknowledge_trusted: true, hooks: %{}) end)

      h = Freehand.new!(acknowledge_trusted: true, hooks: %{}, max_turns: 7)
      ov = Freehand.client_overrides(h)
      assert %{disable_stop_recovery: true, max_turns: 7} = ov
      refute Map.has_key?(ov, :disable_compaction)
      assert is_function(ov.on_rejected, 1)
      assert Freehand.client_overrides(Freehand.new!(acknowledge_trusted: true, hooks: %{}, keep_host_compaction: true)).disable_stop_recovery == false
      assert ov.on_rejected.(%{status: 400, body: "x", run: nil}) == nil
      Freehand.close(h)

      c = client(fn _ -> text("x") end, max_turns: 3, harness: Freehand.new!(acknowledge_trusted: true, hooks: %{}, max_turns: 9))
      assert c.max_turns == 3
      assert Freehand.bridge_dir(hd(c.harnesses)) == nil
      assert Client.close(c) == :ok
    end

    test "prompt placement and the keep_tools prompts" do
      h = Freehand.new!(acknowledge_trusted: true, hooks: %{})
      assert Freehand.prompt(h, "") == Freehand.system_prompt()
      assert Freehand.prompt(h, "H") == "H\n\n" <> Freehand.system_prompt()
      assert Freehand.tools(h, nil) |> Toolnexus.Toolkit.tools() |> Enum.map(& &1.name) == ["bash"]
      assert Freehand.end_run(h, nil) == :ok
    end

    test "when the bridge cannot start the host tools stay model tools with the 0.32 prompts" do
      h = Freehand.new!(acknowledge_trusted: true, hooks: %{}, hide_other_builtins: true)
      Agent.update(h.ast, &%{&1 | bridge_err: :boom})
      {gen, reqs} = scripted([])
      c = client(gen, system_prompt: "HOST", harness: h)

      err = capture_io(:stderr, fn -> assert Client.run(c, "go", toolkit([host_echo()])).status == "done" end)
      assert err =~ "offering the host tools as model tools"
      [r1] = reqs.()
      assert Enum.sort(tool_names(r1)) == ["bash", "history", "host_echo"]
      assert sys(r1) == "HOST\n\n" <> Freehand.prompt()
      Client.close(c)
    end
  end

  describe "the bridge" do
    test "close does not hang, stops an in-flight call and removes its directory" do
      slow = tool("slow", fn _, _ -> Process.sleep(1500) && "late" end)
      {gen, _} = scripted([fn _ -> bash("c1", "tn-tool call slow '{}'; echo rc=$?", %{"timeout_s" => 20}) end])
      c = attach!(client(gen))
      [h] = c.harnesses
      task = Task.async(fn -> Client.run(c, "go", toolkit([slow])) end)

      Enum.find(1..40, fn _ -> Process.sleep(50) && Freehand.bridge_dir(h) != nil end)
      dir = Freehand.bridge_dir(h)
      assert File.dir?(dir)
      assert File.exists?(Path.join(dir, "tn-tool"))
      assert {:ok, %File.Stat{mode: mode}} = File.stat(dir)
      assert Bitwise.band(mode, 0o777) == 0o700
      Process.sleep(300)

      t0 = System.monotonic_time(:millisecond)
      assert Client.close(c) == :ok
      assert System.monotonic_time(:millisecond) - t0 < 6000
      refute File.exists?(dir)
      assert Client.close(c) == :ok
      res = Task.await(task, 15_000)
      assert res.status == "done"
      assert Freehand.bridge_dir(h) == nil
    end
  end
end
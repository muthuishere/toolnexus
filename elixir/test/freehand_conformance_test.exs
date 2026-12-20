defmodule Toolnexus.FreehandConformanceTest do
  # Loads every conformance/freehand/*.json fixture (generated from the Go reference) by relative path
  # from the repo root and checks each case byte for byte against this port's production code.
  use ExUnit.Case, async: false

  alias Toolnexus.{ContentPart, Context, Request, Tool, ToolResult, Toolkit}
  alias Toolnexus.Harness.Freehand
  alias Toolnexus.Harness.Freehand.{Bash, Bridge, ContextBlock, Fmt, History, Meter, Run, Transcript}

  @root Path.expand("../..", __DIR__)

  defp fixture(name) do
    path = Path.join([@root, "conformance", "freehand", name <> ".json"])
    path |> File.read!() |> Jason.decode!()
  end

  # <DETAIL> stands for a JSON parser's own error text (no other runtime reproduces Go's)
  @detail ~r/(not valid JSON: |an item is not a valid object: |invalid JSON arguments: )[^\n)]*/
  defp norm(s) when is_binary(s) do
    Regex.replace(@detail, s, fn whole, prefix ->
      if String.ends_with?(whole, "not a JSON object"), do: whole, else: prefix <> "<DETAIL>"
    end)
  end

  defp norm(l) when is_list(l), do: Enum.map(l, &norm/1)
  defp norm(m) when is_map(m), do: Map.new(m, fn {k, v} -> {k, norm(v)} end)
  defp norm(v), do: v

  defp check(file, driver) do
    cases = fixture(file)["cases"]
    assert cases != []

    for c <- cases do
      actual = driver.(c["op"], c["input"]) |> roundtrip() |> norm()
      expected = norm(c["expected"])

      if actual != expected do
        flunk("#{file}: #{c["name"]}\n actual:   #{inspect(actual, limit: :infinity, printable_limit: 3000)}\n expected: #{inspect(expected, limit: :infinity, printable_limit: 3000)}")
      end
    end

    length(cases)
  end

  # through JSON so only plain types are compared
  defp roundtrip(v), do: v |> Jason.encode!() |> Jason.decode!()

  test "fixture case counts" do
    assert length(fixture("prompts")["cases"]) == 54
    assert length(fixture("context_block")["cases"]) == 13
    assert length(fixture("bash_result")["cases"]) == 46
    assert length(fixture("tn_tool")["cases"]) == 64
    assert length(fixture("transcript")["cases"]) == 60
    assert length(fixture("meter")["cases"]) == 29
  end

  # ---- prompts.json -------------------------------------------------------------

  defp mode(""), do: nil
  defp mode(nil), do: nil
  defp mode(m), do: String.to_atom(m)

  defp opts_of(m) do
    %{
      keep_tools: m["keepTools"] == true,
      hide_other_builtins: m["hideOtherBuiltins"] == true,
      keep_history_tool: m["keepHistoryTool"] == true,
      prompt: m["prompt"],
      prompt_mode: mode(m["promptMode"])
    }
  end

  defp adapter_of(o), do: %Freehand{opts: o, cfg: %{core_text: Freehand.core_text(o)}}

  defp tool_def(%Tool{} = t) do
    %{
      "name" => t.name,
      "description" => t.description,
      "inputSchema" => t.input_schema,
      "openai" => hd(Toolnexus.Adapters.to_openai([t])),
      "anthropic" => hd(Toolnexus.Adapters.to_anthropic([t]))
    }
  end

  defp prompts("const", %{"name" => name}) do
    case name do
      "SystemPrompt" -> Freehand.system_prompt()
      "SystemPromptWithHistory" -> Freehand.system_prompt_with_history()
      "HistorySentence" -> Freehand.history_sentence()
      "KeepToolsPrompt" -> Freehand.prompt()
      "KeepToolsAdapterPrompt" -> Freehand.adapter_prompt()
      "BashDescription" -> Freehand.bash_description()
      "SkillsHeader" -> ContextBlock.skills_header()
      "AttachmentsHeader" -> ContextBlock.attachments_header()
      "TranscriptPlaceholder" -> Freehand.transcript_placeholder()
      "HooksNotice" -> Freehand.hooks_notice()
      "BashLegacyDescription" -> Freehand.bash_tool(nil, ["sh"]).description
    end
  end

  defp prompts("tools_line", %{"n" => n, "servers" => s}), do: Freehand.tools_line(n, s)
  defp prompts("core_text", in_), do: Freehand.core_text(opts_of(in_))

  defp prompts("compose", %{"options" => o, "base" => base, "transcriptPath" => path}) do
    o = opts_of(o)
    system = Freehand.prompt(adapter_of(o), base)

    if path != "" and not o.keep_tools,
      do: String.replace(system, "{transcript_path}", path),
      else: system
  end

  defp prompts("swap_core", i), do: Freehand.swap_core(i["system"], i["core"], i["repl"], mode(i["mode"]))

  defp prompts("tool_definition", %{"name" => name}) do
    {:ok, h} = Freehand.new(shell: ["bash", "-lc"], acknowledge_trusted: true, hooks: %{})

    t =
      case name do
        "bash" -> Freehand.bash_tool_for_test(h)
        "history" -> History.tool(History.start(4))
        "bash_keeptools" -> Freehand.bash_tool(nil, ["bash", "-lc"])
      end

    Freehand.close(h)
    tool_def(t)
  end

  defp prompts("history_tool", %{"args" => args}) do
    r = History.tool(History.start(4)).execute.(args, %Context{})
    %{"output" => r.output, "isError" => r.is_error, "metadata" => r.metadata}
  end

  defp prompts("history_stub", %{"id" => id}), do: History.stub_text(id)

  test "prompts.json", do: check("prompts", &prompts/2)

  # ---- context_block.json ------------------------------------------------------------

  defp skills_of(l) do
    for s <- l,
        do: %{name: s["name"], description: s["description"], location: s["location"], origin: s["origin"]}
  end

  defp ctx_state(in_) do
    %{
      dir: in_["stateDir"],
      cfg: %{
        work_dir: in_["cwd"],
        shell: [in_["shell"]],
        env: fn _ -> %{os: in_["os"], date: in_["date"] || "2026-01-02", git_root: in_["gitRoot"]} end
      },
      info: %{skills: ContextBlock.skill_lines(skills_of(in_["skills"] || [])), bridged: in_["bridgedTools"] || 0, servers: in_["servers"] || []}
    }
  end

  test "context_block.json" do
    check("context_block", fn _op, in_ -> ContextBlock.build(ctx_state(in_), in_["attachments"] || []) end)
  end

  # ---- bash_result.json -----------------------------------------------------------------

  @elapsed ~r/\[exit (-?\d+), \d+\.\ds\]$/

  defp bash("result", i) do
    out =
      case i["outputRepeat"] do
        %{"text" => t, "count" => n} = r -> String.duplicate(t, n) <> (r["suffix"] || "")
        _ -> i["output"] || ""
      end

    Bash.result(
      out,
      Bash.max_chars(i["toolOutputMaxChars"] || 0),
      i["outputFile"] || "",
      i["timedOut"] == true,
      i["timeoutSeconds"] || 0,
      i["exitCode"] || 0,
      (i["elapsedMs"] || 0) * 1_000_000
    )
  end

  defp bash("output_file", %{"turns" => turns}) do
    dir = tmp("fh-conf-out")
    cfg = %{clock: fn -> 0 end}
    st = Transcript.new(cfg, dir, "openai", %{})

    {paths, _} =
      Enum.map_reduce(turns, st, fn turn, st ->
        {st, p} = Transcript.save_output(%{st | meta: Map.put(st.meta, "calls", turn)}, "x")
        {Path.relative_to(p, dir), st}
      end)

    File.rm_rf(dir)
    paths
  end

  defp bash("run", i) do
    {:ok, h} =
      Freehand.new(
        shell: ["sh", "-c"],
        acknowledge_trusted: true,
        hooks: %{},
        tool_output_max_chars: i["toolOutputMaxChars"] || 0,
        default_timeout_s: i["defaultTimeoutS"] || 0
      )

    r = Freehand.bash_tool_for_test(h).execute.(i["args"], nil)
    Freehand.close(h)
    %{"output" => Regex.replace(@elapsed, r.output, "[exit \\1, <S>s]"), "isError" => r.is_error}
  end

  test "bash_result.json", do: check("bash_result", &bash/2)

  # ---- tn_tool.json ---------------------------------------------------------------------------

  defp fake_tool(m) do
    res = m["result"] || %{}

    %Tool{
      name: m["name"],
      description: m["description"],
      input_schema: m["inputSchema"],
      source: if(m["source"] in [nil, ""], do: "custom", else: m["source"]),
      execute: fn args, ctx ->
        cond do
          res["panic"] == true ->
            raise "boom"

          res["pending"] == true ->
            %ToolResult{metadata: %{pending: %Request{id: "req-1", kind: "approval", prompt: "Need approval"}}}

          true ->
            out = %ToolResult{output: res["output"] || "", is_error: res["isError"] == true}
            out = if res["echoArgs"], do: %{out | output: Fmt.canon(args)}, else: out
            out = if res["echoCallId"], do: %{out | output: ctx.call_id}, else: out

            case res["parts"] do
              l when is_list(l) and l != [] ->
                %{out | parts: for(p <- l, do: %ContentPart{type: p["type"], mime_type: p["mimeType"], data: p["dataBase64"], name: p["name"]})}

              _ ->
                out
            end
        end
      end
    }
  end

  defp conf_hooks(nil), do: nil

  defp conf_hooks(h) do
    before =
      case h["beforeTool"] do
        nil ->
          []

        bt ->
          [
            before_tool: fn ev ->
              cond do
                bt["error"] -> raise bt["error"]
                bt["describe"] -> %{result: %ToolResult{output: "BeforeTool name=#{ev.name} id=#{ev.id} parent=#{ev.parent_id} args=#{Fmt.canon(ev.args)}"}}
                bt["result"] -> %{result: %ToolResult{output: bt["result"]["output"] || "", is_error: bt["result"]["isError"] == true}}
                bt["args"] -> %{args: bt["args"]}
                true -> nil
              end
            end
          ]
      end

    aft =
      case h["afterTool"] do
        nil ->
          []

        at ->
          [
            after_tool: fn _ev ->
              cond do
                at["error"] -> raise at["error"]
                (at["output"] || "") != "" -> %{result: %ToolResult{output: at["output"]}}
                true -> nil
              end
            end
          ]
      end

    Map.new(before ++ aft)
  end

  @token "abcdef01"

  defp tn("script", _), do: Bridge.script()
  defp tn("usage", _), do: Bridge.usage_line()
  defp tn("list_desc", %{"description" => d}), do: Bridge.list_desc(d)

  defp tn("dispatch", i) do
    tools = Enum.map(i["tools"] || [], &fake_tool/1)
    tk = Toolkit.register(%Toolkit{}, tools)
    state = tmp("fh-conf-state")
    cfg = %{clock: fn -> 0 end, no_meter: false, on_transcript_edit: nil, on_meter: nil, work_dir: state, image_max: 0}
    rs = Run.start(Transcript.new(cfg, state, "openai", %{}))
    hooks = conf_hooks(i["hooks"])

    run = %{info: nil, set: Bridge.tool_set(tk, tools), parent: i["parent"], owner: nil, save: fn parts -> Run.save_tool_parts(rs, parts) end}

    ctx = %{
      lookup: fn t -> if t == @token, do: run end,
      closed?: fn -> i["bridgeClosed"] == true end,
      hooks: fn _ -> hooks end,
      seq: :atomics.new(1, [])
    }

    body =
      case i["bodyRaw"] do
        b when is_binary(b) and b != "" ->
          b

        _ ->
          req = i["request"]
          rn = if req["run"] in [nil, ""], do: @token, else: req["run"]
          b = ~s({"op":"#{req["op"]}","parent":"#{i["parent"]}","run":"#{rn}") <> ~s(,"name":"#{req["name"]}")
          b = if is_binary(req["args"]), do: b <> ~s(,"args":) <> req["args"], else: b
          b <> "}"
      end

    {_run, status, out} = Bridge.dispatch(ctx, body)
    Run.stop(rs)
    File.rm_rf(state)

    {code, stream} =
      cond do
        status == "ok" -> {0, "stdout"}
        status == "err" -> {1, "stdout"}
        String.starts_with?(status, "exit ") -> {status |> String.trim_leading("exit ") |> String.to_integer(), "stderr"}
      end

    %{"status" => status, "exitCode" => code, "stream" => stream, "output" => String.replace(out, state, "{STATE}")}
  end

  defp tn("script_run", i) do
    dir = tmp("fh-conf-sh")
    script = Path.join(dir, "tn-tool")
    File.write!(script, Bridge.script())
    File.chmod!(script, 0o700)
    bridge_dir = Path.join(dir, "bridge")
    File.mkdir!(bridge_dir)

    env =
      case i["bridge"] do
        "fifo" ->
          {_, 0} = System.cmd("mkfifo", [Path.join(bridge_dir, "req")])
          [{"TOOLNEXUS_BRIDGE", bridge_dir}]

        "nofifo" ->
          [{"TOOLNEXUS_BRIDGE", bridge_dir}]

        _ ->
          [{"TOOLNEXUS_BRIDGE", nil}]
      end

    errf = Path.join(dir, "stderr")

    {out, code} =
      System.cmd("sh", ["-c", ~S(s="$1"; shift; exec sh "$s" "$@" 2>"$ERRF"), "x", script | i["args"] || []],
        env: [{"ERRF", errf}, {"TOOLNEXUS_CALL_ID", nil}, {"TOOLNEXUS_RUN", nil} | env]
      )

    err = File.read!(errf)
    File.rm_rf(dir)
    %{"exitCode" => code, "stdout" => out, "stderr" => err}
  end

  test "tn_tool.json", do: check("tn_tool", &tn/2)

  # ---- transcript.json / meter.json: scripted sessions of the transcript hooks ----------------------

  defp tmp(prefix) do
    d = Path.join(System.tmp_dir!(), "#{prefix}-#{System.unique_integer([:positive])}")
    File.mkdir_p!(d)
    d
  end

  defp subst(v, pairs) do
    s = Jason.encode!(v)
    s = Enum.reduce(pairs, s, fn {from, to}, acc -> String.replace(acc, from, to |> Jason.encode!() |> String.slice(1..-2//1)) end)
    Jason.decode!(s)
  end

  defp blobs(state) do
    case File.ls(Path.join(state, "blobs")) do
      {:ok, names} ->
        for n <- Enum.sort(names), {:ok, %File.Stat{type: :regular, size: size}} <- [File.stat(Path.join([state, "blobs", n]))],
            do: %{"name" => n, "bytes" => size}

      _ ->
        []
    end
  end

  defp conf_info(c) do
    %{skills: ContextBlock.skill_lines(skills_of(c["skills"] || [])), bridged: c["bridgedTools"] || 0, servers: c["servers"] || []}
  end

  defp session(in0) do
    cwd = tmp("fh-conf-cwd")
    state = tmp("fh-conf-state")
    in_ = subst(in0, [{"{CWD}", cwd}, {"{STATE}", state}])
    back = fn v -> subst(v, [{cwd, "{CWD}"}, {state, "{STATE}"}]) end
    c = in_["context"] || %{}

    for {name, f} <- in_["files"] || %{} do
      File.write!(Path.join(cwd, name), Base.decode64!(f["base64"]))
    end

    style = if in_["style"] in [nil, ""], do: "openai", else: in_["style"]
    ov = in_["options"] || %{}
    {:ok, edits} = Agent.start_link(fn -> [] end)
    {:ok, cost} = Agent.start_link(fn -> nil end)
    clock = :atomics.new(1, signed: true)

    opts = [
      state_dir: state,
      dir: cwd,
      no_meter: ov["noMeter"] == true,
      context_window: ov["contextWindow"] || 0,
      image_max_bytes: ov["imageMaxBytes"] || 0,
      keep_history_tool: ov["keepHistoryTool"] == true,
      acknowledge_trusted: true,
      hooks: %{},
      clock: fn -> :atomics.get(clock, 1) end,
      env_facts: fn _ -> %{os: c["os"], date: c["date"] || "2026-01-02", git_root: c["gitRoot"] || ""} end,
      on_transcript_edit: fn e ->
        Agent.update(edits, &(&1 ++ [%{"turn" => e.turn, "when" => e.when, "itemsBefore" => e.items_before, "itemsAfter" => e.items_after, "result" => e.result, "reason" => e.reason}]))
      end
    ]

    opts =
      if ov["cost"] == true,
        do: [{:cost, fn _ -> case Agent.get(cost, & &1) do nil -> :unknown; v -> {:ok, v} end end} | opts],
        else: opts

    {:ok, h} = Freehand.new(opts)
    shell = if c["shell"] in [nil, ""], do: "bash", else: c["shell"]
    h = %{h | cfg: %{h.cfg | shell: [shell, "-lc"]}}

    attach = fn ->
      run = %Toolnexus.RunInfo{id: "conf-#{System.unique_integer([:positive])}", style: style, pid: self()}
      rs = Freehand.attach_run(h, run, nil, nil, false)
      Run.update(rs, fn st -> {:ok, %{st | info: conf_info(c), start: 0}} end)
      {run, rs}
    end

    hooks = Freehand.hooks(h)
    {run, rs} = attach.()

    {results, _} =
      Enum.map_reduce(in_["steps"] || [], {run, rs}, fn step, {run, rs} ->
        Agent.update(edits, fn _ -> [] end)
        :atomics.put(clock, 1, step["elapsedMs"] || 0)

        {res, {run, rs}} =
          case step["do"] do
            "sync" ->
              ev = %{messages: step["messages"], turn: step["turn"], run: run, final: false, text: ""}

              if step["when"] == "after-round" do
                hooks.after_round.(ev)
                {%{}, {run, rs}}
              else
                case hooks.before_llm.(ev) do
                  %{send: send} -> {%{"send" => send}, {run, rs}}
                  _ -> {%{}, {run, rs}}
                end
              end

            "usage" ->
              u = step["usage"]
              Agent.update(cost, fn _ -> step["cost"] end)

              hooks.after_llm.(%{
                model: "m",
                run: run,
                usage: %{prompt_tokens: u["prompt"] || 0, completion_tokens: u["completion"] || 0, cache_read_tokens: u["cacheRead"] || 0, cache_write_tokens: u["cacheWrite"] || 0}
              })

              line = Run.get(rs, fn st -> st.pending && st.pending.line end) || ""
              {%{"line" => line}, {run, rs}}

            "edit" ->
              raw = if is_binary(step["file"]), do: step["file"], else: Jason.encode!(step["file"], pretty: true)
              File.write!(Path.join(state, "transcript.json"), raw)
              {%{}, {run, rs}}

            "rejected" ->
              o = Freehand.client_overrides(h).on_rejected.(%{status: step["status"], body: step["body"], run: run, turn: 1})
              {if(o, do: %{"retried" => true, "send" => o.send}, else: %{"retried" => false}), {run, rs}}

            "newrun" ->
              Freehand.end_run(h, run)
              {%{}, attach.()}
          end

        res =
          case File.read(Path.join(state, "transcript.json")) do
            {:ok, b} ->
              case Jason.decode(b) do
                {:ok, %{} = tf} -> Map.put(res, "items", tf["items"])
                _ -> Map.put(res, "items", "<not JSON>")
              end

            _ ->
              res
          end

        res = if (bl = blobs(state)) != [], do: Map.put(res, "blobs", bl), else: res
        ed = Agent.get(edits, & &1)
        res = if ed != [], do: Map.put(res, "edits", ed), else: res
        {back.(norm(res)), {run, rs}}
      end)

    Freehand.close(h)
    File.rm_rf(cwd)
    File.rm_rf(state)

    if in_["project"] == "lines", do: Enum.map(results, & &1["line"]), else: results
  end

  test "transcript.json", do: check("transcript", fn _op, i -> session(i) end)

  # ---- meter.json -------------------------------------------------------------------------------------

  test "meter.json" do
    check("meter", fn
      "keeptools_line", i ->
        cost =
          cond do
            is_number(i["cost"]) -> fn _ -> {:ok, i["cost"]} end
            i["costUnknown"] == true -> fn _ -> :unknown end
            true -> nil
          end

        pid = Meter.start(cost)

        if ev = i["event"] do
          Meter.observe(pid, %{
            event: "llm",
            status: "ok",
            prompt_tokens: ev["prompt"] || 0,
            completion_tokens: ev["completion"] || 0,
            cache_read_tokens: ev["cacheRead"] || 0,
            cache_write_tokens: ev["cacheWrite"] || 0,
            cache_hit_share: (ev["cacheHitShare"] || 0.0) * 1.0
          })
        end

        line = Meter.line(pid)
        Meter.stop(pid)
        line

      _op, i ->
        session(i)
    end)
  end
end

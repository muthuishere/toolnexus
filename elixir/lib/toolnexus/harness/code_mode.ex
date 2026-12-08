defmodule Toolnexus.Harness.CodeMode do
  @moduledoc """
  OPT-IN harness style: the model sees only `REPL` and `Poll` (SPEC 8D). Inside `REPL` every tool of
  the host's toolkit is an async function `ops.<name>(args)`; scripts keep their top-level
  declarations between calls, can fan out with `Promise.all` and can be detached and collected with
  `Poll`.

  It is a `Toolnexus.Harness` adapter over a `Toolnexus.CodeRuntime` (node or bun, one shared
  protocol-v1 driver). It never replaces the host's hooks or system prompt. Scripts run with the
  engine's full authority (node and bun are not sandboxes).

      {:ok, h} = Toolnexus.Harness.CodeMode.new(runtime: "auto", inner_hooks: true, hooks: host_hooks)
      client = Toolnexus.Client.with_harness(client, h)
      ...
      Toolnexus.Client.close(client)   # kills the engine children

  ## Options

    * `:runtime` — `"node"`, `"bun"` or `"auto"` (node, then bun; default). The engine is resolved and
      version-checked at creation: missing or too old is `{:error, %RuntimeUnavailableError{}}`
    * `:script_timeout_ms` — cap on one script (default 120_000). The clock pauses while a waiting
      operation is outstanding; a host watchdog enforces it even on a synchronous infinite loop by
      killing the engine child
    * `:acknowledge_trusted` — silence the one-time trusted-mode warning
    * `:inner_hooks` — route every inner `ops.x()` call through `hooks.before_tool`/`after_tool` (and so
      the host's permission gate), with the REPL call as `parent_id`. Off by default: inner calls then
      run the toolkit directly. `:hooks` are the host's hooks (a harness is not handed them, so pass the
      same set you gave the client)
    * `:tools` — a toolkit; lets the system prompt list the operations (otherwise the REPL tool
      description carries the list, built per run from the toolkit the loop hands over)
    * `:max_turns` — suggested turn cap, used only when the host set none
    * `:state_dir` — overrides the toolnexus state directory (driver copy, process ledger)
    * `:code_runtime` — a ready `%Toolnexus.CodeRuntime{}` (tests, custom config); `:runtime` is ignored
    * `:command` — engine binary for the selected runtime; `:runtime_config` — extra
      `Toolnexus.CodeRuntime.new/2` config (`:look_path`, `:exec`, ...)

  Creating the adapter also runs a quiet sweep that kills children left by dead hosts. The engine
  child itself is spawned on the first REPL call, owned by the process that created the adapter.
  """

  @behaviour Toolnexus.Harness

  alias Toolnexus.CodeRuntime
  alias Toolnexus.CodeRuntime.{Ledger, Session, SessionLostError}
  alias Toolnexus.{Context, Harness, Tool, ToolResult, Toolkit}

  @warned_key {__MODULE__, :warned}

  @prompt_text "You have two tools: REPL and Poll. REPL runs JavaScript (node or bun). Every capability is an async function ops.<name>(args) that returns a string; use await, and Promise.all to run calls in parallel. Top-level const, let and function declarations persist between REPL calls. print(...) prints a line; the value of the last expression is returned too. Set detach=true to run long work in the background, then call Poll to collect its output. A run that throws returns \"error: <message>\"."

  defstruct [:opts, :rt, :own_rt, :st, :owner]

  @type t :: %__MODULE__{}

  @doc "The system prompt text this style adds."
  def prompt_text, do: @prompt_text

  @doc false
  def reset_warning, do: :persistent_term.erase(@warned_key)

  @doc "Build the adapter; the engine is resolved here, not on the model's first call."
  @spec new(keyword() | map() | nil) :: {:ok, t()} | {:error, Exception.t()}
  def new(opts \\ []) do
    opts = opts |> Kernel.||([]) |> Map.new()
    warn_once(opts)

    rt_result =
      case opts[:code_runtime] do
        %CodeRuntime{} = rt ->
          {:ok, rt, false}

        _ ->
          cfg =
            (opts[:runtime_config] || [])
            |> Keyword.put_new(:state_dir, opts[:state_dir])
            |> Keyword.put_new(:default_timeout_ms, opts[:script_timeout_ms])
            |> Keyword.put_new(:command, opts[:command])

          case CodeRuntime.new(opts[:runtime] || "auto", cfg) do
            {:ok, rt} ->
              Ledger.sweep_quiet(opts[:state_dir])
              {:ok, rt, true}

            {:error, _} = e ->
              e
          end
      end

    with {:ok, rt, own} <- rt_result do
      {:ok, st} = Agent.start(fn -> init_state(opts[:tools]) end)
      {:ok, %__MODULE__{opts: opts, rt: rt, own_rt: own, st: st, owner: self()}}
    end
  end

  @doc "Like `new/1`, raising on error."
  def new!(opts \\ []) do
    case new(opts) do
      {:ok, h} -> h
      {:error, e} -> raise e
    end
  end

  defp init_state(tools) do
    %{base: nil, tools: %{}, op_key: nil, sess: nil, pending: [], finished: %{}, inner: 0, closed: false}
    |> set_base(tools)
  end

  defp set_base(s, nil), do: s

  defp set_base(s, tk) do
    tk = Harness.to_toolkit(tk)

    tools =
      for t <- tk.tools, t.name not in ["REPL", "Poll"], into: %{}, do: {t.name, t}

    %{s | base: tk, tools: tools}
  end

  defp warn_once(opts) do
    unless opts[:acknowledge_trusted] == true or :persistent_term.get(@warned_key, false) do
      :persistent_term.put(@warned_key, true)

      msg =
        "toolnexus/codemode: trusted mode - scripts run in node/bun with full authority" <>
          if opts[:inner_hooks],
            do: "; inner ops calls pass before_tool/after_tool (inner_hooks)",
            else:
              "; calls made inside REPL scripts do not pass before_tool/after_tool or permission gating, only the outer REPL call does (set inner_hooks to route them)"

      IO.puts(:stderr, msg <> ". Set acknowledge_trusted to silence.")
    end

    :ok
  end

  @doc "The resolved runtime (name and version), for diagnostics."
  def runtime(%__MODULE__{rt: rt}), do: rt

  # ---- Toolnexus.Harness ---------------------------------------------------

  @impl true
  def tools(%__MODULE__{st: st} = h, base) do
    Agent.update(st, fn s ->
      if base.tools != [] or s.base == nil, do: set_base(s, base), else: s
    end)

    out = Harness.map_tools(base, fn _ -> :drop end)
    Toolkit.register(out, [repl_tool(h), poll_tool(h)])
  end

  @impl true
  def prompt(%__MODULE__{opts: o} = h, base) do
    p = if o[:tools], do: @prompt_text <> "\n\nOperations:\n" <> op_list(h), else: @prompt_text
    if base in [nil, ""], do: p, else: base <> "\n\n" <> p
  end

  @impl true
  def hooks(_), do: nil

  @impl true
  def client_overrides(%__MODULE__{opts: o}), do: %{max_turns: o[:max_turns]}

  @impl true
  def close(%__MODULE__{st: st, rt: rt, own_rt: own}) do
    sess =
      try do
        Agent.get_and_update(st, fn s ->
          if s.closed, do: {nil, s}, else: {s.sess, %{s | closed: true, sess: nil}}
        end)
      catch
        :exit, _ -> nil
      end

    if sess, do: Session.close(sess)
    if own, do: CodeRuntime.close(rt)
    :ok
  end

  # ---- operations ----------------------------------------------------------

  defp signature(%Tool{} = t) do
    props = (t.input_schema || %{})["properties"] || %{}
    req = (t.input_schema || %{})["required"] || []
    keys = props |> Map.keys() |> Enum.sort()
    parts = Enum.filter(keys, &(&1 in req)) ++ Enum.map(Enum.reject(keys, &(&1 in req)), &(&1 <> "?"))
    s = t.name <> "({" <> Enum.join(parts, ", ") <> "})"

    case first_line(t.description) do
      "" -> s
      d -> s <> " - " <> d
    end
  end

  defp first_line(nil), do: ""

  defp first_line(s) do
    s = s |> String.trim() |> String.split("\n") |> hd()
    if String.length(s) > 100, do: String.slice(s, 0, 100) <> "...", else: s
  end

  defp op_list(%__MODULE__{st: st}) do
    st
    |> Agent.get(& &1.tools)
    |> Map.values()
    |> Enum.sort_by(& &1.name)
    |> Enum.map_join("\n", &("- ops." <> signature(&1)))
  end

  defp ops_for(h, tools) do
    for {name, t} <- Enum.sort_by(tools, &elem(&1, 0)) do
      %{name: name, description: t.description, schema: t.input_schema, handler: handler(h, name)}
    end
  end

  # One operation: through the host's hooks when inner_hooks is on, directly on the toolkit otherwise.
  defp handler(%__MODULE__{st: st, opts: o} = h, name) do
    fn info, args ->
      {base, tool} = Agent.get(st, &{&1.base, &1.tools[name]})

      res =
        cond do
          base == nil -> %ToolResult{output: "operation #{inspect(name)}: no toolkit", is_error: true}
          o[:inner_hooks] && o[:hooks] -> via_hooks(h, base, tool, name, args, info)
          true -> Toolkit.execute(base, name, args, %Context{call_id: to_string(info.id)})
        end

      if res.is_error, do: {:error, res.output}, else: {:ok, res.output}
    end
  end

  defp via_hooks(%__MODULE__{st: st, opts: o}, base, tool, name, args, info) do
    hooks = o[:hooks]
    parent = info.meta || "repl"
    n = Agent.get_and_update(st, fn s -> {s.inner + 1, %{s | inner: s.inner + 1}} end)
    id = "#{parent}.#{n}"
    ctx = %Context{call_id: id}

    before =
      case hooks[:before_tool] do
        f when is_function(f, 1) ->
          f.(%{name: name, args: args, id: id, parent_id: parent, turn: nil, hints: tool && tool.hints})

        _ ->
          nil
      end

    case before do
      %{result: %ToolResult{} = r} ->
        # denied or answered by the gate; after_tool does not run
        r

      _ ->
        args = with %{args: %{} = a} <- before, do: a, else: (_ -> args)
        res = Toolkit.execute(base, name, args, ctx)

        case hooks[:after_tool] do
          f when is_function(f, 1) ->
            case f.(%{name: name, args: args, result: res, id: id, parent_id: parent, turn: nil}) do
              %{result: %ToolResult{} = r} -> r
              _ -> res
            end

          _ ->
            res
        end
    end
  end

  # The live session, opened (or reopened after a lost one) and taught the current operations.
  defp session(%__MODULE__{st: st, rt: rt, owner: owner} = h) do
    Agent.get_and_update(
      st,
      fn s ->
        key = s.tools |> Map.keys() |> Enum.sort()

        cond do
          s.closed ->
            {{:error, "codemode: harness is closed"}, s}

          s.sess == nil ->
            case CodeRuntime.open(rt, ops_for(h, s.tools), owner: owner) do
              {:ok, pid} -> {{:ok, pid}, %{s | sess: pid, op_key: key}}
              {:error, e} -> {{:error, e}, s}
            end

          key != s.op_key ->
            case Session.set_operations(s.sess, ops_for(h, s.tools)) do
              :ok -> {{:ok, s.sess}, %{s | op_key: key}}
              {:error, e} -> {{:error, e}, s}
            end

          true ->
            {{:ok, s.sess}, s}
        end
      end,
      60_000
    )
  end

  defp drop_session(%__MODULE__{st: st}, lost) do
    Agent.update(st, fn s -> if s.sess == lost, do: %{s | sess: nil, pending: []}, else: s end)
    Session.close(lost)
  end

  # ---- REPL ----------------------------------------------------------------

  defp repl_tool(%__MODULE__{opts: o, st: st} = h) do
    desc =
      "Run JavaScript. Every capability is ops.<name>(args); declarations persist between calls. detach=true runs in the background; collect with Poll."

    desc =
      if o[:tools] == nil and Agent.get(st, &(map_size(&1.tools) > 0)),
        do: desc <> " Operations:\n" <> op_list(h),
        else: desc

    %Tool{
      name: "REPL",
      source: "custom",
      description: desc,
      input_schema: %{
        "type" => "object",
        "required" => ["code"],
        "properties" => %{"code" => %{"type" => "string"}, "detach" => %{"type" => "boolean"}}
      },
      execute: fn args, ctx -> exec_repl(h, args, ctx) end
    }
  end

  defp exec_repl(h, args, ctx) do
    call_id = ctx && ctx.call_id
    detach = args["detach"] == true

    with {:ok, s} <- session(h) do
      run_opts = [timeout_ms: h.opts[:script_timeout_ms], detach: detach, meta: call_id]

      case Session.run(s, to_string(args["code"]), run_opts) do
        {:ok, res} when detach ->
          Agent.update(h.st, fn st ->
            fin = if res.detached, do: st.finished, else: Map.put(st.finished, res.handle, format(res))
            %{st | pending: st.pending ++ [res.handle], finished: fin}
          end)

          %ToolResult{output: "script #{res.handle} detached; call Poll"}

        {:ok, res} ->
          %ToolResult{output: format(res), is_error: res.status != "done"}

        {:error, %SessionLostError{} = lost} ->
          drop_session(h, s)
          msg = if lost.timeout, do: "error: script timed out (#{lost.reason})", else: "error: #{lost.reason}"
          %ToolResult{output: msg <> "; the session state was lost", is_error: true}

        {:error, e} ->
          %ToolResult{output: "error: " <> err_text(e), is_error: true}
      end
    else
      {:error, e} -> %ToolResult{output: "error: " <> err_text(e), is_error: true}
    end
  end

  defp err_text(e) when is_exception(e), do: Exception.message(e)
  defp err_text(e) when is_binary(e), do: e
  defp err_text(e), do: inspect(e)

  @doc false
  def format(r) do
    out =
      Enum.map(r.events, &(&1 <> "\n")) ++
        case r.status do
          "done" ->
            case r.value do
              nil -> []
              v when is_binary(v) -> [v <> "\n"]
              v -> [Jason.encode!(v) <> "\n"]
            end

          "check" ->
            ["error: check failed\n" | Enum.map(r.diagnostics, &(CodeRuntime.diagnostic_to_string(&1) <> "\n"))]

          "timeout" ->
            ["error: script timed out\n"]

          "cancelled" ->
            ["error: cancelled\n"]

          _ ->
            ["error: " <> (r.error || r.status) <> "\n"]
        end

    case out |> IO.iodata_to_binary() |> String.trim() do
      "" -> "(no output)"
      s -> s
    end
  end

  # ---- Poll ----------------------------------------------------------------

  defp poll_tool(h) do
    %Tool{
      name: "Poll",
      source: "custom",
      description: "Wait for detached scripts to finish and return their output.",
      input_schema: %{
        "type" => "object",
        "properties" => %{
          "handle" => %{"type" => "string", "description" => "one script (default: all detached scripts)"},
          "wait" => %{
            "type" => "boolean",
            "description" => "wait for completion (default true); false returns what is available now"
          }
        }
      },
      execute: fn args, _ctx -> exec_poll(h, args) end
    }
  end

  defp exec_poll(h, args) do
    {s, pending} = Agent.get(h.st, &{&1.sess, &1.pending})
    handles = if is_binary(args["handle"]) and args["handle"] != "", do: [args["handle"]], else: pending
    wait = args["wait"] != false

    if handles == [] do
      %ToolResult{output: "(no pending events)"}
    else
      case poll_all(h, s, handles, wait, []) do
        {:error, res} -> res
        {:ok, []} -> %ToolResult{output: "(no pending events)"}
        {:ok, lines} -> %ToolResult{output: Enum.join(lines, "\n")}
      end
    end
  end

  defp poll_all(_h, _s, [], _wait, acc), do: {:ok, Enum.reverse(acc)}

  defp poll_all(h, s, [handle | rest], wait, acc) do
    fin = Agent.get_and_update(h.st, fn st -> Map.pop(st.finished, handle) |> then(fn {v, f} -> {v, %{st | finished: f}} end) end)

    cond do
      fin != nil ->
        forget(h, handle)
        poll_all(h, s, rest, wait, ["script #{handle}: #{fin}" | acc])

      s == nil ->
        forget(h, handle)
        poll_all(h, s, rest, wait, acc)

      true ->
        case poll_one(s, handle, wait) do
          {:lost, lost} ->
            drop_session(h, s)
            {:error, %ToolResult{output: "error: #{lost.reason}; the session state was lost", is_error: true}}

          {:error, e} ->
            forget(h, handle)
            poll_all(h, s, rest, wait, ["script #{handle}: error: #{err_text(e)}" | acc])

          {:running, r} ->
            acc = if r.events == [], do: acc, else: ["script #{handle} (running): #{Enum.join(r.events, "\n")}" | acc]
            poll_all(h, s, rest, wait, acc)

          {:done, r} ->
            forget(h, handle)
            poll_all(h, s, rest, wait, ["script #{handle}: #{format_poll(r)}" | acc])
        end
    end
  end

  defp poll_one(s, handle, wait) do
    case Session.poll(s, handle, if(wait, do: 5000, else: 0)) do
      {:ok, %{done: true} = r} -> {:done, r}
      {:ok, r} when wait -> poll_one_more(s, handle, r)
      {:ok, r} -> {:running, r}
      {:error, %SessionLostError{} = lost} -> {:lost, lost}
      {:error, e} -> {:error, e}
    end
  end

  # waiting: keep polling until the script finishes, keeping the events seen on the way
  defp poll_one_more(s, handle, prev) do
    case poll_one(s, handle, true) do
      {:done, r} -> {:done, %{r | events: prev.events ++ r.events}}
      other -> other
    end
  end

  defp format_poll(r) do
    r = if r.status != "done" and r.error in [nil, ""], do: %{r | error: r.status}, else: r
    format(r)
  end

  defp forget(h, handle),
    do: Agent.update(h.st, fn st -> %{st | pending: List.delete(st.pending, handle)} end)
end

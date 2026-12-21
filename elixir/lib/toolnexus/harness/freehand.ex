defmodule Toolnexus.Harness.Freehand.ShellMissingError do
  @moduledoc "The configured shell is not installed; raised at creation, not on the model's first call."
  defexception [:shell, :message]

  @impl true
  def exception(opts) do
    shell = opts[:shell]
    %__MODULE__{shell: shell, message: "toolnexus/freehand: shell #{inspect(shell)} not found on PATH"}
  end
end

defmodule Toolnexus.Harness.Freehand.History do
  @moduledoc """
  The shared state of the `history` tool and its prune hook: the call ids the model asked to
  drop, queued until the next batch boundary, and the ids already stubbed (re-applied every turn
  so the prompt prefix stays stable). Stubbing never removes a message, so no tool result is
  orphaned. Exported as a building block for hosts that compose their own harness.
  """

  alias Toolnexus.{Tool, ToolResult}

  @doc """
  Start the state. `every` is the batch size: queued drops are applied at most once per that many
  model calls (counted from the first call); `<= 1` applies on the next call. `on_prune` is
  `(%{turn:, stubbed: [ids]} -> any)` or `nil`.
  """
  @spec start(pos_integer(), (map() -> any()) | nil) :: pid()
  def start(every, on_prune \\ nil) do
    {:ok, pid} =
      Agent.start(fn ->
        %{every: max(every, 1), on_prune: on_prune, pending: [], prune_all: false, applied: MapSet.new(), turn: 0, last_apply: 0}
      end)

    pid
  end

  @doc "Stop the state (idempotent)."
  def stop(pid) do
    if Process.alive?(pid), do: Agent.stop(pid)
    :ok
  catch
    :exit, _ -> :ok
  end

  def stub_text(id), do: "[pruned by model: call " <> id <> "]"

  @doc """
  The model-facing `history` tool. `{"drop": [call ids]}` queues those tool results to be replaced
  by stubs; the deprecated `{"prune": true}` queues every tool result outside the last two
  messages. The result's `metadata.history` carries the queued ids so a host's `after_tool` hook
  (which also sees the call's own id) can audit what the model dropped.
  """
  @spec tool(pid()) :: Tool.t()
  def tool(h) do
    %Tool{
      name: "history",
      source: "custom",
      description:
        "Drop stale tool output from your own context. Pass drop=[call ids] to replace those tool results with short stubs (applied in batches, not immediately).",
      input_schema: %{
        "type" => "object",
        "properties" => %{
          "drop" => %{
            "type" => "array",
            "items" => %{"type" => "string"},
            "description" => "tool call ids whose results to stub"
          },
          "prune" => %{
            "type" => "boolean",
            "description" => "deprecated: stub every tool result except the last two messages"
          }
        }
      },
      execute: fn args, _ctx ->
        ids =
          case args["drop"] do
            l when is_list(l) -> l |> Enum.map(&String.trim(to_string(&1))) |> Enum.reject(&(&1 == ""))
            _ -> []
          end

        prune = args["prune"] == true

        if ids == [] and not prune do
          %ToolResult{output: "nothing to drop: pass drop=[call ids]", is_error: true}
        else
          Agent.update(h, fn s ->
            %{s | pending: s.pending ++ ids, prune_all: s.prune_all or prune}
          end)

          %ToolResult{
            output: "ok: #{length(ids)} tool result(s) queued to be stubbed",
            metadata: %{history: %{drop: if(ids == [], do: nil, else: ids), pruneAll: prune}}
          }
        end
      end
    }
  end

  @doc """
  The prune hook map (`before_llm`): it rewrites the outgoing messages so applied ids carry
  stubs. Queued ids are applied only when at least `every` model calls have passed since the last
  batch, so the prefix changes rarely.
  """
  @spec hook(pid()) :: map()
  def hook(h) do
    %{
      before_llm: fn ev ->
        msgs = ev.messages

        {out, note} =
          Agent.get_and_update(h, fn s ->
            s = %{s | turn: s.turn + 1}

            {stubbed, s} =
              if (s.pending != [] or s.prune_all) and s.turn - s.last_apply >= s.every do
                apply_batch(s, msgs)
              else
                {[], s}
              end

            if MapSet.size(s.applied) == 0 do
              {{nil, nil}, s}
            else
              {out, n} = stub_messages(msgs, s.applied)
              note = if stubbed != [], do: {s.on_prune, %{turn: s.turn, stubbed: stubbed}}
              {{if(n > 0, do: out), note}, s}
            end
          end)

        with {f, event} when is_function(f, 1) <- note, do: f.(event)
        if out, do: %{messages: out}, else: nil
      end
    }
  end

  defp apply_batch(s, msgs) do
    present = result_ids(msgs)
    want = MapSet.new(s.pending)

    want =
      if s.prune_all,
        do: Enum.reduce(result_ids(Enum.take(msgs, max(0, length(msgs) - 2))), want, &MapSet.put(&2, &1)),
        else: want

    new = present |> Enum.filter(&(MapSet.member?(want, &1) and not MapSet.member?(s.applied, &1)))
    applied = Enum.reduce(new, s.applied, &MapSet.put(&2, &1))
    {Enum.sort(new), %{s | applied: applied, pending: [], prune_all: false, last_apply: s.turn}}
  end

  @doc "Call ids of tool results in transcript order, for both the OpenAI and Anthropic transcript shapes."
  def result_ids(msgs) do
    Enum.flat_map(msgs, fn
      %{"role" => "tool", "tool_call_id" => id} when is_binary(id) and id != "" ->
        [id]

      %{"role" => "tool"} ->
        []

      m when is_map(m) ->
        for %{"type" => "tool_result", "tool_use_id" => id} <- blocks(m["content"]),
            is_binary(id) and id != "",
            do: id

      _ ->
        []
    end)
  end

  defp blocks(c) when is_list(c), do: Enum.filter(c, &is_map/1)
  defp blocks(_), do: []

  @doc "A copy of `msgs` with the given ids' results replaced by stubs, and how many were replaced."
  def stub_messages(msgs, ids) do
    Enum.map_reduce(msgs, 0, fn
      %{"role" => "tool", "tool_call_id" => id} = m, n ->
        if MapSet.member?(ids, id), do: {Map.put(m, "content", stub_text(id)), n + 1}, else: {m, n}

      m, n when is_map(m) ->
        case m["content"] do
          bs when is_list(bs) ->
            {nb, k} =
              Enum.map_reduce(bs, 0, fn
                %{"type" => "tool_result", "tool_use_id" => id} = b, k when is_binary(id) ->
                  if MapSet.member?(ids, id), do: {Map.put(b, "content", stub_text(id)), k + 1}, else: {b, k}

                b, k ->
                  {b, k}
              end)

            if k > 0, do: {Map.put(m, "content", nb), n + k}, else: {m, n}

          _ ->
            {m, n}
        end

      m, n ->
        {m, n}
    end)
  end
end

defmodule Toolnexus.Harness.Freehand.Meter do
  @moduledoc false
  # Keeps the previous llm call's usage and renders the one-line meter.

  def start(cost), do: elem(Agent.start(fn -> %{cost: cost, last: nil} end), 1)

  def stop(pid) do
    if Process.alive?(pid), do: Agent.stop(pid)
    :ok
  catch
    :exit, _ -> :ok
  end

  def observe(pid, %{event: "llm", status: status} = ev) when status != "error" do
    prompt = ev[:prompt_tokens] || 0
    cr = ev[:cache_read_tokens] || 0
    cw = ev[:cache_write_tokens] || 0
    share = ev[:cache_hit_share] || 0.0

    ctx =
      if share > 0 and cr > 0, do: round(cr / share), else: prompt + cw

    u = %{
      model: ev[:model],
      context_tokens: ctx,
      prompt_tokens: prompt,
      completion_tokens: ev[:completion_tokens] || 0,
      cache_read_tokens: cr,
      cache_write_tokens: cw,
      cache_hit_share: share
    }

    Agent.update(pid, &%{&1 | last: u})
  end

  def observe(_pid, _ev), do: :ok

  def line(pid) do
    %{cost: cost, last: u} = Agent.get(pid, & &1)

    if u == nil do
      ""
    else
      cache =
        if u.cache_read_tokens + u.cache_write_tokens > 0,
          do: Toolnexus.Harness.Freehand.Fmt.fixed(u.cache_hit_share * 100, 0) <> "%",
          else: "n/a"

      usd =
        case is_function(cost, 1) && cost.(u) do
          {:ok, v} when is_number(v) -> "$" <> Toolnexus.Harness.Freehand.Fmt.fixed(v, 4)
          _ -> "n/a"
        end

      "[meter] context #{human(u.context_tokens)} tokens | cache hit #{cache} | cost #{usd}"
    end
  end

  defp human(n) when n >= 1000 do
    s = Toolnexus.Harness.Freehand.Fmt.fixed(n / 1000, 1)
    String.replace_suffix(s, ".0", "") <> "k"
  end

  defp human(n), do: Integer.to_string(n)

  # Appends the meter line as a trailing user message of the outgoing request only (never
  # stored), so the cached prefix is untouched. Nothing is added before the first call has
  # reported usage.
  def hook(pid) do
    %{
      before_llm: fn ev ->
        case line(pid) do
          "" -> nil
          l -> %{messages: ev.messages ++ [%{"role" => "user", "content" => l}]}
        end
      end
    }
  end
end

defmodule Toolnexus.Harness.Freehand do
  @moduledoc """
  OPT-IN harness style modelled on Microsoft's FreeHand: the model gets a shell, its own context and a
  meter, and decides everything else (SPEC 8D freehand). It is a `Toolnexus.Harness` adapter: it runs
  over the HOST's client (HTTP or in-process) and the HOST's toolkit, appends to the host's system
  prompt, chains after the host's hooks, and registers `bash` as a normal toolkit tool so permission
  rules, `before_tool`/`after_tool` hooks and turn cancellation apply to it.

      {:ok, client} = Toolnexus.Harness.Freehand.attach(client, acknowledge_trusted: true)
      Toolnexus.Client.run(client, "...", host_toolkit)   # MCP tools and skills stay reachable

  By default the model sees exactly ONE tool, `bash` (plus the host's relay tools; `history` with
  `:keep_history_tool`). Every other host tool (MCP, custom, native, HTTP, A2A, media, skill) stays
  callable from bash through the `tn-tool` command: `tn-tool list [PREFIX] | help NAME | call NAME
  '<json>'`, over FIFOs in a private 0700 directory (no network listener), gated by the host's hooks
  like a model call. The model's context is the file `<state dir>/transcript.json`: the harness writes
  it after every turn, and when the model edits it with bash, the edited version is what is sent next
  (an edit that cannot be loaded is refused with a note; one the provider rejects is rolled back). The
  host's conversation store keeps the unedited messages. After every call a one-line meter note says
  turn, context size, tokens, cost and elapsed time. `:keep_tools` restores the 0.32 surface.

  ## Options

    * `:dir` - working directory of bash
    * `:shell` - command prefix, default `["bash", "-lc"]`. It may run commands elsewhere (`["docker",
      "exec", "-i", "c", "bash", "-lc"]`); then set `:transcript_path_in_shell`. A missing shell is
      `{:error, %ShellMissingError{}}` at creation
    * `:acknowledge_trusted` - silences the one-time trusted-mode warning; it does NOT bypass any gate
    * `:prompt` / `:prompt_mode` - replace the pinned prompt (it may use `{transcript_path}`); place it
      `:append` (default), `:prepend` or `:replace`
    * `:keep_tools` - the 0.32 surface: every host tool stays a model tool, bash replaces the builtin
      bash, history is added, no bridge, no transcript file
    * `:keep_history_tool` - add the `history` tool (and its sentence) to the one-tool surface
    * `:model_tools` - host tool names that stay model tools beside bash (not bridged)
    * `:hide_other_builtins` - only read under `:keep_tools`: drop the other builtin tools
    * `:hooks` - a hooks map gating calls made through tn-tool; by default the host hooks of the client
      running the run (`RunInfo.host_hooks`); with neither the calls run directly
    * `:prune_every_turns` / `:on_prune` - batch history drops (default 4; 1 = next call)
    * `:keep_host_compaction` - leave stop recovery on (by default it is turned off; the host's reactive
      overflow compaction stays either way)
    * `:max_turns` - suggested when the host set none; a host `:max_turns` always wins
    * `:state_dir` - holds transcript.json, blobs/ and outputs/. Unset: a private directory per run,
      removed on close. Set: used as given (a subdirectory per conversation id), kept on close, and a
      resumed conversation continues from it
    * `:default_timeout_s` (120), `:tool_output_max_chars` (40000; negative = no cap), `:image_max_bytes`
      (20 MiB)
    * `:no_meter`, `:cost` (`(usage -> {:ok, usd} | :unknown)`), `:context_window`, `:on_meter`,
      `:on_transcript_edit`
    * `:exclude_env` - glob patterns of environment variables removed from bash's environment
    * `:transcript_path_in_shell` - the transcript path the prompt names, when the shell sees the state
      directory under another path
  """

  @behaviour Toolnexus.Harness

  alias Toolnexus.Harness
  alias Toolnexus.Harness.Freehand.{Bash, Bridge, ContextBlock, History, Meter, Run, ShellMissingError, Transcript}
  alias Toolnexus.Harness.Shell
  alias Toolnexus.{Client, Tool, ToolResult, Toolkit}

  @placeholder "{transcript_path}"
  @prompt_p1 "You are a coding agent running inside a minimal framework: one loop sends this conversation to you, runs the tool you call, and appends its result. Nothing else is decided for you. How you approach the task, how you use your context and when you stop are yours to manage; do the task as efficiently and accurately as you can."
  @prompt_p2 "Tool: bash. Set timeout_s for a slow command; for a long job, start it detached and log to a file (nohup CMD > LOG 2>&1 &), then read the log later."
  @prompt_p3 "Your context is the file {transcript_path}, written by the framework after every turn. You can edit it with bash to remove, shorten or reorganize anything; if the file changed, your version is what is sent next. Keep it small and relevant. To look at an image, add {\"type\":\"image\",\"url\":\"file:///path/to/image.png\"} as a part of an item in that file; you will see it on the next turn."
  @prompt_p4 "After every turn the framework appends one line with the turn number, the context size, tokens and cost so far, and elapsed time. When the task is done, reply without calling a tool: that reply ends the task, so say what was produced and where."
  @history_sentence "Your context is also yours to prune with the history tool: history drop=[call ids] stubs those tool results."

  @system_prompt Enum.join([@prompt_p1, @prompt_p2, @prompt_p3, @prompt_p4], "\n\n")
  @system_prompt_with_history Enum.join([@prompt_p1, @prompt_p2, @prompt_p3, @history_sentence, @prompt_p4], "\n\n")

  @prompt "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly."
  @adapter_prompt "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly."

  @warning "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledge_trusted to silence."
  @hooks_notice "toolnexus/freehand: calls made through tn-tool pass Options.Hooks or the hooks of the client the adapter is layered on; with neither they run ungated"

  @warned_key {__MODULE__, :warned}
  @hooks_warned_key {__MODULE__, :hooks_warned}

  defstruct [:opts, :shell, :history, :meter, :hooks, :ast, :cfg, :seq]

  @type t :: %__MODULE__{}

  @doc "The pinned freehand system prompt (`{transcript_path}` is replaced per run)."
  def system_prompt, do: @system_prompt
  @doc "`system_prompt/0` with the history tool's sentence (`:keep_history_tool`)."
  def system_prompt_with_history, do: @system_prompt_with_history
  @doc "The sentence added after the third paragraph with `:keep_history_tool`."
  def history_sentence, do: @history_sentence
  @doc "The only placeholder of the system prompt."
  def transcript_placeholder, do: @placeholder
  @doc "The notice printed once per process by `new/1` when no `:hooks` is set."
  def hooks_notice, do: @hooks_notice

  @doc "The 0.32 prompt used under `:keep_tools` with `:hide_other_builtins`."
  def prompt, do: @prompt

  @doc "The 0.32 default prompt text under `:keep_tools` (adds bash and history to whatever else the host provides)."
  def adapter_prompt, do: @adapter_prompt

  @doc false
  def reset_warning do
    :persistent_term.erase(@warned_key)
    :persistent_term.erase(@hooks_warned_key)
  end

  @doc "The bash tool's description."
  def bash_description, do: Bash.description()

  @doc "The context-block line naming the `n` bridged tools and the MCP servers they come from."
  def tools_line(n, servers), do: ContextBlock.tools_line(n, servers)

  @doc "Build the adapter. Fails with `%ShellMissingError{}` when the shell is absent."
  @spec new(keyword() | map() | nil) :: {:ok, t()} | {:error, Exception.t()}
  def new(opts \\ []) do
    with {:ok, h} <- build(opts) do
      warn_once(h.opts[:acknowledge_trusted])

      if h.opts[:keep_tools] != true and h.opts[:hooks] == nil and not :persistent_term.get(@hooks_warned_key, false) do
        :persistent_term.put(@hooks_warned_key, true)
        IO.puts(:stderr, @hooks_notice)
      end

      {:ok, h}
    end
  end

  @doc "Like `new/1`, raising on error."
  def new!(opts \\ []) do
    case new(opts) do
      {:ok, h} -> h
      {:error, e} -> raise e
    end
  end

  @doc "`new/1` + `Toolnexus.Client.with_harness/2`: the host's client with freehand layered on. Calls made through tn-tool pass the client's hooks (`:hooks` overrides)."
  @spec attach(Client.t(), keyword()) :: {:ok, Client.t()} | {:error, Exception.t()}
  def attach(client, opts \\ []) do
    with {:ok, h} <- build(opts) do
      warn_once(h.opts[:acknowledge_trusted])
      {:ok, Client.with_harness(client, h)}
    end
  end

  defp warn_once(true), do: :ok

  defp warn_once(_) do
    unless :persistent_term.get(@warned_key, false) do
      :persistent_term.put(@warned_key, true)
      IO.puts(:stderr, @warning)
    end

    :ok
  end

  defp build(opts) do
    opts = opts |> Kernel.||([]) |> Map.new()
    shell = opts[:shell] |> Kernel.||(["bash", "-lc"])

    if System.find_executable(hd(shell)) == nil do
      {:error, ShellMissingError.exception(shell: hd(shell))}
    else
      every = if opts[:prune_every_turns] in [nil, 0], do: 4, else: opts[:prune_every_turns]
      history = History.start(every, opts[:on_prune])
      {:ok, ast} = Agent.start(fn -> %{bridge: nil, bridge_err: nil, runs: %{}, busy: %{}, temp_root: nil, warned: MapSet.new()} end)
      keep = opts[:keep_tools] == true
      work_dir = Path.expand(opts[:dir] || File.cwd!())

      legacy_cost =
        case opts[:meter] do
          %{cost: f} when is_function(f, 1) -> f
          _ -> nil
        end

      cfg = %{
        o: opts,
        shell: shell,
        work_dir: work_dir,
        image_max: opts[:image_max_bytes] || 0,
        no_meter: opts[:no_meter] == true,
        cost: opts[:cost] || legacy_cost,
        context_window: opts[:context_window] || 0,
        on_meter: opts[:on_meter],
        on_transcript_edit: opts[:on_transcript_edit],
        transcript_path_in_shell: if(opts[:transcript_path_in_shell] in [nil, ""], do: nil, else: opts[:transcript_path_in_shell]),
        core_text: core_text(opts),
        clock: opts[:clock] || fn -> System.monotonic_time(:millisecond) end,
        env: opts[:env_facts] || (&ContextBlock.default_env/1)
      }

      h = %__MODULE__{opts: opts, shell: shell, history: history, ast: ast, cfg: cfg, seq: :atomics.new(1, [])}

      h =
        if keep do
          {meter, hooks} =
            case opts[:meter] do
              nil ->
                {nil, [History.hook(history)]}

              m ->
                pid = Meter.start(if(is_map(m), do: m[:cost]))
                {pid, [History.hook(history), Meter.hook(pid)]}
            end

          %{h | meter: meter, hooks: Harness.chain_hooks(hooks)}
        else
          %{h | hooks: transcript_hooks(h)}
        end

      {:ok, h}
    end
  end

  # ---- prompt ----------------------------------------------------------------------

  # The prompt text `prompt/2` places: :prompt, else the pinned system prompt (with the history
  # sentence under :keep_history_tool); :keep_tools: the 0.32 adapter prompt, or the one-tool prompt
  # with :hide_other_builtins.
  @doc false
  def core_text(opts) do
    opts = if is_list(opts), do: Map.new(opts), else: opts

    cond do
      opts[:prompt] not in [nil, ""] -> opts[:prompt]
      opts[:keep_tools] != true and opts[:keep_history_tool] == true -> @system_prompt_with_history
      opts[:keep_tools] != true -> @system_prompt
      opts[:hide_other_builtins] -> @prompt
      true -> @adapter_prompt
    end
  end

  # ---- Toolnexus.Harness ----------------------------------------------------------------

  @impl true
  def tools(%__MODULE__{} = h, base), do: tools_for_run(h, nil, base)

  @impl true
  def tools_for_run(%__MODULE__{opts: o} = h, run, base) do
    base = Harness.to_toolkit(base)
    if o[:keep_tools], do: keep_tools(h, base), else: default_tools(h, run, base)
  end

  defp default_tools(%__MODULE__{opts: o} = h, run, base) do
    {bash_hints, kept, relays, bridged} =
      Enum.reduce(Toolkit.tools(base), {nil, [], [], []}, fn t, {bh, k, r, b} ->
        cond do
          keep_model_tool?(o, t.name) -> {bh, k ++ [t], r, b}
          t.name == "bash" -> {t.hints, k, r, b}
          t.source == "relay" -> {bh, k, r ++ [t], b}
          t.source == "builtin" -> {bh, k, r, b}
          true -> {bh, k, r, b ++ [t]}
        end
      end)

    {br, set, fell_back} =
      if bridged == [] do
        {nil, nil, false}
      else
        case ensure_bridge(h) do
          {:ok, br} ->
            {br, Bridge.tool_set(base, bridged), false}

          {:error, err} ->
            warn_once_ast(h, :fallback, "toolnexus/freehand: #{inspect(err)}; offering the host tools as model tools (:keep_tools) instead")
            {nil, nil, true}
        end
      end

    rs = if run, do: attach_run(h, run, base, set, fell_back)

    if fell_back do
      fallback_tools(h, base)
    else
      bash = %{bash_tool(h, br, set) | hints: bash_hints}
      out = Harness.map_tools(base, fn _ -> :drop end)
      out = Toolkit.register(out, [bash])
      out = if o[:keep_history_tool], do: Toolkit.register(out, [History.tool(h.history)]), else: out
      out = Toolkit.register(out, kept)
      out = Toolkit.register(out, relays)

      path = h.cfg.transcript_path_in_shell || if(rs, do: Transcript.transcript_path(Run.get(rs, & &1)))

      %{out | system_fn: fn system -> if path in [nil, ""], do: system, else: String.replace(system, @placeholder, path) end}
    end
  end

  defp keep_model_tool?(_o, name) when name in ["bash", "history"], do: false
  defp keep_model_tool?(o, name), do: name in List.wrap(o[:model_tools])

  # the 0.32 mapping: base with bash replacing the builtin bash in place (keeping its hints) or added
  # when absent, plus history
  defp keep_tools(%__MODULE__{opts: o, shell: shell, history: history}, base) do
    bash = bash_tool(o[:dir], shell)
    seen = :atomics.new(1, [])

    out =
      Harness.map_tools(base, fn
        %Tool{name: "bash"} = t ->
          :atomics.put(seen, 1, 1)
          {:keep, %{bash | hints: t.hints}}

        %Tool{source: "builtin"} = t ->
          if o[:hide_other_builtins], do: :drop, else: {:keep, t}

        t ->
          {:keep, t}
      end)

    out = if :atomics.get(seen, 1) == 1, do: out, else: Toolkit.register(out, [bash])
    Toolkit.register(out, [History.tool(history)])
  end

  # the keep_tools surface for a run whose bridge could not start, with the keep_tools prompt (and the
  # core skills catalog, as keep_tools sends it) in place of the freehand text `prompt/2` placed
  defp fallback_tools(%__MODULE__{opts: o, cfg: cfg} = h, base) do
    out = keep_tools(h, base)
    core = cfg.core_text
    keep = if o[:prompt] not in [nil, ""], do: o[:prompt], else: if(o[:hide_other_builtins], do: @prompt, else: @adapter_prompt)
    catalog = Toolkit.skills_prompt(base) || ""
    mode = o[:prompt_mode]

    %{
      out
      | system_fn: fn system ->
          system = swap_core(system, core, keep, mode)

          cond do
            catalog == "" -> system
            system == "" -> catalog
            true -> system <> "\n\n" <> catalog
          end
        end
    }
  end

  @doc false
  # replace the core text `prompt/2` placed in `system` with `repl`
  def swap_core(system, core, repl, mode) do
    cond do
      core == repl ->
        system

      system == core ->
        repl

      mode == :prepend and String.starts_with?(system, core <> "\n\n") ->
        repl <> binary_part(system, byte_size(core), byte_size(system) - byte_size(core))

      mode != :prepend and String.ends_with?(system, "\n\n" <> core) ->
        binary_part(system, 0, byte_size(system) - byte_size(core)) <> repl

      true ->
        case last_index(system, core) do
          nil -> system
          i -> binary_part(system, 0, i) <> repl <> binary_part(system, i + byte_size(core), byte_size(system) - i - byte_size(core))
        end
    end
  end

  defp last_index(s, sub) do
    case :binary.matches(s, sub) do
      [] -> nil
      ms -> ms |> List.last() |> elem(0)
    end
  end

  defp warn_once_ast(%__MODULE__{ast: ast}, key, msg) do
    first? =
      Agent.get_and_update(ast, fn s ->
        if MapSet.member?(s.warned, key), do: {false, s}, else: {true, %{s | warned: MapSet.put(s.warned, key)}}
      end)

    if first?, do: IO.puts(:stderr, msg)
  catch
    :exit, _ -> :ok
  end

  defp ensure_bridge(%__MODULE__{ast: ast, seq: seq, opts: o}) do
    Agent.get_and_update(
      ast,
      fn s ->
        cond do
          s.bridge != nil ->
            {{:ok, s.bridge}, s}

          s.bridge_err != nil ->
            {{:error, s.bridge_err}, s}

          true ->
            hooks = fn run -> o[:hooks] || (run[:info] && run.info.host_hooks) end

            case Bridge.start(seq, hooks) do
              {:ok, br} -> {{:ok, br}, %{s | bridge: br}}
              {:error, err} -> {{:error, err}, %{s | bridge_err: err}}
            end
        end
      end,
      :infinity
    )
  end

  @doc "The tn-tool directory: `nil` before the first run with bridged tools and after close."
  def bridge_dir(%__MODULE__{ast: ast}) do
    case Agent.get(ast, & &1.bridge) do
      nil -> nil
      br -> Bridge.dir(br)
    end
  catch
    :exit, _ -> nil
  end

  @impl true
  def prompt(%__MODULE__{opts: o, cfg: cfg}, base) do
    p = cfg.core_text

    cond do
      o[:prompt_mode] == :replace or base in [nil, ""] -> p
      o[:prompt_mode] == :prepend -> p <> "\n\n" <> base
      true -> base <> "\n\n" <> p
    end
  end

  @impl true
  def hooks(%__MODULE__{hooks: h}), do: h

  @impl true
  def client_overrides(%__MODULE__{opts: o, meter: meter, cfg: cfg} = h) do
    keep_host = o[:keep_host_compaction] == true

    if o[:keep_tools] do
      %{
        disable_compaction: not keep_host,
        disable_stop_recovery: not keep_host,
        max_turns: o[:max_turns],
        on_metric: if(meter, do: &Meter.observe(meter, &1))
      }
    else
      _ = cfg

      %{
        disable_stop_recovery: not keep_host,
        max_turns: o[:max_turns],
        on_rejected: fn ev -> on_rejected(h, ev) end
      }
    end
  end

  @impl true
  def end_run(%__MODULE__{} = h, %{id: id}), do: end_run_id(h, id)

  def end_run(_h, _), do: :ok

  @impl true
  def close(%__MODULE__{history: hist, meter: m, ast: ast}) do
    state =
      try do
        Agent.get_and_update(ast, fn s -> {s, %{s | bridge: nil, runs: %{}, busy: %{}, temp_root: nil}} end)
      catch
        :exit, _ -> nil
      end

    res =
      case state do
        nil ->
          :ok

        s ->
          Enum.each(s.runs, fn {_id, r} ->
            send(r.watcher, :stop)
            Run.stop(r.rs)
          end)

          r1 = if s.bridge, do: Bridge.close(s.bridge), else: :ok
          if s.temp_root, do: File.rm_rf(s.temp_root)
          r1
      end

    History.stop(hist)
    if m, do: Meter.stop(m)

    try do
      if Process.alive?(ast), do: Agent.stop(ast)
    catch
      :exit, _ -> :ok
    end

    if res == :ok, do: :ok, else: {:error, res}
  end

  # ---- run state ------------------------------------------------------------------------

  @doc false
  def run_for(%__MODULE__{ast: ast}, %{id: id}) do
    case Agent.get(ast, &Map.get(&1.runs, id)) do
      nil -> nil
      r -> r.rs
    end
  catch
    :exit, _ -> nil
  end

  def run_for(_, _), do: nil

  @doc false
  def safe_dir_name(id) do
    s = Regex.replace(~r/[^A-Za-z0-9._-]/, id, "_")

    if s != id or s in [".", ".."] or String.length(s) > 80 do
      <<h::binary-size(4), _::binary>> = :crypto.hash(:sha256, id)
      String.slice(s, 0, 60) <> "-" <> Base.encode16(h, case: :lower)
    else
      s
    end
  end

  # opens the run's state: its directory, the stored transcript of a resumed conversation, and the facts
  # for the first-message context block
  @doc false
  def attach_run(%__MODULE__{ast: ast, cfg: cfg} = h, run, base, set, fell_back) do
    got =
      Agent.get_and_update(
        ast,
        fn s ->
          case Map.get(s.runs, run.id) do
            %{rs: rs} ->
              {{:existing, rs}, s}

            nil ->
              case state_dir(h, s, run) do
                {:ok, dir, s} ->
                  {{:new, dir}, %{s | busy: Map.update(s.busy, dir, 1, &(&1 + 1))}}

                {:error, why, s} ->
                  {{:error, why}, s}
              end
          end
        end,
        :infinity
      )

    case got do
      {:existing, rs} ->
        rs

      {:error, why} ->
        warn_once_ast(h, :state, "toolnexus/freehand: cannot create the state directory (#{inspect(why)}); this run has no transcript.json")
        nil

      {:new, dir} ->
        st = Transcript.new(cfg, dir, run.style, context_info(base, set, fell_back)) |> Transcript.load()
        rs = Run.start(st)
        me = self()
        id = run.id

        watcher =
          spawn(fn ->
            ref = if run.pid, do: Process.monitor(run.pid)

            receive do
              {:DOWN, ^ref, :process, _, _} -> end_run_id(h, id)
              :stop -> :ok
            end
          end)

        _ = me

        Agent.update(ast, fn s -> %{s | runs: Map.put(s.runs, id, %{rs: rs, dir: dir, watcher: watcher})} end, :infinity)
        rs
    end
  catch
    :exit, _ -> nil
  end

  defp state_dir(%__MODULE__{opts: o}, s, run) do
    {base, private, s} =
      case o[:state_dir] do
        d when d in [nil, ""] ->
          case s.temp_root do
            nil ->
              root = Path.join(Path.expand(System.tmp_dir!()), "toolnexus-freehand-state-" <> Base.encode16(:crypto.strong_rand_bytes(5), case: :lower))
              File.mkdir_p(root)
              File.chmod(root, 0o700)
              {root, true, %{s | temp_root: root}}

            root ->
              {root, true, s}
          end

        d ->
          {Path.expand(d), false, s}
      end

    dir =
      cond do
        (run.conversation_id || "") != "" -> Path.join(base, safe_dir_name(run.conversation_id))
        private or Map.get(s.busy, base, 0) > 0 -> Path.join(base, safe_dir_name(run.id))
        true -> base
      end

    case File.mkdir_p(dir) do
      :ok ->
        File.chmod(dir, 0o700)
        {:ok, dir, s}

      {:error, why} ->
        {:error, why, s}
    end
  end

  defp end_run_id(%__MODULE__{ast: ast}, id) do
    r =
      Agent.get_and_update(ast, fn s ->
        case Map.get(s.runs, id) do
          nil ->
            {nil, s}

          r ->
            busy =
              case Map.get(s.busy, r.dir, 0) - 1 do
                n when n <= 0 -> Map.delete(s.busy, r.dir)
                n -> Map.put(s.busy, r.dir, n)
              end

            {r, %{s | runs: Map.delete(s.runs, id), busy: busy}}
        end
      end)

    if r do
      Run.flush(r.rs)
      Run.stop(r.rs)
      if r.watcher != self(), do: send(r.watcher, :stop)
    end

    :ok
  catch
    :exit, _ -> :ok
  end

  defp context_info(_base, nil, _), do: %{skills: [], bridged: 0, servers: []}
  defp context_info(_base, _set, true), do: %{skills: [], bridged: 0, servers: []}

  defp context_info(base, set, false) do
    skills =
      case set.by_key["skill"] do
        %Tool{source: "skill"} ->
          list = if base.skill, do: Map.get(base.skill, :skills) || [], else: []

          list
          |> Enum.map(&%{name: &1.name, description: &1.description, location: &1.location, origin: &1.origin})
          |> ContextBlock.skill_lines()

        _ ->
          []
      end

    %{skills: skills, bridged: length(set.names), servers: base |> Toolkit.mcp_status() |> Map.keys() |> Enum.sort()}
  end

  # ---- the transcript hooks ----------------------------------------------------------------

  defp transcript_hooks(%__MODULE__{opts: o, history: history} = h) do
    %{
      before_llm: fn ev ->
        case run_for(h, ev[:run]) do
          nil ->
            nil

          rs ->
            send =
              Run.update(rs, fn st ->
                {st2, send} = Transcript.before_call(st, ev.messages)
                {send, st2}
              end)

            send =
              if o[:keep_history_tool] do
                case History.hook(history).before_llm.(%{messages: send, turn: ev[:turn]}) do
                  %{messages: m} when is_list(m) -> m
                  _ -> send
                end
              else
                send
              end

            %{send: send}
        end
      end,
      after_llm: fn ev ->
        with rs when rs != nil <- run_for(h, ev[:run]) do
          Run.update(rs, fn st -> {:ok, Transcript.observe(st, ev[:model], ev[:usage] || %{})} end)
        end

        :ok
      end,
      after_round: fn ev ->
        with rs when rs != nil <- run_for(h, ev[:run]) do
          Run.update(rs, fn st -> {:ok, Transcript.sync(st, ev.messages, "after-round")} end)
        end

        nil
      end
    }
  end

  # restores the last transcript the provider accepted when it refused a request that carried an
  # adopted edit, and retries the call once with it
  defp on_rejected(h, ev) do
    case run_for(h, ev[:run]) do
      nil ->
        nil

      rs ->
        body = if is_binary(ev[:body]), do: ev[:body], else: inspect(ev[:body])

        send =
          Run.update(rs, fn st ->
            {st2, send} = Transcript.on_rejected(st, ev[:status], body)
            {send, st2}
          end)

        if send, do: %{send: send}
    end
  end

  # ---- bash ------------------------------------------------------------------------------------

  @doc "The 0.32 `bash` tool for `dir` and `shell` (a building block, and the :keep_tools tool)."
  @spec bash_tool(String.t() | nil, [String.t()]) :: Tool.t()
  def bash_tool(dir, shell) do
    %Tool{
      name: "bash",
      source: "custom",
      description: "Run a shell command; returns combined stdout/stderr.",
      input_schema: %{
        "type" => "object",
        "required" => ["command"],
        "properties" => %{
          "command" => %{"type" => "string"},
          "timeout_seconds" => %{"type" => "number"}
        }
      },
      execute: fn args, _ctx ->
        secs =
          case args["timeout_seconds"] do
            v when is_number(v) and v > 0 -> v
            _ -> 120
          end

        %ToolResult{output: Shell.run(shell, to_string(args["command"]), dir, round(secs * 1000))}
      end
    }
  end

  # The freehand shell tool. With a bridge and a non-empty set, every command gets the tn-tool
  # directory on PATH (prepended in the command itself too, since a login shell's profile may reset PATH)
  # and TOOLNEXUS_BRIDGE/_CALL_ID/_RUN in its env. Its result is the combined output cut by the output
  # cap, then a tail line; the full output is kept in <stateDir>/outputs/t<TTT>_c<K>.txt.
  defp bash_tool(%__MODULE__{opts: o, shell: shell, cfg: cfg} = h, br, set) do
    %Tool{
      name: "bash",
      source: "custom",
      description: Bash.description(),
      input_schema: Bash.schema(),
      execute: fn args, ctx ->
        secs = Bash.timeout_secs(args, o[:default_timeout_s] || 0)
        run = ctx && ctx.run
        rs = run_for(h, run)
        command = if is_binary(args["command"]), do: args["command"], else: inspect(args["command"])
        env = Bash.exclude_env(List.wrap(o[:exclude_env]))

        {env, command, leave} =
          if br && set do
            call_id = if ctx && ctx.call_id not in [nil, ""], do: ctx.call_id, else: "bash"
            dir = Bridge.dir(br)

            token =
              Bridge.enter(br, %{
                info: run,
                set: set,
                parent: call_id,
                owner: self(),
                save: fn parts -> Run.save_tool_parts(rs, parts) end
              })

            env =
              env ++
                [
                  {"TOOLNEXUS_BRIDGE", dir},
                  {"TOOLNEXUS_CALL_ID", call_id},
                  {"TOOLNEXUS_RUN", token},
                  {"PATH", dir <> ":" <> (System.get_env("PATH") || "")}
                ]

            command =
              if Bash.posix_shell?(hd(shell)),
                do: ~s(PATH="$TOOLNEXUS_BRIDGE:$PATH"; export PATH; ) <> command,
                else: command

            {env, command, fn -> Bridge.leave(br, token) end}
          else
            {env, command, fn -> :ok end}
          end

        try do
          r = Bash.run(shell, command, o[:dir], secs, env)
          out_file = if rs, do: Run.save_output(rs, r.output), else: ""

          %ToolResult{
            output:
              Bash.result(r.output, Bash.max_chars(o[:tool_output_max_chars]), out_file, r.timed_out, secs, r.code, r.elapsed_ns)
          }
        after
          leave.()
        end
      end
    }
    |> tap(fn _ -> cfg end)
  end

  @doc false
  def bash_tool_for_test(h), do: bash_tool(h, nil, nil)
end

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
            metadata: %{history: %{drop: ids, pruneAll: prune}}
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
          do: :erlang.float_to_binary(u.cache_hit_share * 100, decimals: 0) <> "%",
          else: "n/a"

      usd =
        case is_function(cost, 1) && cost.(u) do
          {:ok, v} when is_number(v) -> "$" <> :erlang.float_to_binary(v * 1.0, decimals: 4)
          _ -> "n/a"
        end

      "[meter] context #{human(u.context_tokens)} tokens | cache hit #{cache} | cost #{usd}"
    end
  end

  defp human(n) when n >= 1000 do
    s = :erlang.float_to_binary(n / 1000, decimals: 1)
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
  OPT-IN harness style modelled on Microsoft's FreeHand: a short prompt, a shell tool, and a tool
  that lets the model prune its own history (SPEC 8D). It is a `Toolnexus.Harness` adapter: it runs
  over the HOST's client (HTTP or in-process) and the HOST's toolkit, appends to the host's system
  prompt, chains after the host's hooks, and registers `bash` as a normal toolkit tool so permission
  rules, `before_tool`/`after_tool` hooks and turn cancellation apply to it.

      {:ok, client} = Toolnexus.Harness.Freehand.attach(client, acknowledge_trusted: true)
      Toolnexus.Client.run(client, "...", host_toolkit)   # MCP tools and skills stay callable

  `bash` replaces the toolkit's builtin `bash` in place (keeping its hints, so rules keyed on the
  name still apply) or is added when absent. Cancelling the turn (killing the process running it)
  kills the shell's whole process tree.

  ## Options

    * `:dir` — working directory of bash
    * `:shell` — command prefix, default `["bash", "-lc"]` (Windows is unverified: set e.g.
      `["cmd", "/C"]` yourself). A missing shell is `{:error, %ShellMissingError{}}` at creation
    * `:acknowledge_trusted` — silences the one-time trusted-mode warning; it does NOT bypass any gate
    * `:prompt` / `:prompt_mode` — text override and `:append` (default) | `:prepend` | `:replace`
    * `:hide_other_builtins` — drop the toolkit's other builtin tools (true FreeHand: one tool); MCP
      tools, skills and custom tools are kept
    * `:prune_every_turns` — batch history drops: applied at most once per this many model calls
      (default 4; 1 = next call)
    * `:on_prune` — told which ids were actually stubbed when a batch applies
    * `:meter` — `true` or `%{cost: (usage -> {:ok, usd} | :unknown)}`: one line per turn (context
      used, cache-hit share, cost) built from the previous call's llm metric event; `n/a` (never 0)
      when a field is missing
    * `:keep_host_compaction` — leave the host's `:compact_on_overflow` and `:stop_recovery` on (by
      default freehand turns them off: the model manages its own context)
    * `:max_turns` — suggested when the host set none; a host `:max_turns` always wins
  """

  @behaviour Toolnexus.Harness

  alias Toolnexus.Harness
  alias Toolnexus.Harness.Freehand.{History, Meter, ShellMissingError}
  alias Toolnexus.Harness.Shell
  alias Toolnexus.{Client, Tool, ToolResult}

  @prompt "You have one tool, bash, for a persistent shell-like environment: run commands, write scripts, inspect files. Set a timeout_seconds for slow commands. Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with stubs. Work until the task is done, then answer briefly."

  @adapter_prompt "You also have bash, for running shell commands, writing scripts and inspecting files (set timeout_seconds for slow commands). Your context is yours to manage: when old tool output is no longer needed, call history with drop=[call ids] to replace those results with short stubs. Work until the task is done, then answer briefly."

  @warning "toolnexus/freehand: trusted mode - the model runs shell commands and manages its own context (host permission rules and hooks still apply). Set acknowledge_trusted to silence."

  @warned_key {__MODULE__, :warned}

  defstruct [:opts, :shell, :history, :meter, :hooks]

  @type t :: %__MODULE__{}

  @doc "The prompt used when `:hide_other_builtins` makes bash the model's only builtin tool."
  def prompt, do: @prompt

  @doc "The default prompt text (adds bash and history to whatever else the host provides)."
  def adapter_prompt, do: @adapter_prompt

  @doc false
  def reset_warning, do: :persistent_term.erase(@warned_key)

  @doc "Build the adapter. Fails with `%ShellMissingError{}` when the shell is absent."
  @spec new(keyword() | map() | nil) :: {:ok, t()} | {:error, Exception.t()}
  def new(opts \\ []) do
    opts = opts |> Kernel.||([]) |> Map.new()
    shell = opts[:shell] |> Kernel.||(["bash", "-lc"])

    if System.find_executable(hd(shell)) == nil do
      {:error, ShellMissingError.exception(shell: hd(shell))}
    else
      warn_once(opts[:acknowledge_trusted])
      every = if opts[:prune_every_turns] in [nil, 0], do: 4, else: opts[:prune_every_turns]
      history = History.start(every, opts[:on_prune])

      {meter, hooks} =
        case opts[:meter] do
          nil ->
            {nil, [History.hook(history)]}

          m ->
            cost = if is_map(m), do: m[:cost]
            pid = Meter.start(cost)
            {pid, [History.hook(history), Meter.hook(pid)]}
        end

      {:ok, %__MODULE__{opts: opts, shell: shell, history: history, meter: meter, hooks: Harness.chain_hooks(hooks)}}
    end
  end

  @doc "Like `new/1`, raising on error."
  def new!(opts \\ []) do
    case new(opts) do
      {:ok, h} -> h
      {:error, e} -> raise e
    end
  end

  @doc "`new/1` + `Toolnexus.Client.with_harness/2`: the host's client with freehand layered on."
  @spec attach(Client.t(), keyword()) :: {:ok, Client.t()} | {:error, Exception.t()}
  def attach(client, opts \\ []) do
    with {:ok, h} <- new(opts), do: {:ok, Client.with_harness(client, h)}
  end

  defp warn_once(true), do: :ok

  defp warn_once(_) do
    unless :persistent_term.get(@warned_key, false) do
      :persistent_term.put(@warned_key, true)
      IO.puts(:stderr, @warning)
    end

    :ok
  end

  @doc "The `bash` tool for `dir` and `shell` (a building block)."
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

  # ---- Toolnexus.Harness ---------------------------------------------------

  @impl true
  def tools(%__MODULE__{opts: o, shell: shell, history: history}, base) do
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

    out = if :atomics.get(seen, 1) == 1, do: out, else: Toolnexus.Toolkit.register(out, bash)
    Toolnexus.Toolkit.register(out, History.tool(history))
  end

  @impl true
  def prompt(%__MODULE__{opts: o}, base) do
    p = o[:prompt] || if(o[:hide_other_builtins], do: @prompt, else: @adapter_prompt)

    cond do
      o[:prompt_mode] == :replace or base in [nil, ""] -> p
      o[:prompt_mode] == :prepend -> p <> "\n\n" <> base
      true -> base <> "\n\n" <> p
    end
  end

  @impl true
  def hooks(%__MODULE__{hooks: h}), do: h

  @impl true
  def client_overrides(%__MODULE__{opts: o, meter: meter}) do
    keep = o[:keep_host_compaction] == true

    %{
      disable_compaction: not keep,
      disable_stop_recovery: not keep,
      max_turns: o[:max_turns],
      on_metric: if(meter, do: &Meter.observe(meter, &1))
    }
  end

  @impl true
  def close(%__MODULE__{history: h, meter: m}) do
    History.stop(h)
    if m, do: Meter.stop(m)
    :ok
  end
end

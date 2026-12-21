defmodule Toolnexus.UnknownHarnessError do
  @moduledoc "A harness name is not registered (SPEC 8D). `name` is the missing name."
  defexception [:name, :registered, :message]

  @impl true
  def exception(opts) do
    name = opts[:name]
    reg = opts[:registered] || []

    %__MODULE__{
      name: name,
      registered: reg,
      message: "toolnexus: unknown harness #{inspect(name)} (registered: #{inspect(reg)})"
    }
  end
end

defmodule Toolnexus.HarnessApiError do
  @moduledoc "A harness was built for another `Toolnexus.Harness.api/0` and is refused at registration."
  defexception [:name, :got, :want, :message]

  @impl true
  def exception(opts) do
    %__MODULE__{
      name: opts[:name],
      got: opts[:got],
      want: opts[:want],
      message:
        "toolnexus: harness #{inspect(opts[:name])} targets harnessApi #{opts[:got]}, this build is #{opts[:want]}"
    }
  end
end

defmodule Toolnexus.Harness do
  @moduledoc """
  The seam between the tool-calling loop and a "harness style" (SPEC 8D): a small prompt plus a
  particular tool surface, such as freehand's bash or codemode's REPL. A style composes with the
  host: it adds to the host's toolkit, appends to the host's system prompt and chains after the
  host's hooks. It never replaces any of them. A client with no harness is byte-identical to one
  built before this seam existed.

  A harness is a struct whose module implements this behaviour; dispatch is on the struct:

    * `tools(h, base)` - the toolkit the loop runs for this turn: `base` (a `Toolnexus.Toolkit`, a
      list of tools or `nil`) plus the harness's tools. Called once per run; must not mutate `base`.
    * `prompt(h, base)` - receives the host's system prompt, returns the one to use.
    * `hooks(h)` - hooks chained AFTER the host's (see `chain_hooks/1`); a map or `nil`.
    * `client_overrides(h)` - options the harness wants on the client, or `nil`:
      `%{disable_compaction:, disable_stop_recovery:, max_turns:, on_metric:}`. The client merges
      them; a host's explicit `:max_turns` always wins.
    * `close(h)` - release what the harness holds. MUST be idempotent.

  Use it with `Toolnexus.Client.with_harness/2`, or `Toolnexus.Client.create/1` options `:harness`
  (a struct) or `:harness_name` + `:harness_config` (resolved from the registry; an unknown name
  raises `Toolnexus.UnknownHarnessError` at creation).

  The built-in adapters are `Toolnexus.Harness.Freehand` and `Toolnexus.Harness.CodeMode`; both are
  always registered. `register/3` adds your own; `list/0` is the doctor-style listing. The
  conformance kit adapters run against themselves is `Toolnexus.Harness.Kit`.
  """

  alias Toolnexus.Toolkit

  @api 1

  @callback tools(struct(), term()) :: Toolkit.t()
  @callback prompt(struct(), String.t()) :: String.t()
  @callback hooks(struct()) :: map() | nil
  @callback client_overrides(struct()) :: map() | nil
  @callback close(struct()) :: :ok | {:error, term()}

  # SPEC 8D.1 seam additions, both optional: a harness that implements them is asked for the run's
  # toolkit with the run's `Toolnexus.RunInfo`, and told when the run (or stream) returns.
  @callback tools_for_run(struct(), Toolnexus.RunInfo.t(), term()) :: Toolkit.t()
  @callback end_run(struct(), Toolnexus.RunInfo.t()) :: any()
  @optional_callbacks tools_for_run: 3, end_run: 2

  @doc "The version of the harness interface (`harnessApi`). An adapter built for another value is refused."
  @spec api() :: pos_integer()
  def api, do: @api

  # ---- registry ------------------------------------------------------------

  @registry_key {__MODULE__, :registry}

  defp builtins do
    %{
      "freehand" => {@api, &Toolnexus.Harness.Freehand.new/1},
      "codemode" => {@api, &Toolnexus.Harness.CodeMode.new/1}
    }
  end

  defp registry, do: Map.merge(builtins(), :persistent_term.get(@registry_key, %{}))

  @doc """
  Register a harness style under `name`. `api` is the `api/0` the adapter was built for; any other
  value is refused. `factory` is `(config -> {:ok, harness} | {:error, term})`. Registering a name
  twice replaces the earlier factory.
  """
  @spec register(String.t(), integer(), (term() -> {:ok, struct()} | {:error, term()})) ::
          :ok | {:error, Exception.t()}
  def register(name, api, factory) when is_binary(name) and name != "" and is_function(factory, 1) do
    if api == @api do
      :persistent_term.put(@registry_key, Map.put(:persistent_term.get(@registry_key, %{}), name, {api, factory}))
      :ok
    else
      {:error, Toolnexus.HarnessApiError.exception(name: name, got: api, want: @api)}
    end
  end

  @doc "Remove a registered harness (built-ins cannot be removed; this restores them if overridden)."
  @spec unregister(String.t()) :: :ok
  def unregister(name) do
    :persistent_term.put(@registry_key, Map.delete(:persistent_term.get(@registry_key, %{}), name))
    :ok
  end

  @doc "Build the harness registered under `name` with `config`."
  @spec lookup(String.t(), term()) :: {:ok, struct()} | {:error, term()}
  def lookup(name, config \\ nil) do
    case Map.fetch(registry(), name) do
      {:ok, {_api, factory}} -> factory.(config)
      :error -> {:error, Toolnexus.UnknownHarnessError.exception(name: name, registered: names())}
    end
  end

  @doc "The registered harnesses as `%{name:, api:}`, sorted by name (doctor-style listing)."
  @spec list() :: [%{name: String.t(), api: integer()}]
  def list do
    registry()
    |> Enum.map(fn {n, {api, _}} -> %{name: n, api: api} end)
    |> Enum.sort_by(& &1.name)
  end

  defp names, do: Enum.map(list(), & &1.name)

  # ---- applying a harness to a client --------------------------------------

  @doc false
  # Client.create/1: the harness named by :harness / :harness_name, or nil.
  def resolve(opts) do
    case {Keyword.get(opts, :harness), Keyword.get(opts, :harness_name)} do
      {nil, nil} ->
        nil

      {nil, name} ->
        case lookup(name, Keyword.get(opts, :harness_config)) do
          {:ok, h} -> h
          {:error, e} when is_exception(e) -> raise e
          {:error, e} -> raise ArgumentError, "toolnexus: harness #{inspect(name)}: #{inspect(e)}"
        end

      {h, _} ->
        h
    end
  end

  @doc false
  # Merge h into the client without overwriting anything the host set.
  def apply_to(client, %mod{} = h) do
    hooks = chain_hooks([client.hooks, mod.hooks(h)]) || %{}

    # RunInfo.host_hooks: the host's own hooks, before any harness's were chained on.
    host_hooks =
      if client.harnesses == [],
        do: if(map_size(client.hooks || %{}) > 0, do: client.hooks),
        else: client.host_hooks

    client = %{
      client
      | hooks: hooks,
        host_hooks: host_hooks,
        system_prompt: mod.prompt(h, client.system_prompt || ""),
        harnesses: client.harnesses ++ [h]
    }

    case mod.client_overrides(h) do
      nil -> client
      ov -> apply_overrides(client, ov)
    end
  end

  defp apply_overrides(client, ov) do
    client = if ov[:disable_compaction], do: %{client | compact_on_overflow: nil}, else: client
    client = if ov[:disable_stop_recovery], do: %{client | stop_recovery: false}, else: client

    client =
      case ov[:max_turns] do
        n when is_integer(n) and n > 0 and not client.max_turns_explicit ->
          %{client | max_turns: n, max_turns_explicit: true}

        _ ->
          client
      end

    client =
      case ov[:on_rejected] do
        mine when is_function(mine, 1) ->
          prev = client.on_rejected

          %{
            client
            | on_rejected: fn ev ->
                case if(is_function(prev, 1), do: prev.(ev)) do
                  nil -> mine.(ev)
                  o -> o
                end
              end
          }

        _ ->
          client
      end

    case ov[:on_metric] do
      mine when is_function(mine, 1) ->
        host = client.on_metric

        %{
          client
          | on_metric: fn ev ->
              if is_function(host, 1), do: host.(ev)
              mine.(ev)
            end
        }

      _ ->
        client
    end
  end

  @doc false
  # The toolkit the loop runs: every layered harness applied in order. No harness => unchanged.
  def tools(%{harnesses: []}, toolkit), do: toolkit

  def tools(%{harnesses: hs}, toolkit) do
    Enum.reduce(hs, toolkit, fn %mod{} = h, tk ->
      case mod.tools(h, to_toolkit(tk)) do
        nil -> tk
        out -> out
      end
    end)
  end

  @doc false
  # The toolkit the loop runs for ONE run: a harness that implements tools_for_run/3 gets the run's
  # RunInfo, the others get tools/2. No harness => unchanged.
  def tools_for_run(%{harnesses: []}, toolkit), do: toolkit

  def tools_for_run(%{harnesses: hs, run: run}, toolkit) do
    Enum.reduce(hs, toolkit, fn %mod{} = h, tk ->
      Code.ensure_loaded(mod)

      out =
        if function_exported?(mod, :tools_for_run, 3),
          do: mod.tools_for_run(h, run, to_toolkit(tk)),
          else: mod.tools(h, to_toolkit(tk))

      out || tk
    end)
  end

  @doc false
  # Called synchronously when a run (or stream) returns, before control goes back to the caller.
  def end_run(%{harnesses: []}), do: :ok

  def end_run(%{harnesses: hs, run: run}) do
    Enum.each(hs, fn %mod{} = h ->
      Code.ensure_loaded(mod)
      if function_exported?(mod, :end_run, 2), do: mod.end_run(h, run)
    end)

    :ok
  end

  @doc false
  def close_all(hs) do
    Enum.reduce(hs, :ok, fn %mod{} = h, first ->
      case {mod.close(h), first} do
        {{:error, _} = e, :ok} -> e
        _ -> first
      end
    end)
  end

  # ---- toolkit helpers -----------------------------------------------------

  @doc """
  Normalise a toolkit argument (a `Toolkit`, a tool list, a map with `:tools`/`:prompt`, or `nil`)
  to a `%Toolnexus.Toolkit{}`.
  """
  @spec to_toolkit(term()) :: Toolkit.t()
  def to_toolkit(%Toolkit{} = tk), do: tk
  def to_toolkit(nil), do: %Toolkit{}
  def to_toolkit(tools) when is_list(tools), do: Toolkit.register(%Toolkit{}, tools)

  def to_toolkit(%{tools: tools} = m) when is_list(tools),
    do: %{Toolkit.register(%Toolkit{}, tools) | prompt: Map.get(m, :prompt) || ""}

  def to_toolkit(_), do: %Toolkit{}

  @doc """
  A new toolkit sharing `tk`'s MCP and skill sources whose tools are `tk`'s passed through `fun` in
  order: `fun` returns `{:keep, tool}` (possibly replaced) or `:drop`. `tk` is not modified.
  """
  @spec map_tools(term(), (Toolnexus.Tool.t() -> {:keep, Toolnexus.Tool.t()} | :drop)) :: Toolkit.t()
  def map_tools(tk, fun) do
    tk = to_toolkit(tk)

    tools =
      Enum.flat_map(tk.tools, fn t ->
        case fun.(t) do
          {:keep, t2} -> [t2]
          :drop -> []
        end
      end)

    %{tk | tools: tools, by_name: Map.new(tools, &{&1.name, &1})}
  end

  # ---- hook chaining -------------------------------------------------------

  @doc """
  Compose hook maps in argument order (put the host first): `:before_llm`, `:before_tool` and
  `:after_tool` run in sequence, each seeing the previous one's rewrite (a `:before_tool`
  `result` short-circuits the rest); `:after_llm` all run; `:after_round` injections are
  concatenated. An `{:error, reason}` from `:before_llm`/`:after_round` aborts, as for a single
  hook. `nil` sets and absent keys are skipped; the result is `nil` when nothing is set and the
  single set itself when only one is.
  """
  @spec chain_hooks([map() | nil]) :: map() | nil
  def chain_hooks(hooks) do
    case Enum.filter(hooks, &(is_map(&1) and map_size(&1) > 0)) do
      [] -> nil
      [one] -> one
      live -> build_chain(live)
    end
  end

  defp build_chain(live) do
    for key <- [:before_llm, :after_llm, :before_tool, :after_tool, :after_round], reduce: %{} do
      acc ->
        case live |> Enum.map(&Map.get(&1, key)) |> Enum.filter(&is_function/1) do
          [] -> acc
          fs -> Map.put(acc, key, chain(key, fs))
        end
    end
    |> case do
      m when map_size(m) == 0 -> nil
      m -> m
    end
  end

  defp chain(:before_llm, fs) do
    fn ev ->
      Enum.reduce_while(fs, {nil, ev}, fn f, {merged, ev} ->
        case f.(ev) do
          {:error, _} = e ->
            {:halt, e}

          %{} = ov ->
            {m2, ev2} = merge_llm(merged || %{}, ev, ov)
            {:cont, {m2, ev2}}

          _ ->
            {:cont, {merged, ev}}
        end
      end)
      |> case do
        {:error, _} = e -> e
        {merged, _} -> merged
      end
    end
  end

  defp chain(:after_llm, fs) do
    fn ev ->
      Enum.each(fs, & &1.(ev))
      :ok
    end
  end

  defp chain(:before_tool, fs) do
    fn ev ->
      Enum.reduce_while(fs, {nil, ev}, fn f, {merged, ev} ->
        case f.(ev) do
          %{result: r} when r != nil -> {:halt, {Map.put(merged || %{}, :result, r), ev}}
          %{args: %{} = a} -> {:cont, {Map.put(merged || %{}, :args, a), %{ev | args: a}}}
          _ -> {:cont, {merged, ev}}
        end
      end)
      |> elem(0)
    end
  end

  defp chain(:after_tool, fs) do
    fn ev ->
      Enum.reduce(fs, {nil, ev}, fn f, {merged, ev} ->
        case f.(ev) do
          %{result: r} when r != nil -> {Map.put(merged || %{}, :result, r), %{ev | result: r}}
          _ -> {merged, ev}
        end
      end)
      |> elem(0)
    end
  end

  defp chain(:after_round, fs) do
    fn ev ->
      Enum.reduce_while(fs, nil, fn f, merged ->
        case f.(ev) do
          {:error, _} = e ->
            {:halt, e}

          %{inject: inj} when is_list(inj) ->
            {:cont, %{inject: (merged && merged.inject || []) ++ inj}}

          _ ->
            {:cont, merged}
        end
      end)
    end
  end

  defp merge_llm(merged, ev, ov) do
    {merged, ev} =
      Enum.reduce([:messages, :tools, :model], {merged, ev}, fn key, {m, e} ->
        case Map.get(ov, key) do
          v when v in [nil, ""] -> {m, e}
          v -> {Map.put(m, key, v), Map.put(e, key, v)}
        end
      end)

    # `:send` is the messages of THIS call only: a later hook's wins, and it never becomes the
    # working transcript the next hook sees.
    case Map.get(ov, :send) do
      s when is_list(s) -> {Map.put(merged, :send, s), ev}
      _ -> {merged, ev}
    end
  end
end

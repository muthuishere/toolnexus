defmodule Toolnexus.Client.ConversationStore do
  @moduledoc """
  Where `ask/4` conversations are remembered — two callbacks (SPEC §8 Conversation memory).

  A store is any struct whose module implements this behaviour; the client
  dispatches on the struct's module. Implement it for a file/db/redis provider
  to persist across processes.
  """
  @callback get(store :: struct(), id :: String.t()) :: [map()] | nil
  @callback save(store :: struct(), id :: String.t(), messages :: [map()]) :: any()
end

defmodule Toolnexus.Client.InMemoryConversationStore do
  @moduledoc "Default conversation provider — keeps transcripts in memory for the client's lifetime."
  @behaviour Toolnexus.Client.ConversationStore

  defstruct [:pid]

  @type t :: %__MODULE__{pid: pid()}

  def new do
    {:ok, pid} = Agent.start(fn -> %{} end)
    %__MODULE__{pid: pid}
  end

  # State: id => {messages, updated_at, seq}. `seq` is a monotonic save counter
  # so `list/1` orders saves made within the same clock tick deterministically.

  @impl true
  def get(%__MODULE__{pid: pid}, id) do
    Agent.get(pid, fn m ->
      case Map.get(m, id) do
        {messages, _at, _seq} -> messages
        nil -> nil
      end
    end)
  end

  @impl true
  def save(%__MODULE__{pid: pid}, id, messages) do
    seq = System.unique_integer([:monotonic])
    Agent.update(pid, &Map.put(&1, id, {messages, DateTime.utc_now(), seq}))
  end

  @doc """
  Every remembered conversation as `%{id, updated_at}` (a `DateTime`), newest
  first, ties by id ascending (SPEC §8 `list()`).
  """
  @spec list(t()) :: [%{id: String.t(), updated_at: DateTime.t()}]
  def list(%__MODULE__{pid: pid}) do
    pid
    |> Agent.get(& &1)
    |> Enum.sort_by(fn {id, {_m, _at, seq}} -> {-seq, id} end)
    |> Enum.map(fn {id, {_m, at, _seq}} -> %{id: id, updated_at: at} end)
  end

  @doc "Forget a conversation; succeeds when it is absent (SPEC §8 `delete(id)`)."
  @spec delete(t(), String.t()) :: :ok
  def delete(%__MODULE__{pid: pid}, id), do: Agent.update(pid, &Map.delete(&1, id))
end

defmodule Toolnexus.Client.RunResult do
  @moduledoc """
  Full outcome + telemetry of one `run`/`ask` (SPEC §8, §10).

  `status` is `"done"` | `"pending"` | `"incomplete"`: `"pending"` ⇒ a tool suspended
  and no `wait_for` was set (§10); `"incomplete"` ⇒ a limit stopped the run loudly
  (`max_turns` reached with the model still emitting tool calls — SPEC §7D/§10 addendum),
  never a silent `"done"`. `limit` names the limit ("maxTurns") and is set ONLY when
  `status` is `"incomplete"`.
  """
  defstruct text: "",
            messages: [],
            tool_calls: [],
            files: [],
            tool_call_count: 0,
            turns: 0,
            usage: %{prompt_tokens: 0, completion_tokens: 0, total_tokens: 0},
            model: nil,
            status: "done",
            limit: nil,
            pending: nil,
            verify: nil,
            conversation_id: "",
            resumable: false

  @type t :: %__MODULE__{
          verify: %{passed: boolean(), retries: non_neg_integer(), output: String.t()} | nil,
          conversation_id: String.t(),
          resumable: boolean(),
          text: String.t(),
          messages: [map()],
          tool_calls: [map()],
          files: [map()],
          tool_call_count: non_neg_integer(),
          turns: non_neg_integer(),
          usage: %{
            prompt_tokens: integer(),
            completion_tokens: integer(),
            total_tokens: integer()
          },
          model: String.t() | nil,
          status: String.t(),
          limit: String.t() | nil,
          pending: Toolnexus.Request.t() | nil
        }
end

defmodule Toolnexus.Client.MetricsRegistry do
  @moduledoc false
  # In-memory cumulative registry: turns the same semantic events `on_metric` sees into the
  # Prometheus counters/histograms of SPEC §8, and renders the text exposition format by hand.
  # The rendered text is BYTE-IDENTICAL across all ports.

  @duration_buckets [0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0]
  @bucket_labels ["0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10", "30", "60"]

  def new(opts \\ []) do
    starter = if opts[:link], do: &Agent.start_link/1, else: &Agent.start/1
    {:ok, pid} = starter.(fn -> initial() end)
    pid
  end

  defp initial do
    %{
      llm_requests: %{},
      llm_tokens: %{},
      llm_duration: %{},
      tool_calls: %{},
      tool_duration: %{},
      run_errors: %{}
    }
  end

  def record(pid, ev), do: Agent.update(pid, &do_record(&1, ev))

  def render(pid), do: Agent.get(pid, &do_render/1)

  # cache series appear only when the provider reported tokens, so a run without cache
  # data renders byte-identically to before.
  defp inc_cache(tokens, type, n) when is_integer(n) and n > 0,
    do: inc(tokens, label_str([{"type", type}]), n)

  defp inc_cache(tokens, _type, _n), do: tokens

  defp do_record(st, %{event: "llm"} = ev) do
    st = %{
      st
      | llm_requests:
          inc(st.llm_requests, label_str([{"model", ev.model}, {"status", ev.status}]), 1)
    }

    st =
      if ev.status == "ok" do
        tokens =
          st.llm_tokens
          |> inc(label_str([{"type", "prompt"}]), ev.prompt_tokens)
          |> inc(label_str([{"type", "completion"}]), ev.completion_tokens)
          |> inc_cache("cache_read", Map.get(ev, :cache_read_tokens, 0))
          |> inc_cache("cache_write", Map.get(ev, :cache_write_tokens, 0))

        %{st | llm_tokens: tokens}
      else
        st
      end

    %{st | llm_duration: observe(st.llm_duration, label_str([{"model", ev.model}]), ev.ms / 1000)}
  end

  defp do_record(st, %{event: "tool"} = ev) do
    key =
      label_str([
        {"tool", ev.tool},
        {"source", ev.source},
        {"is_error", to_string(ev.is_error)},
        {"pending", to_string(Map.get(ev, :pending, false))}
      ])

    %{
      st
      | tool_calls: inc(st.tool_calls, key, 1),
        tool_duration: observe(st.tool_duration, label_str([{"tool", ev.tool}]), ev.ms / 1000)
    }
  end

  defp do_record(st, %{event: "run"} = ev) do
    if Map.get(ev, :error) do
      %{st | run_errors: inc(st.run_errors, label_str([{"model", ev.model}]), 1)}
    else
      st
    end
  end

  defp do_record(st, _), do: st

  defp inc(m, key, by), do: Map.update(m, key, by, &(&1 + by))

  defp observe(m, key, seconds) do
    h =
      Map.get(m, key, %{counts: List.duplicate(0, length(@duration_buckets)), sum: 0.0, count: 0})

    counts =
      @duration_buckets
      |> Enum.zip(h.counts)
      |> Enum.map(fn {bucket, c} -> if seconds <= bucket, do: c + 1, else: c end)

    Map.put(m, key, %{counts: counts, sum: h.sum + seconds, count: h.count + 1})
  end

  defp escape_label(v) do
    v
    |> String.replace("\\", "\\\\")
    |> String.replace("\"", "\\\"")
    |> String.replace("\n", "\\n")
  end

  defp label_str(pairs) do
    Enum.map_join(pairs, ",", fn {k, v} -> ~s(#{k}="#{escape_label(to_string(v))}") end)
  end

  defp do_render(st) do
    out =
      []
      |> render_counter("toolnexus_llm_requests_total", "Total LLM requests.", st.llm_requests)
      |> render_counter("toolnexus_llm_tokens_total", "Total tokens, by type.", st.llm_tokens)
      |> render_histogram(
        "toolnexus_llm_request_duration_seconds",
        "LLM request duration in seconds.",
        st.llm_duration
      )
      |> render_counter("toolnexus_tool_calls_total", "Total tool calls.", st.tool_calls)
      |> render_histogram(
        "toolnexus_tool_duration_seconds",
        "Tool execution duration in seconds.",
        st.tool_duration
      )
      |> render_counter("toolnexus_run_errors_total", "Total run errors.", st.run_errors)

    Enum.join(out, "\n") <> "\n"
  end

  defp render_counter(out, name, help, m) do
    out = out ++ ["# HELP #{name} #{help}", "# TYPE #{name} counter"]

    out ++
      for key <- Enum.sort(Map.keys(m)) do
        if key == "", do: "#{name} #{fmt(m[key])}", else: "#{name}{#{key}} #{fmt(m[key])}"
      end
  end

  defp render_histogram(out, name, help, m) do
    out = out ++ ["# HELP #{name} #{help}", "# TYPE #{name} histogram"]

    Enum.reduce(Enum.sort(Map.keys(m)), out, fn key, acc ->
      h = m[key]

      buckets =
        @bucket_labels
        |> Enum.zip(h.counts)
        |> Enum.map(fn {le, c} -> "#{name}_bucket{#{with_le(key, le)}} #{c}" end)

      acc ++
        buckets ++
        [
          "#{name}_bucket{#{with_le(key, "+Inf")}} #{h.count}",
          if(key == "",
            do: "#{name}_sum #{fmt(h.sum)}",
            else: "#{name}_sum{#{key}} #{fmt(h.sum)}"
          ),
          if(key == "", do: "#{name}_count #{h.count}", else: "#{name}_count{#{key}} #{h.count}")
        ]
    end)
  end

  defp with_le("", le), do: ~s(le="#{le}")
  defp with_le(base, le), do: ~s(#{base},le="#{le}")

  # JS `String(n)`: integers render without a decimal point; other floats shortest-round-trip.
  defp fmt(v) when is_integer(v), do: Integer.to_string(v)

  defp fmt(v) when is_float(v) do
    t = trunc(v)
    if v == t, do: Integer.to_string(t), else: :erlang.float_to_binary(v, [:short])
  end
end

defmodule Toolnexus.Client do
  @moduledoc """
  Unified LLM client — the host loop (SPEC §8, §10).

  Give it a plain `base_url` + a `style` (`"openai"` | `"anthropic"`) and it runs the whole
  tool-calling agent loop against a toolkit — either a plain list of `%Toolnexus.Tool{}` or
  any struct/map with `:tools` and `:prompt` fields (the skills prompt).

      client = Toolnexus.Client.create(base_url: "...", style: "openai", model: "gpt-4o-mini")
      result = Toolnexus.Client.run(client, "add 2 and 3", tools)
  """

  require Logger

  alias Toolnexus.{Answer, ContentPart, Context, Request, Tool, ToolResult}
  alias Toolnexus.Client.{InMemoryConversationStore, MetricsRegistry, RunResult, TurnGuard}

  # The default retryable set: `429` plus the 5xx worth another try — and `529 Overloaded`,
  # which TypeSafe documents as "retry with backoff" and which this enumeration once made
  # terminal on the first attempt.
  #
  # It is an ENUMERATION on purpose. "Any 5xx" would sweep in permanently-broken statuses
  # (`501 Not Implemented`, `505 HTTP Version Not Supported`) and change the retry behaviour
  # of every existing host without asking. A backend with its own transient status — a
  # Cloudflare origin answering `520`–`527`, say — opts in declaratively through
  # `:retryable_statuses`, which ADDS to this set and can never remove from it.
  @retryable [429, 500, 502, 503, 504, 529]

  defstruct base_url: nil,
            style: "openai",
            model: nil,
            api_key: nil,
            api_key_env: nil,
            headers: %{},
            system_prompt: nil,
            max_turns: 10,
            stop_recovery: false,
            max_tool_concurrency: nil,
            hooks: %{},
            retries: 2,
            retry_base_ms: 500,
            retryable_statuses: nil,
            timeout_ms: nil,
            store: nil,
            on_metric: nil,
            wait_for: nil,
            wait_for_ctx: nil,
            prompt_cache: nil,
            tool_tiers: nil,
            tiers: nil,
            request_params: nil,
            body_transform: nil,
            http_options: [],
            transport: nil,
            on_error: nil,
            compact_on_overflow: nil,
            fallback_models: nil,
            on_unsupported_part: nil,
            max_part_bytes: nil,
            registry: nil,
            deadline: nil,
            retry_emit: nil,
            verify: nil,
            max_verify_retries: 3,
            harnesses: [],
            max_turns_explicit: false,
            run: nil,
            host_hooks: nil,
            on_rejected: nil

  @type t :: %__MODULE__{}

  @doc """
  Create a client. Options (SPEC §8 `ClientOptions`):

  - `:base_url`, `:style` (`"openai"` | `"anthropic"`), `:model`, `:headers`
  - `:api_key` — used as-is when set. Else `:api_key_env` (the NAME of an env var, never
    the value). Else ONLY the env var that belongs to the `:base_url` host, over https:
    `api.openai.com` → `OPENAI_API_KEY`, `api.anthropic.com` → `ANTHROPIC_API_KEY`,
    `openrouter.ai` (and subdomains) → `OPENROUTER_API_KEY`. Any other host, or plain
    http, needs `:api_key` or `:api_key_env` — a key is never sent to a host it does not
    belong to (SPEC §4C). Never logged.
  - `:system_prompt` — prepended to the toolkit's skills prompt (joined with `"\\n\\n"`)
  - `:max_turns` (default 10)
  - `:verify` - SPEC 8E verify-and-retry: `(%{text:, messages:, turn:} -> %{ok:, output:})`
    run when the model finishes without tool calls. `ok: false` appends `output` as one user
    message and continues (each a verify retry that still consumes a turn); retries
    exhausted (`:max_verify_retries`, default 3) or no turn left => status "incomplete",
    limit "verify". A raise counts as `ok: false`. `RunResult.verify` is
    `%{passed, retries, output}`, present iff `:verify` is set. Absent => unchanged
  - `:stop_recovery` (default `false`) — SPEC §8 "Stop-reason recovery": a malformed tool call
    gets a corrective message (once), a truncated reply (`length`/`max_tokens`) a continue
    message (up to 3, text joined), an empty answer a nudge (once). Off ⇒ loop unchanged
  - `:max_tool_concurrency` — cap on concurrency-safe tool calls of one response running at
    once (SPEC §8 "Tool scheduling"). Absent ⇒ env `TOOLNEXUS_MAX_TOOL_CONCURRENCY` when a
    positive integer, else 10. Unsafe calls (anything not read-only) always run alone.
  - `:on_error` — `(%{error?, status?, attempt, retryable} -> :retry | :fail)` classifies each
    failed LLM attempt (§8 Resilience). Absent ⇒ default (`retryable ⇒ :retry, else :fail`),
    byte-identical to today. A `:retry` is bounded by `:retries`. No `:suspend` tier.
  - `:compact_on_overflow` — a hook with the `:before_llm` signature (typically a tighter
    `Toolnexus.Agents.compactor/1`), called when the provider rejects a turn as a context
    overflow (`context_overflow?/2`, SPEC §7F.1). Strictly fewer messages ⇒ they replace the
    transcript and the same turn is re-sent (no `before_llm` re-run, no turn consumed); no
    progress, or 3 compactions in a row that each bought fewer than 2 successful calls ⇒
    `Toolnexus.ContextOverflowError`. Absent ⇒ the overflow surfaces as `ProviderError`.
  - `:fallback_models` — ordered list of model ids tried, in order, when a call's retry
    budget is exhausted on HTTP `503`/`529` (overload) — §8 Resilience. Each switch gets a
    fresh retry budget; `stream` emits `%{type: "fallback", from, to}` first. `429`, other
    statuses, network errors and an `:on_error` `:fail` never switch. Env
    `TOOLNEXUS_DISABLE_MODEL_FALLBACK=1|true` disables it. Absent/empty ⇒ unchanged
  - `:hooks` — map with `:before_llm`, `:after_llm`, `:before_tool`, `:after_tool`,
    `:after_round` (§8 round boundary: returns `%{inject: [String.t()]}`)
  - `:retries` (default 2), `:retry_base_ms` (default 500), `:timeout_ms` (whole-run deadline).
    `:retries` covers the transient LLM statuses `429`/`500`/`502`/`503`/`504`/`529` plus
    network errors; widen the set with `:retryable_statuses`
  - `:retryable_statuses` — a list of extra HTTP statuses to treat as retryable, ADDED to the
    default set (`429`/`500`/`502`/`503`/`504`/`529`). It can only widen: a host cannot remove
    `429` and lose `Retry-After` handling with it. It sets the DEFAULT classification only —
    `:on_error` still runs per attempt and has the final say, so `:on_error` returning `:fail`
    overrides a status listed here. Example: a Cloudflare-fronted origin that answers
    `520`–`527`. `Retry-After` handling is untouched
  - `:store` — a `Toolnexus.Client.ConversationStore` struct (default: in-memory)
  - `:on_metric` — `(event_map -> any)` semantic observability sink
  - `:wait_for` — §10 suspension resolver, `(Request -> Answer)`
  - `:wait_for_ctx` — `(Context, Request -> Answer)`: `:wait_for` plus the turn's context
    (SPEC §4C). `ctx.signal` is the pid of the process running the turn — a resolver that
    waits in another process monitors it, so a pending ask ends with the turn; `ctx.call_id`
    is the suspended call's id. Wins over `:wait_for` when both are set
  - `:prompt_cache` — `%{key: String.t(), long_ttl: boolean()}`; marks the stable prefix
    for the provider's cache (`Toolnexus.PromptCache`). Absent ⇒ body byte-identical
  - `:tool_tiers` — send only core tool schemas plus `tool_search`/`call_tool`
    (`Toolnexus.ToolTiers`). Absent ⇒ every tool is sent, as before
  - `:request_params` — map shallow-merged into every LLM body AFTER base keys (caller wins;
    `messages`/`tools`/`stream` forbidden) — §8 Gap 1
  - `:body_transform` — `(body -> body)` run LAST after the merge — §8 Gap 1
  - `:http_options` — extra `Req` options for the LLM path (§8 Gap 2, in-process variant)
  - `:transport` — §8 Gap 2, the first-class injectable HTTP transport for the LLM path:
    a function `(request -> {:ok, response} | {:error, Exception.t()})` where `request` is
    `%{method: :post, url: String.t(), headers: %{String.t() => String.t()}, body: map(),
    receive_timeout: non_neg_integer() | nil}` (`body` is the un-marshalled JSON body) and
    `response` is `%{status: integer(), headers: map() | list(), body: term()}` (`body`
    decoded for JSON endpoints, raw binary for SSE). It replaces the wire call only —
    retries, backoff, `Retry-After`, deadline, and error classification still run around
    it, and it composes against a real `base_url` (unlike `:http_options` `:plug`, which
    is in-process only). `nil` ⇒ the default `Req` transport, byte-identical behavior.
  - `:max_part_bytes` — cap on a content part's **decoded** bytes, enforced at request
    assembly over every part whatever its provenance (SPEC §1B). The edge constructors
    accept the same option as a fast-fail convenience, but assembly is the guarantee: a
    part that arrived from an MCP server never passed through a constructor.
  - `:on_unsupported_part` — `"error"` | `"text"`; overrides the §8A provenance rule for a
    content part the provider style cannot represent. Absent ⇒ a part the caller attached
    errors before any HTTP call, a part derived from a tool result degrades to a text
    placeholder with a warn-once.
  - `:registry` — inject a shared `MetricsRegistry` (e.g. one runtime-wide registry across
    many clients); `nil` ⇒ a fresh private registry, byte-identical behavior
  """
  @spec create(keyword() | map()) :: t()
  def create(opts) do
    opts = if is_map(opts), do: Map.to_list(opts), else: opts

    # SPEC 8D harness seam: :harness, or :harness_name (+ :harness_config) from the registry.
    harness = Toolnexus.Harness.resolve(opts)

    client = struct!(__MODULE__, Keyword.take(opts, Map.keys(%__MODULE__{}) -- [:__struct__]))

    built = %{
      client
      | max_turns_explicit: Keyword.get(opts, :max_turns) != nil,
        style: to_string(client.style),
        headers: client.headers || %{},
        hooks: client.hooks || %{},
        max_turns: client.max_turns || 10,
        retries: client.retries || 2,
        retry_base_ms: client.retry_base_ms || 500,
        http_options: client.http_options || [],
        store: client.store || InMemoryConversationStore.new(),
        registry: client.registry || MetricsRegistry.new(),
        tiers: if(client.tool_tiers, do: elem(Agent.start(fn -> %{} end), 1))
    }

    if harness, do: Toolnexus.Harness.apply_to(built, harness), else: built
  end

  @doc """
  A client that runs the harness §h§ over this one (SPEC 8D): same transport, store and metrics,
  host options intact, §h§'s hooks chained after the host's, its prompt applied and its tools
  added at run time. The receiver is not modified. Layering several harnesses applies them in
  call order. See §Toolnexus.Harness§.
  """
  @spec with_harness(t(), struct() | nil) :: t()
  def with_harness(%__MODULE__{} = client, nil), do: client
  def with_harness(%__MODULE__{} = client, h), do: Toolnexus.Harness.apply_to(client, h)

  @doc """
  Close every harness layered on this client (idempotent harnesses make this idempotent).
  It does not close toolkits. Returns §:ok§.
  """
  @spec close(t()) :: :ok
  def close(%__MODULE__{harnesses: hs}), do: Toolnexus.Harness.close_all(hs)

  @doc """
  The frozen `:tool_tiers` plan for `toolkit` (built on first use), as name → tier
  (`:core | :listed | :deferred`), for a host UI or log. `nil` without `:tool_tiers`.
  """
  @spec tool_tier_plan(t(), term()) :: %{String.t() => :core | :listed | :deferred} | nil
  def tool_tier_plan(%__MODULE__{} = client, toolkit) do
    case tier_plan(client, toolkit) do
      nil -> nil
      plan -> plan.tier
    end
  end

  @doc """
  Forget `toolkit`'s tool-tier plan so the next request rebuilds it — call it at a new
  session start (e.g. after updating usage stats). Mid-session it breaks the cached prefix.
  """
  @spec reset_tool_tiers(t(), term()) :: :ok
  def reset_tool_tiers(%__MODULE__{tiers: nil}, _toolkit), do: :ok

  def reset_tool_tiers(%__MODULE__{tiers: pid}, toolkit),
    do: Agent.update(pid, &Map.delete(&1, tier_key(toolkit)))

  # A toolkit's identity survives `register` (its `id`), so a tool added later does
  # not rebuild the plan; a bare tool list has none and shares one plan.
  defp tier_key(%{id: id}) when id != nil, do: id
  defp tier_key(_), do: :default

  defp tier_plan(%__MODULE__{tool_tiers: nil}, _toolkit), do: nil

  defp tier_plan(%__MODULE__{tiers: pid, tool_tiers: opts}, toolkit) do
    key = tier_key(toolkit)

    Agent.get_and_update(pid, fn plans ->
      case plans do
        %{^key => plan} ->
          {plan, plans}

        _ ->
          plan = Toolnexus.ToolTiers.build_plan(opts, tools_of(toolkit))
          {plan, Map.put(plans, key, plan)}
      end
    end)
  end

  # The tools a request offers: every tool, or (tiers) the core tools + the meta tools.
  defp request_tools(client, toolkit) do
    case tier_plan(client, toolkit) do
      nil -> tools_of(toolkit)
      plan -> Toolnexus.ToolTiers.request_tools(plan, tools_of(toolkit))
    end
  end

  defp unwrap_call(%{tool_tiers: nil}, name, args), do: {name, args, false}
  defp unwrap_call(_client, name, args), do: Toolnexus.ToolTiers.unwrap(name, args)

  # Stream tool events name the REAL tool for a call_tool call (`via: "call_tool"`).
  defp tool_event(client, ev, name, args) do
    case unwrap_call(client, name, args) do
      {real, inner, true} -> Map.merge(ev, %{name: real, args: inner, via: "call_tool"})
      _ -> Map.merge(ev, %{name: name, args: args})
    end
  end

  @doc """
  List the models a provider offers (SPEC §4C), for model switching. One GET, no retries.

  Takes the same options as `create/1` and the same key rules (`:api_key`, `:api_key_env`,
  or the host's own env var). openai style: `GET {base}/models` (OpenRouter's
  `context_length` read when present); anthropic style: `GET {base}/v1/models`, following
  `has_more`/`last_id`. Returns `{:ok, [%{id, name, context_length}]}` sorted by id
  (`name`/`context_length` are `nil` when the provider does not report them), or
  `{:error, message}`.
  """
  @spec list_models(keyword() | map()) :: {:ok, [map()]} | {:error, String.t()}
  def list_models(opts) do
    client = create(opts)

    try do
      key = resolve_key(client)
      base = String.trim_trailing(client.base_url, "/")

      models =
        if client.style == "anthropic" do
          endpoint =
            if String.ends_with?(base, "/v1"), do: base <> "/models", else: base <> "/v1/models"

          list_anthropic_models(client, endpoint, key, nil, 0, [])
        else
          body = get_json!(client, base <> "/models", %{"authorization" => "Bearer " <> key})

          Enum.map(body["data"] || [], fn m ->
            %{id: m["id"], name: m["name"], context_length: m["context_length"]}
          end)
        end

      {:ok, Enum.sort_by(models, & &1.id)}
    rescue
      e -> {:error, Exception.message(e)}
    end
  end

  defp list_anthropic_models(client, endpoint, key, after_id, page, acc) do
    url =
      endpoint <>
        "?limit=1000" <> if(after_id, do: "&after_id=" <> URI.encode_www_form(after_id), else: "")

    body = get_json!(client, url, %{"x-api-key" => key, "anthropic-version" => "2023-06-01"})

    acc =
      acc ++
        Enum.map(
          body["data"] || [],
          &%{id: &1["id"], name: &1["display_name"], context_length: nil}
        )

    case body do
      %{"has_more" => true, "last_id" => last}
      when is_binary(last) and last != "" and page < 99 ->
        list_anthropic_models(client, endpoint, key, last, page + 1, acc)

      _ ->
        acc
    end
  end

  defp get_json!(client, url, headers) do
    resp =
      case client.transport do
        f when is_function(f, 1) ->
          {:ok, r} =
            f.(%{method: :get, url: url, headers: headers, body: nil, receive_timeout: nil})

          r

        _ ->
          Req.get!(url, [headers: headers, retry: false] ++ client.http_options)
      end

    body = if is_binary(resp.body), do: Jason.decode!(resp.body), else: resp.body

    if div(resp.status, 100) != 2,
      do: raise("list models: HTTP #{resp.status}: #{String.slice(inspect(body), 0, 300)}"),
      else: body
  end

  @doc """
  §8 Gap 4. The client's conversation store — the exact instance passed in `:store`,
  else the default in-memory store the client created.
  """
  @spec conversation_store(t()) :: struct()
  def conversation_store(%__MODULE__{store: store}), do: store

  @doc "Prometheus text exposition of cumulative metrics (§8). Empty-but-valid before activity."
  @spec metrics(t()) :: String.t()
  def metrics(%__MODULE__{registry: registry}), do: MetricsRegistry.render(registry)

  @doc """
  Run the agent loop: system prompt → LLM call → execute tool calls (concurrently, results
  fed back in call order) → repeat to `:max_turns`. Returns a `%RunResult{}`.

  `prompt` is a string **or** a list of `Toolnexus.ContentPart` (SPEC §7/§1B), in that same
  first position so the caller's text/image ordering — which is semantic to a model — is
  preserved. Given a string the assembled user message is byte-identical to pre-0.17.

  `opts`: `:history` — a prior transcript to continue.
  """
  @spec run(t(), String.t() | [ContentPart.t() | map()], term(), keyword()) :: RunResult.t()
  def run(client, prompt, toolkit \\ nil, opts \\ [])

  def run(%__MODULE__{} = client, prompt, toolkit, opts)
      when is_binary(prompt) or is_list(prompt) do
    client = client |> arm_deadline() |> start_run(opts[:conversation_id])

    try do
      toolkit = Toolnexus.Harness.tools_for_run(client, toolkit)

      with_agent_files(fn ->
        case client.style do
          "anthropic" -> run_anthropic(client, prompt, toolkit, opts[:history])
          _ -> run_openai(client, prompt, toolkit, opts[:history])
        end
      end)
    after
      Toolnexus.Harness.end_run(client)
    end
  end

  # SPEC 8D.1: every run carries a fresh RunInfo (hook events carry it as :run, tools as ctx.run).
  defp start_run(client, conversation_id) do
    run = %Toolnexus.RunInfo{
      id: "run-#{System.system_time(:nanosecond)}-#{System.unique_integer([:positive, :monotonic])}",
      conversation_id: conversation_id,
      style: client.style,
      host_hooks: client.host_hooks,
      pid: self()
    }

    %{client | run: run}
  end

  @doc """
  Single-turn translation (§11): exactly ONE provider call, returned in OpenAI shape. No
  agent loop, no tool execution, no conversation state — every call is self-contained, so
  this may be run statelessly and concurrently.

  The inbound half of the adapters: `to_anthropic/1`/`to_gemini/1` send declarations out,
  this reads the provider's tool calls back in. A `:toolkit` in `opts` is DECLARED and
  never executed.

  `messages` is the OpenAI `messages` list, taken verbatim. Options:

    * `:tools` — the OpenAI `tools` array, verbatim (declaration-only)
    * `:toolkit` — an ordinary toolkit, declared but never executed; composes with `:tools`
    * `:tool_choice` — the OpenAI `tool_choice`, verbatim
    * `:system` — overrides the system prompt
    * `:max_tokens` — overrides the per-provider default

  Retries/backoff, request-param merging and the `llm` metric are shared with the loop;
  `before_llm`/`after_llm` fire once and tool hooks never fire.

  Returns a `Toolnexus.Translate.Result`.
  """
  @spec translate(t(), [map()], keyword()) :: Toolnexus.Translate.Result.t()
  def translate(%__MODULE__{} = client, messages, opts \\ []) do
    client = arm_deadline(client)

    case client.style do
      "anthropic" -> translate_anthropic(client, messages, opts)
      _ -> translate_openai(client, messages, opts)
    end
  end

  # OpenAI-style upstream: near-passthrough.
  defp translate_openai(client, messages, opts) do
    alias Toolnexus.Translate

    key = resolve_key(client)
    messages = Enum.filter(messages || [], &is_map/1)

    sys = opts[:system] || client.system_prompt || ""

    messages =
      if sys != "" and not Translate.has_system_message?(messages),
        do: [%{"role" => "system", "content" => sys} | messages],
        else: messages

    declared =
      case opts[:toolkit] do
        nil -> []
        tk -> Enum.map(tools_of(tk), &to_openai_schema/1)
      end ++ (opts[:tools] || [])

    {messages, declared, tmodel, _send} = before_llm(client, messages, declared, 0)

    body = %{"model" => tmodel, "messages" => messages}
    body = if declared != [], do: Map.put(body, "tools", declared), else: body

    body =
      case opts[:tool_choice] do
        nil -> body
        tc -> Map.put(body, "tool_choice", tc)
      end

    body =
      case opts[:max_tokens] do
        n when is_integer(n) and n > 0 -> Map.put(body, "max_tokens", n)
        _ -> body
      end

    {data, tmodel} =
      llm_call_json(
        %{client | model: tmodel},
        openai_url(client),
        headers_for(client, key),
        fn m -> finalize_body(client, Map.put(body, "model", m)) end
      )

    after_llm(client, data, 0, tmodel, call_usage(data["usage"], client.style))

    usage = add_usage(zero_usage(), data["usage"], "openai")
    choice = data |> Map.get("choices", []) |> List.first() || %{}
    message = Map.get(choice, "message") || %{}
    calls = Translate.tool_calls_of(message)

    finish =
      case Map.get(choice, "finish_reason") do
        fr when is_binary(fr) and fr != "" -> fr
        _ -> Translate.finish_reason_for(calls != [], nil)
      end

    %Translate.Result{
      text: Map.get(message, "content") || "",
      tool_calls: calls,
      finish_reason: finish,
      usage: usage,
      model: tmodel,
      raw: data
    }
  end

  # Anthropic-style upstream: the real translation.
  defp translate_anthropic(client, messages, opts) do
    alias Toolnexus.Translate

    key = resolve_key(client)
    {converted, extracted_system} = Translate.openai_messages_to_anthropic(messages)

    sys =
      opts[:system] ||
        if(client.system_prompt not in [nil, ""],
          do: client.system_prompt,
          else: extracted_system
        )

    declared =
      case opts[:toolkit] do
        nil -> []
        tk -> Enum.map(tools_of(tk), &to_anthropic_schema/1)
      end ++ Translate.openai_tools_to_anthropic(opts[:tools])

    {converted, declared, tmodel, _send} = before_llm(client, converted, declared, 0)

    max_tokens =
      case opts[:max_tokens] do
        n when is_integer(n) and n > 0 -> n
        _ -> 4096
      end

    body = %{"model" => tmodel, "max_tokens" => max_tokens, "messages" => converted}
    body = if sys not in [nil, ""], do: Map.put(body, "system", sys), else: body
    body = if declared != [], do: Map.put(body, "tools", declared), else: body

    body =
      case Translate.openai_tool_choice_to_anthropic(opts[:tool_choice]) do
        nil -> body
        tc -> Map.put(body, "tool_choice", tc)
      end

    {data, tmodel} =
      llm_call_json(
        %{client | model: tmodel},
        anthropic_url(client),
        headers_for(client, key),
        fn m -> finalize_body(client, Map.put(body, "model", m)) end
      )

    after_llm(client, data, 0, tmodel, call_usage(data["usage"], client.style))

    usage = add_usage(zero_usage(), data["usage"], "anthropic")
    content = data["content"] || []

    text =
      content
      |> Enum.filter(&(is_map(&1) and &1["type"] == "text"))
      |> Enum.map(&(&1["text"] || ""))
      |> Enum.join()

    calls =
      content
      |> Enum.filter(&(is_map(&1) and &1["type"] == "tool_use"))
      |> Enum.map(fn b ->
        %Translate.ToolCall{
          id: to_string(b["id"] || ""),
          name: to_string(b["name"] || ""),
          arguments: Jason.encode!(b["input"] || %{})
        }
      end)

    %Translate.Result{
      text: text,
      tool_calls: calls,
      finish_reason: Translate.finish_reason_for(calls != [], data["stop_reason"]),
      usage: usage,
      model: tmodel,
      raw: data
    }
  end

  @doc """
  Stateful ask. With an `:id` (or a bare conversation-id string as the 4th argument), the
  client's store remembers the conversation: load transcript → run → save. Without an id,
  a stateless one-shot identical to `run/4`. With `:on_text`, streams and forwards text
  deltas while still returning the final `%RunResult{}`.
  """
  @spec ask(t(), String.t(), term(), keyword() | String.t()) :: RunResult.t()
  def ask(client, prompt, toolkit \\ nil, opts \\ [])

  def ask(%__MODULE__{} = client, prompt, toolkit, id) when is_binary(id),
    do: ask(client, prompt, toolkit, id: id)

  def ask(%__MODULE__{} = client, prompt, toolkit, opts) do
    id = opts[:id]
    on_text = opts[:on_text]

    cond do
      is_function(on_text, 1) ->
        client
        |> stream(prompt, toolkit, id: id)
        |> Enum.reduce(nil, fn
          %{type: "text", delta: d}, acc ->
            on_text.(d)
            acc

          %{type: "done", result: r}, _acc ->
            r

          _, acc ->
            acc
        end)

      id == nil ->
        run(client, prompt, toolkit)

      true ->
        # On an error or a cancellation the guard saves the partial transcript
        # (SPEC §8 "Interrupted turns are saved"); the error still propagates.
        TurnGuard.run(id, client.store, client.style, fn ->
          history = store_get(client.store, id) || []
          result = run(client, prompt, toolkit, history: history, conversation_id: id)
          store_save(client.store, id, result.messages)
          %{result | conversation_id: id}
        end)
    end
  end

  @doc """
  Streaming variant: returns an `Enumerable` of event maps —
  `%{type: "text", delta}`, `%{type: "tool_call", id, name, args}`,
  `%{type: "tool_result", id, name, output, is_error, metadata}`, `%{type: "usage", usage}`,
  `%{type: "pending", request}` (§10),
  `%{type: "retry", attempt, max, delay_ms, status?, reason}` (§8 — emitted before each LLM
  retry wait; never from `run`/`ask`), `%{type: "done", result}`.

  With an `:id` it is stateful like `ask`: history is loaded before streaming and the
  transcript is saved back to the store on the terminal `done` event.
  """
  @spec stream(t(), String.t(), term(), keyword()) :: Enumerable.t()
  def stream(%__MODULE__{} = client, prompt, toolkit \\ nil, opts \\ []) do
    Stream.resource(
      fn ->
        parent = self()
        ref = make_ref()

        {pid, mon} =
          spawn_monitor(fn ->
            emit = fn ev -> send(parent, {ref, :event, ev}) end

            try do
              do_stream(client, prompt, toolkit, opts, emit)
              send(parent, {ref, :halt})
            rescue
              e -> send(parent, {ref, :raise, e, __STACKTRACE__})
            end
          end)

        %{ref: ref, pid: pid, mon: mon}
      end,
      fn %{ref: ref, mon: mon} = st ->
        receive do
          {^ref, :event, ev} -> {[ev], st}
          {^ref, :halt} -> {:halt, st}
          {^ref, :raise, e, stack} -> reraise e, stack
          {:DOWN, ^mon, :process, _, :normal} -> {:halt, st}
          {:DOWN, ^mon, :process, _, reason} -> exit(reason)
        end
      end,
      fn %{pid: pid, mon: mon} ->
        Process.demonitor(mon, [:flush])
        if Process.alive?(pid), do: Process.exit(pid, :kill)
      end
    )
  end

  # --------------------------------------------------------------------------
  # In-process models (SPEC §8 Gap 2, semantic form).
  # --------------------------------------------------------------------------

  # A sentinel. Never dialled — the transport answers every request before the
  # network is reached — but a URL string is built internally, so it must be
  # syntactically valid. `.invalid` is reserved by RFC 2606 precisely so a name can
  # never resolve.
  @in_process_base_url "http://in-process.invalid/v1"

  @doc """
  A client backed by a model running IN THIS PROCESS — no server, no socket, and no
  HTTP shapes to construct.

  This is a second constructor, not a second seam: it builds on the same injectable
  `:transport`, so the tool-calling loop, MCP servers, skills, sub-agents, hooks,
  metrics and the completion gate behave identically.

      Toolnexus.Client.create_in_process(
        model: "my-local",
        generate: fn req ->
          # req = %{messages: [...], tools: [...], model: "my-local", body: %{...}}
          %{content: "hello"}
          # or: %{tool_calls: [%{name: "add", arguments: %{"a" => 2, "b" => 3}}]}
        end
      )

  `generate` returns ONE assistant message. `:usage` is optional. There is no
  `:base_url`, `:api_key` or `:style` — there is no wire to configure.

  `:generate_stream` — `(req, emit) -> answer` — is the streaming form (SPEC §8C).
  It receives the same `req` plus an `emit` function taking an event map, and returns
  the same answer shape as `generate`. On `stream/4` every non-empty
  `%{type: "text", delta: d}` it emits reaches the consumer AS IT IS EMITTED (the
  stream is genuinely incremental); any other event (`"thought"`, `"tool_call"`,
  `"tool_result"` — e.g. a coding agent's own tool use, tagged `via: "acp"`) passes
  straight to the consumer and is never executed by the loop. When it returns, its
  `tool_calls` (if any) go back to the loop as usual; if it emitted no text, its
  `content` is delivered as one text delta. Either `:generate` or `:generate_stream`
  is required; with both, `generate` serves `run/4` and `generate_stream` serves
  `stream/4`. With only `generate_stream`, `run/4` calls it with a no-op `emit`.

  Streaming with only `:generate` raises: a `generate` returns a whole answer, and a
  single-chunk stream is indistinguishable from a real one by content or delta count.
  """
  @spec create_in_process(keyword() | map()) :: t()
  def create_in_process(opts) do
    opts = if is_map(opts), do: Map.to_list(opts), else: opts
    generate = Keyword.get(opts, :generate)
    generate_stream = Keyword.get(opts, :generate_stream)

    if generate != nil and not is_function(generate, 1) do
      raise ArgumentError,
            "toolnexus: create_in_process `:generate` must be a function of arity 1"
    end

    if generate_stream != nil and not is_function(generate_stream, 2) do
      raise ArgumentError,
            "toolnexus: create_in_process `:generate_stream` must be a function of arity 2"
    end

    if generate == nil and generate_stream == nil do
      raise ArgumentError,
            "toolnexus: create_in_process requires a `:generate` function of arity 1 " <>
              "(or a `:generate_stream` function of arity 2)"
    end

    for reserved <- [:base_url, :api_key, :style, :transport] do
      if Keyword.has_key?(opts, reserved) do
        raise ArgumentError,
              "toolnexus: create_in_process does not take `#{inspect(reserved)}` — an in-process " <>
                "model has no wire to configure. Use create/1 for a network-backed model."
      end
    end

    # Zero retries by default: there is no wire, so there is no transient failure to
    # ride out, and retrying only buys backoff before the caller sees their own bug.
    opts
    |> Keyword.put_new(:retries, 0)
    |> Keyword.drop([:generate, :generate_stream])
    |> Keyword.merge(
      base_url: @in_process_base_url,
      style: "openai",
      # An in-process model has no endpoint to authenticate to, so the host must never need a key — but the client resolves one from the environment and fails when it finds none. A sentinel keeps that resolution from ever running. Caught by CI, which has no OPENROUTER_API_KEY; every local run passed because a developer shell has one.
      api_key: "in-process",
      transport: in_process_transport(generate, generate_stream)
    )
    |> create()
  end

  @doc """
  Build a `:transport` function from a `generate` function (see `create_in_process/1`).

  This is the adapter `create_in_process/1` builds for itself, exported so any other
  caller that needs a `:transport`-shaped seam wired to a semantic in-process model —
  e.g. `Toolnexus.Agents.Runtime`'s `:in_process` option (ADR 0030) — reuses the SAME
  code rather than hand-rolling a second wire adapter. `generate` and its
  request/response shapes are exactly those documented on `create_in_process/1`.
  """
  @spec in_process_transport((map() -> map()) | nil, (map(), (map() -> any()) -> map()) | nil) ::
          (map() -> map())
  def in_process_transport(generate, generate_stream \\ nil) do
    fn req ->
      body = req.body || %{}

      sem = %{
        messages: body["messages"] || [],
        tools: body["tools"],
        model: body["model"],
        body: body
      }

      cond do
        body["stream"] && generate_stream ->
          in_process_stream_response(generate_stream, sem)

        body["stream"] ->
          raise ArgumentError,
                "toolnexus: create_in_process does not support streaming — `generate` returns a " <>
                  "complete answer. Use run/4, supply `:generate_stream`, or a `:transport` that streams."

        generate ->
          in_process_response(add_agent_files(generate.(sem) || %{}))

        true ->
          in_process_response(add_agent_files(generate_stream.(sem, fn _ -> :ok end) || %{}))
      end
    end
  end

  # Files an in-process model produced on its own side (an ACP agent's tool
  # calls, SPEC §8C content parts) — not RunResult.tool_calls. The transport
  # runs in the loop's process, so the per-run sink is a process-dictionary
  # entry that finish_calls/1 drains after the client-tool files.
  @agent_files :toolnexus_agent_files

  defp add_agent_files(answer) do
    case Map.get(answer, :files) || Map.get(answer, "files") do
      [_ | _] = files -> Process.put(@agent_files, Process.get(@agent_files, []) ++ files)
      _ -> :ok
    end

    answer
  end

  defp take_agent_files, do: Process.delete(@agent_files) || []

  defp with_agent_files(fun) do
    prev = Process.delete(@agent_files)

    try do
      fun.()
    after
      if prev, do: Process.put(@agent_files, prev), else: Process.delete(@agent_files)
    end
  end

  defp answer_tool_calls(answer),
    do: Map.get(answer, :tool_calls) || Map.get(answer, "tool_calls")

  defp answer_content(answer), do: Map.get(answer, :content) || Map.get(answer, "content") || ""

  defp wire_tool_calls(tool_calls) do
    tool_calls
    |> Enum.with_index()
    |> Enum.map(fn {c, i} ->
      %{
        "id" => Map.get(c, :id) || Map.get(c, "id") || "call_#{i}",
        "type" => "function",
        "function" => %{
          "name" => Map.get(c, :name) || Map.get(c, "name"),
          "arguments" => encode_args(Map.get(c, :arguments) || Map.get(c, "arguments"))
        }
      }
    end)
  end

  defp wire_usage(answer) do
    usage = Map.get(answer, :usage) || %{}
    prompt = Map.get(usage, :prompt_tokens) || Map.get(usage, "prompt_tokens") || 0
    completion = Map.get(usage, :completion_tokens) || Map.get(usage, "completion_tokens") || 0
    total = Map.get(usage, :total_tokens) || Map.get(usage, "total_tokens") || prompt + completion
    %{"prompt_tokens" => prompt, "completion_tokens" => completion, "total_tokens" => total}
  end

  # The streaming form: the body is a LAZY enumerable the loop consumes as it is produced.
  # `generate_stream` runs in its own process; each non-empty text event becomes one SSE
  # `delta.content` chunk the moment it is emitted, every other event is handed to the
  # loop's emitter as `{:event, ev}` (never through the wire, so it is never executed),
  # and when it returns the tool calls / fallback content, finish_reason, usage and
  # [DONE] follow.
  defp in_process_stream_response(generate_stream, sem) do
    body =
      Stream.resource(
        fn ->
          owner = self()
          ref = make_ref()

          {pid, mon} =
            spawn_monitor(fn ->
              emit = fn ev -> send(owner, {ref, :ev, ev}) end

              try do
                send(owner, {ref, :ret, generate_stream.(sem, emit) || %{}})
              rescue
                e -> send(owner, {ref, :raise, e, __STACKTRACE__})
              end
            end)

          %{ref: ref, pid: pid, mon: mon, texted: false, done: false}
        end,
        fn
          %{done: true} = st ->
            {:halt, st}

          %{ref: ref, mon: mon} = st ->
            receive do
              {^ref, :ev, ev} ->
                type = to_string(Map.get(ev, :type) || Map.get(ev, "type") || "")
                delta = Map.get(ev, :delta) || Map.get(ev, "delta")

                cond do
                  type == "text" and is_binary(delta) and delta != "" ->
                    {[sse_chunk(%{"content" => delta}, nil)], %{st | texted: true}}

                  type == "text" ->
                    {[], st}

                  true ->
                    {[{:event, ev}], st}
                end

              {^ref, :ret, answer} ->
                {stream_tail(add_agent_files(answer), st.texted), %{st | done: true}}

              {^ref, :raise, e, stack} ->
                reraise e, stack

              {:DOWN, ^mon, :process, _, reason} ->
                exit(reason)
            end
        end,
        fn %{pid: pid, mon: mon} ->
          Process.demonitor(mon, [:flush])
          if Process.alive?(pid), do: Process.exit(pid, :kill)
        end
      )

    {:ok,
     %{status: 200, headers: %{"content-type" => "text/event-stream"}, body: {:sse_stream, body}}}
  end

  defp stream_tail(answer, texted) do
    tool_calls = answer_tool_calls(answer)
    content = answer_content(answer)

    {head, finish} =
      cond do
        tool_calls && tool_calls != [] ->
          calls =
            tool_calls
            |> wire_tool_calls()
            |> Enum.with_index()
            |> Enum.map(fn {c, i} -> Map.put(c, "index", i) end)

          {[sse_chunk(%{"tool_calls" => calls}, nil)], "tool_calls"}

        not texted and content != "" ->
          {[sse_chunk(%{"content" => content}, nil)], "stop"}

        true ->
          {[], "stop"}
      end

    head ++
      [
        sse_chunk(%{}, finish),
        "data: " <> Jason.encode!(%{"choices" => [], "usage" => wire_usage(answer)}) <> "\n\n",
        "data: [DONE]\n\n"
      ]
  end

  defp sse_chunk(delta, finish) do
    "data: " <>
      Jason.encode!(%{
        "choices" => [%{"index" => 0, "delta" => delta, "finish_reason" => finish}]
      }) <> "\n\n"
  end

  defp in_process_response(answer) do
    tool_calls = answer_tool_calls(answer)

    message =
      if tool_calls && tool_calls != [] do
        %{
          "role" => "assistant",
          "tool_calls" => wire_tool_calls(tool_calls)
        }
      else
        %{"role" => "assistant", "content" => answer_content(answer)}
      end

    {:ok,
     %{
       status: 200,
       headers: %{"content-type" => "application/json"},
       body: %{
         "choices" => [
           %{
             "index" => 0,
             "message" => message,
             "finish_reason" =>
               if(Map.has_key?(message, "tool_calls"), do: "tool_calls", else: "stop")
           }
         ],
         "usage" => wire_usage(answer)
       }
     }}
  end

  # Pass an already-encoded string through; encode anything else, so a model author
  # never has to think about the wire.
  defp encode_args(nil), do: "{}"
  defp encode_args(v) when is_binary(v), do: v
  defp encode_args(v), do: Jason.encode!(v)

  # ---- toolkit protocol: a plain list of tools, or anything with :tools / :prompt ----

  defp tools_of(tools) when is_list(tools), do: tools
  defp tools_of(%{tools: tools}) when is_list(tools), do: tools
  defp tools_of(_), do: []

  defp skills_prompt_of(tools) when is_list(tools), do: ""

  defp skills_prompt_of(%{prompt: p}) when is_binary(p), do: p
  defp skills_prompt_of(%{prompt: p}) when is_function(p, 0), do: p.() || ""
  defp skills_prompt_of(_), do: ""

  defp find_tool(toolkit, name), do: Enum.find(tools_of(toolkit), &(&1.name == name))

  defp to_openai_schema(%Tool{} = t) do
    %{
      "type" => "function",
      "function" => %{
        "name" => t.name,
        "description" => t.description,
        "parameters" => t.input_schema
      }
    }
  end

  defp to_anthropic_schema(%Tool{} = t) do
    %{"name" => t.name, "description" => t.description, "input_schema" => t.input_schema}
  end

  # system = system_prompt <> "\n\n" <> skills_prompt (empty parts filtered)
  defp system(client, toolkit) do
    case toolkit do
      %{system_fn: f} when is_function(f, 1) ->
        # a harness that owns the run's prompt (SPEC 8D.1): it builds it from the client's own
        f.(client.system_prompt || "")

      _ ->
        [client.system_prompt || "", skills_prompt_of(toolkit)]
        |> Enum.filter(&(&1 != ""))
        |> Enum.join("\n\n")
    end
  end

  # ---- request shaping (§8 Gap 1) ----

  defp finalize_body(client, body) do
    body =
      if client.prompt_cache,
        do: Toolnexus.PromptCache.apply(body, client.style, client.prompt_cache),
        else: body

    body =
      if client.request_params do
        Enum.reduce(client.request_params, body, fn {k, v}, acc ->
          k = to_string(k)

          if k in ["messages", "tools", "stream"] do
            Logger.warning(
              ~s{[toolnexus] request_params key "#{k}" is not allowed — ignored (use body_transform)}
            )

            acc
          else
            Map.put(acc, k, v)
          end
        end)
      else
        body
      end

    case client.body_transform do
      f when is_function(f, 1) ->
        case f.(body) do
          out when is_map(out) -> out
          _ -> body
        end

      _ ->
        body
    end
  end

  # §8 Gap 5: omit tools/tool_choice entirely when the effective tool list is empty.
  defp openai_body(client, messages, tools, stream) do
    body = %{"model" => client.model, "messages" => wire_messages(client, messages, "openai")}

    body =
      if tools != [],
        do: body |> Map.put("tools", tools) |> Map.put("tool_choice", "auto"),
        else: body

    body =
      if stream,
        do:
          body |> Map.put("stream", true) |> Map.put("stream_options", %{"include_usage" => true}),
        else: body

    finalize_body(client, body)
  end

  defp anthropic_body(client, system, messages, tools, stream) do
    body = %{
      "model" => client.model,
      "max_tokens" => 4096,
      "system" => system,
      "messages" => wire_messages(client, messages, "anthropic")
    }

    body = if tools != [], do: Map.put(body, "tools", tools), else: body
    body = if stream, do: Map.put(body, "stream", true), else: body
    finalize_body(client, body)
  end

  # ---- endpoints / headers / key ----

  defp openai_url(client), do: String.trim_trailing(client.base_url, "/") <> "/chat/completions"

  defp anthropic_url(client) do
    base = String.trim_trailing(client.base_url, "/")
    if String.ends_with?(base, "/v1"), do: base <> "/messages", else: base <> "/v1/messages"
  end

  defp headers_for(client, key) do
    base =
      case client.style do
        "anthropic" -> %{"x-api-key" => key, "anthropic-version" => "2023-06-01"}
        _ -> %{"authorization" => "Bearer " <> key}
      end

    Enum.reduce(client.headers || %{}, base, fn {k, v}, acc ->
      Map.put(acc, String.downcase(to_string(k)), v)
    end)
  end

  defp resolve_key(%{api_key: k}) when is_binary(k) and k != "", do: k

  # SECURITY (SPEC §4C): the environment is read ONLY for the env var named by
  # `api_key_env`, else the one that belongs to the base_url host — never another
  # provider's key, never over plain http. The value is never logged.
  defp resolve_key(client) do
    env_name =
      case client.api_key_env do
        n when is_binary(n) and n != "" -> n
        _ -> key_env_for_base_url(client.base_url)
      end

    case env_name && System.get_env(env_name) do
      k when is_binary(k) and k != "" ->
        k

      _ when env_name == nil ->
        raise ArgumentError,
              "No API key: set api_key or api_key_env (provider env vars are only used for " <>
                "https://api.openai.com, https://api.anthropic.com and https://openrouter.ai, " <>
                "never for #{inspect(client.base_url)})"

      _ ->
        raise ArgumentError, "No API key: set api_key or #{env_name}"
    end
  end

  @doc false
  # The env var whose key may be sent to base_url's host, or nil when none may.
  def key_env_for_base_url(base_url) do
    case URI.parse(to_string(base_url || "")) do
      %URI{scheme: "https", host: host} when is_binary(host) ->
        case String.downcase(host) do
          "api.openai.com" -> "OPENAI_API_KEY"
          "api.anthropic.com" -> "ANTHROPIC_API_KEY"
          "openrouter.ai" -> "OPENROUTER_API_KEY"
          h -> if String.ends_with?(h, ".openrouter.ai"), do: "OPENROUTER_API_KEY"
        end

      _ ->
        nil
    end
  end

  # ---- observability ----

  defp now_ms, do: System.monotonic_time(:millisecond)

  defp emit(client, ev) do
    MetricsRegistry.record(client.registry, ev)
    if is_function(client.on_metric, 1), do: client.on_metric.(ev)
    :ok
  end

  defp emit_tool(client, name, source, %ToolResult{} = result, t0) do
    req = pending_of(result)

    ev = %{
      event: "tool",
      tool: name,
      source: source,
      is_error: if(req, do: false, else: result.is_error),
      ms: now_ms() - t0
    }

    emit(client, if(req, do: Map.put(ev, :pending, true), else: ev))
  end

  defp end_run(client, run_start, text, messages, tool_calls, turns, usage, status \\ "done") do
    emit(client, %{
      event: "run",
      model: client.model,
      turns: turns,
      tool_calls: length(tool_calls),
      total_tokens: usage.total_tokens,
      ms: now_ms() - run_start
    })

    {tool_calls, files} = finish_calls(tool_calls)

    %RunResult{
      text: text,
      messages: messages,
      tool_calls: tool_calls,
      files: files,
      tool_call_count: length(tool_calls),
      turns: turns,
      usage: usage,
      model: client.model,
      status: status,
      limit: if(status == "incomplete", do: Toolnexus.Status.Limit.max_turns()),
      resumable: status == "incomplete"
    }
  end

  # SPEC 8E verify gate. Called where the model finished WITHOUT tool calls and nothing
  # else continues the loop. Returns {:retry, st} | {:finish, st, verify_info | nil}.
  defp verify_gate(%{verify: nil}, st, _turn, _text), do: {:finish, st, nil}

  defp verify_gate(client, st, turn, text) do
    retries = Map.get(st, :verify_retries, 0)
    {ok, output} = call_verify(client.verify, text, st.messages, turn)

    cond do
      ok ->
        {:finish, st, %{passed: true, retries: retries, output: output}}

      retries >= (client.max_verify_retries || 3) or turn + 1 >= client.max_turns ->
        {:finish, st, %{passed: false, retries: retries, output: output}}

      true ->
        st = Map.put(st, :verify_retries, retries + 1)
        {:retry, %{st | messages: st.messages ++ [%{"role" => "user", "content" => output}]}}
    end
  end

  defp call_verify(f, text, messages, turn) when is_function(f, 1) do
    case f.(%{text: text, messages: messages, turn: turn}) do
      %{} = r ->
        ok = Map.get(r, :ok, Map.get(r, "ok")) == true
        {ok, to_string(Map.get(r, :output) || Map.get(r, "output") || "")}

      {ok, output} ->
        {ok == true, to_string(output || "")}

      ok when is_boolean(ok) ->
        {ok, ""}

      _ ->
        {false, ""}
    end
  rescue
    e -> {false, Exception.message(e)}
  catch
    kind, reason -> {false, "verify " <> to_string(kind) <> ": " <> inspect(reason)}
  end

  defp call_verify(_f, _text, _messages, _turn),
    do: raise(ArgumentError, "toolnexus: :verify must be a function of arity 1")

  # Final result for a run that ended without tool calls, folding in the verify outcome.
  defp end_verified(client, run_start, text, st, nil),
    do: end_run(rc(client, st), run_start, text, st.messages, st.tool_calls, st.turns, st.usage)

  defp end_verified(client, run_start, text, st, %{passed: passed} = v) do
    status = if passed, do: "done", else: "incomplete"

    r =
      end_run(
        rc(client, st),
        run_start,
        text,
        st.messages,
        st.tool_calls,
        st.turns,
        st.usage,
        status
      )

    %{r | verify: v, limit: if(passed, do: r.limit, else: "verify")}
  end

  # §10: a run halted because a tool suspended and no wait_for was configured.
  defp pending_run(client, run_start, %Request{} = request, messages, tool_calls, turns, usage) do
    emit(client, %{
      event: "run",
      model: client.model,
      turns: turns,
      tool_calls: length(tool_calls),
      total_tokens: usage.total_tokens,
      ms: now_ms() - run_start
    })

    {tool_calls, files} = finish_calls(tool_calls)

    %RunResult{
      text: request.prompt,
      messages: messages,
      tool_calls: tool_calls,
      files: files,
      tool_call_count: length(tool_calls),
      turns: turns,
      usage: usage,
      model: client.model,
      status: "pending",
      pending: request
    }
  end

  defp emit_run_error(client, run_start, tool_calls, turns, usage, e) do
    emit(client, %{
      event: "run",
      model: client.model,
      turns: turns,
      tool_calls: length(tool_calls),
      total_tokens: usage.total_tokens,
      ms: now_ms() - run_start,
      error: Exception.message(e)
    })
  end

  # ---- usage ----

  defp zero_usage, do: %{prompt_tokens: 0, completion_tokens: 0, total_tokens: 0}

  defp add_usage(acc, nil, _style), do: acc

  # Cache counts (SPEC §4C prompt caching): `cache_read_tokens` / `cache_write_tokens`
  # appear on the usage map only once the provider reports a non-zero count, so a run
  # without caching keeps the exact pre-cache usage shape. Under anthropic the context
  # actually sent is prompt + cache_read + cache_write; under openai prompt_tokens
  # already includes the cached part.
  defp add_usage(acc, raw, "anthropic") do
    input = raw["input_tokens"] || 0
    output = raw["output_tokens"] || 0

    %{
      acc
      | prompt_tokens: acc.prompt_tokens + input,
        completion_tokens: acc.completion_tokens + output,
        total_tokens: acc.total_tokens + input + output
    }
    |> add_cache(:cache_read_tokens, raw["cache_read_input_tokens"])
    |> add_cache(:cache_write_tokens, raw["cache_creation_input_tokens"])
  end

  defp add_usage(acc, raw, _openai) do
    p = raw["prompt_tokens"] || 0
    c = raw["completion_tokens"] || 0

    details = if is_map(raw["prompt_tokens_details"]), do: raw["prompt_tokens_details"], else: %{}

    %{
      acc
      | prompt_tokens: acc.prompt_tokens + p,
        completion_tokens: acc.completion_tokens + c,
        total_tokens: acc.total_tokens + (raw["total_tokens"] || p + c)
    }
    |> add_cache(:cache_read_tokens, details["cached_tokens"])
  end

  defp add_cache(acc, key, n) when is_integer(n) and n > 0, do: Map.update(acc, key, n, &(&1 + n))
  defp add_cache(acc, _key, _n), do: acc

  # Per-call cache tokens for the "llm" metric event (SPEC §4C). prompt_tokens stays as the
  # provider reports it: anthropic EXCLUDES cache tokens (context = prompt + cache_read +
  # cache_write), openai INCLUDES the cached part (do not add cache_read_tokens again).
  defp per_call_cache(raw, style), do: usage_cache(add_usage(zero_usage(), raw, style))

  # SPEC 8E: cacheRead / total input; total = prompt + cacheRead (+ cacheWrite) under
  # anthropic (prompt excludes cache tokens), prompt under openai (includes cached).
  defp cache_hit_share(style, prompt, cr, cw) do
    total = if style == "anthropic", do: prompt + cr + cw, else: prompt
    if cr > 0 and total > 0, do: min(cr / total, 1.0), else: 0.0
  end

  defp usage_cache(u), do: {Map.get(u, :cache_read_tokens, 0), Map.get(u, :cache_write_tokens, 0)}

  defp per_call(nil, _style), do: {0, 0}
  defp per_call(raw, "anthropic"), do: {raw["input_tokens"] || 0, raw["output_tokens"] || 0}
  defp per_call(raw, _openai), do: {raw["prompt_tokens"] || 0, raw["completion_tokens"] || 0}

  # ---- HTTP with retry (429/5xx/network, exponential backoff + jitter, Retry-After) ----

  defp arm_deadline(%{timeout_ms: nil} = client), do: client
  defp arm_deadline(client), do: %{client | deadline: now_ms() + client.timeout_ms}

  defp check_deadline(%{deadline: nil}), do: :ok

  defp check_deadline(%{deadline: deadline} = client) do
    if now_ms() >= deadline,
      do: raise(Toolnexus.TimeoutError, timeout_ms: client.timeout_ms),
      else: :ok
  end

  # Returns `{:ok, resp, :ok | :failed | :exhausted}` — `:failed` = on_error said fail,
  # `:exhausted` = the retry budget ran out (the only case a fallback may advance on).
  defp llm_request(client, url, headers, body, attempt) do
    check_deadline(client)

    receive_timeout = if client.deadline, do: max(client.deadline - now_ms(), 1)

    case wire_call(client, url, headers, body, receive_timeout) do
      {:ok, %Req.Response{status: status} = resp} when status in 200..299 ->
        {:ok, resp, :ok}

      {:ok, %Req.Response{status: status} = resp} ->
        retryable =
          should_retry_override(resp, retryable_status?(status, client.retryable_statuses))

        tier = classify_error(client, %{status: status, attempt: attempt, retryable: retryable})

        cond do
          tier == :fail -> {:ok, resp, :failed}
          attempt >= client.retries -> {:ok, resp, :exhausted}
          true -> retry_status(client, url, headers, body, attempt, resp)
        end

      {:error, e} ->
        # `x-should-retry` is never consulted on a network error (there is no response).
        tier = classify_error(client, %{error: e, attempt: attempt, retryable: true})

        if tier == :fail or attempt >= client.retries do
          raise e
        else
          sleep_ms = client.retry_base_ms * Integer.pow(2, attempt) + :rand.uniform(100)
          emit_retry(client, attempt, sleep_ms, nil)
          Process.sleep(sleep_ms)
          llm_request(client, url, headers, body, attempt + 1)
        end
    end
  end

  # §8 "x-should-retry override": a trimmed `true`/`false` (case-insensitive) on a non-ok
  # response overrides the default classification before on_error runs; anything else keeps it.
  defp should_retry_override(resp, default) do
    v =
      Enum.find_value(resp.headers || %{}, fn {k, vs} ->
        if String.downcase(to_string(k)) == "x-should-retry",
          do: vs |> List.wrap() |> List.first()
      end)

    case v do
      v when is_binary(v) ->
        case v |> String.trim() |> String.downcase() do
          "true" -> true
          "false" -> false
          _ -> default
        end

      _ ->
        default
    end
  end

  # §8 "Retry event (streaming only)": only the streaming path sets `retry_emit`, so
  # run/ask never see it. Emitted BEFORE the wait, with the exact delay about to be slept.
  defp emit_retry(%{retry_emit: nil}, _attempt, _delay, _status), do: :ok

  defp emit_retry(%{retry_emit: emit} = client, attempt, delay, status) do
    ev = %{type: "retry", attempt: attempt + 1, max: client.retries, delay_ms: delay}

    ev =
      if status,
        do: ev |> Map.put(:status, status) |> Map.put(:reason, "HTTP #{status}"),
        else: Map.put(ev, :reason, "network")

    emit.(ev)
  end

  defp retry_status(client, url, headers, body, attempt, resp) do
    retry_after =
      case Req.Response.get_header(resp, "retry-after") do
        [v | _] -> parse_retry_after(v)
        _ -> nil
      end

    # `!= nil`, not truthiness: `Retry-After: 0` means retry now, and 0 is
    # truthy in Elixir but was previously rejected by the parser's `n > 0`.
    sleep_ms =
      if retry_after != nil,
        do: retry_after * 1000,
        else: client.retry_base_ms * Integer.pow(2, attempt) + :rand.uniform(100)

    emit_retry(client, attempt, sleep_ms, resp.status)
    Process.sleep(sleep_ms)
    llm_request(client, url, headers, body, attempt + 1)
  end

  # §8 Resilience — `:fallback_models`. The chain for one model call: the turn's model,
  # then the configured fallbacks, skipping empties and duplicates. The kill switch env
  # is read per call.
  defp model_chain(client, turn_model) do
    disabled =
      String.downcase(System.get_env("TOOLNEXUS_DISABLE_MODEL_FALLBACK") || "") in ["1", "true"]

    extra = if disabled, do: [], else: List.wrap(client.fallback_models)

    [turn_model | extra]
    |> Enum.reject(&(&1 in [nil, ""]))
    |> Enum.uniq()
    |> case do
      [] -> [turn_model]
      chain -> chain
    end
  end

  # One model call over the chain. `build` rebuilds the request body for a model (beforeLLM
  # is NOT re-run). Returns `{{:ok, resp} | {:raise, e, stacktrace}, served_model}`.
  defp llm_request_chain(client, url, headers, build, turn_model, on_fallback) do
    chain_step(client, url, headers, build, model_chain(client, turn_model), on_fallback)
  end

  defp chain_step(client, url, headers, build, [model | rest], on_fallback) do
    result =
      try do
        llm_request(client, url, headers, build.(model), 0)
      rescue
        e -> {:raise, e, __STACKTRACE__}
      end

    case {result, rest} do
      {{:ok, %Req.Response{status: status}, :exhausted}, [next | _]} when status in [503, 529] ->
        on_fallback.(model, next)
        chain_step(client, url, headers, build, rest, on_fallback)

      {{:ok, resp, _}, _} ->
        {{:ok, resp}, model}

      {raised, _} ->
        {raised, model}
    end
  end

  # §8 Gap 2 — one wire call. With a `:transport` the host's function makes the call
  # (LLM path only; retries/deadline/classification run around it here); without one,
  # the default Req pipeline (plus `:http_options`) — byte-identical to before.
  defp wire_call(%{transport: transport}, url, headers, body, receive_timeout)
       when is_function(transport, 1) do
    request = %{
      method: :post,
      url: url,
      headers: headers,
      body: body,
      receive_timeout: receive_timeout
    }

    case transport.(request) do
      {:ok, %{status: status} = resp} ->
        {:ok,
         Req.Response.new(
           status: status,
           headers: Map.get(resp, :headers) || %{},
           body: Map.get(resp, :body)
         )}

      {:error, e} ->
        {:error, e}
    end
  end

  defp wire_call(client, url, headers, body, receive_timeout) do
    base_opts = [method: :post, url: url, headers: headers, json: body, retry: false]

    base_opts =
      if receive_timeout,
        do: Keyword.put(base_opts, :receive_timeout, receive_timeout),
        else: base_opts

    Req.request(Keyword.merge(base_opts, client.http_options))
  end

  # §8 Resilience. Host-classified retry-vs-fail. Absent on_error ⇒ the default classifier
  # (retryable ⇒ retry, else fail), byte-identical to the prior hardcoded rule. No :suspend tier —
  # a failure never becomes a §10 Pending (suspension stays a user-action pause).
  #
  # `retryable_status?/2` decides only the DEFAULT classification; `:retryable_statuses` is
  # ADDITIVE to `@retryable` (see its comment) and never subtractive.
  defp retryable_status?(status, extra),
    do: status in @retryable or (is_list(extra) and status in extra)

  defp classify_error(%{on_error: nil}, %{retryable: retryable}),
    do: if(retryable, do: :retry, else: :fail)

  defp classify_error(%{on_error: fun}, info) when is_function(fun, 1), do: fun.(info)

  # Honour `Retry-After` only in its delay-seconds form: a run of ASCII digits
  # (RFC 9110 §10.2.3) in 0..2_147_483_647. `Integer.parse/1` alone is not enough
  # — it stops at the first non-digit, so it read "5.9" as 5 and silently waited
  # five seconds where every other port fell back to backoff. Fractional, signed,
  # HTTP-date and out-of-range values are not delays we can honour, so the caller
  # backs off rather than guessing. `0` is a real answer, hence the `>= 0` guard.
  @retry_after_max 2_147_483_647
  #
  # Public (but undocumented) so `Toolnexus.Classifier` reuses this rule VERBATIM
  # rather than growing a second one — §8B says there is no second retry policy.
  @doc false
  def parse_retry_after(s) do
    case String.trim(to_string(s)) do
      "" ->
        nil

      trimmed ->
        if String.match?(trimmed, ~r/\A[0-9]+\z/) do
          case Integer.parse(trimmed) do
            {n, ""} when n >= 0 and n <= @retry_after_max -> n
            _ -> nil
          end
        end
    end
  end

  defp error_text(body), do: Jason.encode!(body)

  # One non-streaming LLM call, with an `llm` metric event (ok/error + per-call tokens + ms).
  # `build` is `(model -> body)`; returns `{data, served_model}` (§8 fallback_models).
  defp llm_call_json(client, url, headers, build) do
    t0 = now_ms()

    {result, served} =
      llm_request_chain(client, url, headers, build, client.model, fn _, _ -> :ok end)

    try do
      case result do
        {:raise, e, stack} ->
          reraise e, stack

        {:ok, %Req.Response{status: status, body: data}} when status in 200..299 ->
          {p, c} = per_call(data["usage"], client.style)
          {cr, cw} = per_call_cache(data["usage"], client.style)

          emit(client, %{
            event: "llm",
            model: served,
            status: "ok",
            ms: now_ms() - t0,
            prompt_tokens: p,
            completion_tokens: c,
            cache_read_tokens: cr,
            cache_write_tokens: cw,
            cache_hit_share: cache_hit_share(client.style, p, cr, cw)
          })

          {data, served}

        {:ok, %Req.Response{} = resp} ->
          raise provider_error(resp)
      end
    rescue
      e ->
        emit(client, %{
          event: "llm",
          model: served,
          status: "error",
          ms: now_ms() - t0,
          prompt_tokens: 0,
          completion_tokens: 0,
          cache_read_tokens: 0,
          cache_write_tokens: 0,
          cache_hit_share: 0.0
        })

        reraise e, __STACKTRACE__
    end
  end

  # One streaming LLM call: returns the raw SSE body text (parsed by the caller).
  # `build` is `(model -> body)`; returns `{sse, served_model}`. `emit` receives the
  # `fallback` stream event before each switch (§8 fallback_models).
  defp llm_call_sse(client, url, headers, build, turn_model, emit) do
    on_fallback = fn from, to -> emit.(%{type: "fallback", from: from, to: to}) end
    {result, served} = llm_request_chain(client, url, headers, build, turn_model, on_fallback)

    case result do
      {:raise, e, stack} ->
        reraise e, stack

      {:ok, %Req.Response{status: status, body: data}} when status in 200..299 ->
        sse =
          cond do
            is_binary(data) -> data
            match?({:sse_stream, _}, data) -> data
            true -> error_text(data)
          end

        {sse, served}

      {:ok, %Req.Response{} = resp} ->
        raise provider_error(resp)
    end
  end

  # §8 failure as a VALUE (ADR 0027 / D5): status + body + Retry-After on the exception,
  # and a message that is redacted then capped — never the raw provider body.
  defp provider_error(%Req.Response{status: status, body: body} = resp) do
    # The RAW header verbatim — the waiting rule parses it separately and is unchanged.
    retry_after =
      case Req.Response.get_header(resp, "retry-after") do
        [v | _] -> v
        _ -> nil
      end

    Toolnexus.ProviderError.exception(
      status: status,
      body: body,
      retry_after: retry_after,
      prefix: "LLM"
    )
  end

  # ---- §7F.1 reactive compaction ----

  @overflow_markers [
    "context_length_exceeded",
    "maximum context length",
    "prompt is too long",
    "prompt_too_long",
    "request_too_large",
    "context window"
  ]

  @doc """
  SPEC §7F.1 detection: true iff `status` is 400 or 413 AND the (lowercased) provider error
  body contains a context-overflow marker. A non-binary body (a decoded JSON map) is
  JSON-encoded first.
  """
  @spec context_overflow?(integer() | nil, term()) :: boolean()
  def context_overflow?(status, body) when status in [400, 413] do
    text = if is_binary(body), do: body, else: Jason.encode!(body || "")
    text = String.downcase(text)
    Enum.any?(@overflow_markers, &String.contains?(text, &1))
  end

  def context_overflow?(_status, _body), do: false

  # One LLM call wrapped in the reactive-compaction reaction + breaker. `fun` receives the
  # working transcript and performs the call. Returns `{result, st}`; `st` carries the
  # possibly-compacted transcript and the `ok_since`/`streak` counters across turns.
  defp with_overflow(client, st, turn, fun) do
    result =
      try do
        {:ok, fun.(Map.get(st, :send) || st.messages)}
      rescue
        e -> {:error, e, __STACKTRACE__}
      end

    case result do
      {:ok, res} ->
        {res, Map.put(st, :ok_since, Map.get(st, :ok_since, 0) + 1)}

      {:error, %Toolnexus.ProviderError{status: status, body: body} = e, stack} ->
        hook = client.compact_on_overflow
        overflow? = context_overflow?(status, body)

        cond do
          is_function(hook, 1) and overflow? ->
            react_overflow(client, st, turn, fun, hook, status, body)

          # SPEC 8D.1 on_rejected: offered a refused request that is NOT a context overflow, at most
          # once per turn. A `:messages` / `:send` answer retries the call with it.
          not overflow? and is_function(client.on_rejected, 1) and Map.get(st, :rejected_turn) != turn ->
            st = Map.put(st, :rejected_turn, turn)

            ask = %{
              turn: turn,
              status: status,
              body: body,
              messages: Map.get(st, :send) || st.messages,
              run: client.run
            }

            case client.on_rejected.(ask) do
              %{} = ov when is_map_key(ov, :messages) or is_map_key(ov, :send) ->
                st =
                  st
                  |> then(fn s -> if is_list(ov[:messages]), do: Map.put(s, :messages, ov.messages), else: s end)
                  |> then(fn s -> if is_list(ov[:send]), do: Map.put(s, :send, ov.send), else: s end)

                with_overflow(client, st, turn, fun)

              _ ->
                reraise e, stack
            end

          true ->
            reraise e, stack
        end

      {:error, e, stack} ->
        reraise e, stack
    end
  end

  defp react_overflow(client, st, turn, fun, hook, status, body) do
    ok_since = Map.get(st, :ok_since, 0)
    streak = Map.get(st, :streak, 0)
    streak = if streak > 0 and ok_since < 2, do: streak, else: 0

    if streak == 3 do
      raise Toolnexus.ContextOverflowError, compactions: 3, status: status, body: body
    end

    compacted =
      case hook.(%{messages: st.messages, tools: st.tools, model: st.model, turn: turn}) do
        %{messages: m} when is_list(m) -> m
        _ -> nil
      end

    if is_list(compacted) and length(compacted) < length(st.messages) do
      st = st |> Map.put(:messages, compacted) |> Map.put(:send, nil) |> Map.put(:streak, streak + 1)
      with_overflow(client, Map.put(st, :ok_since, 0), turn, fun)
    else
      raise Toolnexus.ContextOverflowError, compactions: streak, status: status, body: body
    end
  end

  # ---- hooks ----

  defp hook(client, name), do: Map.get(client.hooks || %{}, name)

  defp before_llm(client, messages, tools, turn) do
    case hook(client, :before_llm) do
      f when is_function(f) and not is_function(f, 1) ->
        # Loud, not silent: a wrong-arity hook used to fall through to the no-op
        # branch, so it simply never ran. That is far easier to hit now that hooks
        # also arrive via the §7D runtime and an AgentDef.
        raise ArgumentError,
              "hooks.before_llm must be a 1-arity function taking " <>
                "%{messages:, tools:, model:, turn:}, got arity " <>
                inspect(:erlang.fun_info(f, :arity) |> elem(1))

      f when is_function(f, 1) ->
        case f.(%{messages: messages, tools: tools, model: client.model, turn: turn, run: client.run}) do
          %{} = ov ->
            {Map.get(ov, :messages) || messages, Map.get(ov, :tools) || tools,
             turn_model(client, Map.get(ov, :model)), Map.get(ov, :send)}

          {:error, reason} ->
            # SPEC §8: a failing before_llm stops the call — never swallowed.
            raise Toolnexus.HookError, hook: "before_llm", reason: reason

          _ ->
            {messages, tools, client.model, nil}
        end

      _ ->
        {messages, tools, client.model, nil}
    end
  end

  # SPEC §8 after_round (#192): fire the round-boundary hook and append its injections
  # as user messages. Returns {appended?, st}. A final round fires only when a turn
  # remains; a non-empty injection there continues the loop.
  defp round_end(client, st, turn, final, text) do
    case hook(client, :after_round) do
      f when is_function(f, 1) ->
        if final and turn + 1 >= client.max_turns do
          {false, st}
        else
          case f.(%{turn: turn, final: final, text: text, messages: st.messages, run: client.run}) do
            {:error, reason} ->
              raise Toolnexus.HookError, hook: "after_round", reason: reason

            %{} = out ->
              add =
                (Map.get(out, :inject) || [])
                |> Enum.filter(&(is_binary(&1) and &1 != ""))
                |> Enum.map(&%{"role" => "user", "content" => &1})

              {add != [], %{st | messages: st.messages ++ add}}

            _ ->
              {false, st}
          end
        end

      f when is_function(f) ->
        raise ArgumentError,
              "hooks.after_round must be a 1-arity function taking " <>
                "%{turn:, final:, text:, messages:}"

      _ ->
        {false, st}
    end
  end

  # SPEC §8: a non-empty `model` override applies to THIS turn only (request body +
  # after_llm event); absent/nil/empty => the configured model verbatim.
  defp turn_model(_client, m) when is_binary(m) and m != "", do: m
  defp turn_model(client, _), do: client.model

  # The client as the run reports it: `model` = the last model call's transmitted model.
  defp rc(client, st), do: %{client | model: Map.get(st, :model) || client.model}

  defp after_llm(client, response, turn, model, usage) do
    case hook(client, :after_llm) do
      f when is_function(f, 1) ->
        f.(%{response: response, model: model, turn: turn, usage: usage, run: client.run})

      _ ->
        :ok
    end
  end

  # One call's usage (SPEC 8D.1 `after_llm.usage`): prompt (openai: includes the cached part;
  # anthropic: excludes the cache), completion, cache read and write tokens. Zeros when the provider
  # reported none.
  defp call_usage(raw, style) do
    {p, c} = per_call(raw, style)
    {cr, cw} = per_call_cache(raw, style)
    %{prompt_tokens: p, completion_tokens: c, cache_read_tokens: cr, cache_write_tokens: cw}
  end

  # A streamed call's usage: the run totals minus their values before the call.
  defp stream_call_usage(_client, usage, before_p, before_c, before_cr, before_cw) do
    {cr, cw} = usage_cache(usage)

    %{
      prompt_tokens: usage.prompt_tokens - before_p,
      completion_tokens: usage.completion_tokens - before_c,
      cache_read_tokens: cr - before_cr,
      cache_write_tokens: cw - before_cw
    }
  end

  # ---- tool execution (§10-aware) ----

  defp pending_of(%ToolResult{metadata: %{pending: %Request{} = r}}), do: r
  defp pending_of(_), do: nil

  defp execute_tool(toolkit, name, args, %Context{} = ctx) do
    case find_tool(toolkit, name) do
      nil ->
        %ToolResult{output: "Tool not found: #{name}", is_error: true}

      %Tool{execute: f} ->
        try do
          case f.(args, ctx) do
            %ToolResult{} = r -> r
            other -> %ToolResult{output: to_string(other), is_error: false}
          end
        rescue
          e -> %ToolResult{output: Exception.message(e), is_error: true}
        end
    end
  end

  # Run one tool through before_tool/after_tool hooks (rewrite args, short-circuit, transform).
  # Under :tool_tiers, tool_search is engine-internal (no hooks), and call_tool is unwrapped
  # HERE so hooks, hints and gates see the real tool; the returned args keep the wrapper
  # shape (with any before_tool rewrite inside), so a §10 re-run unwraps the same way.
  defp run_tool(%{tool_tiers: tiers} = client, toolkit, "tool_search", args, _id, _turn)
       when tiers != nil do
    t0 = now_ms()
    result = Toolnexus.ToolTiers.search(tools_of(toolkit), args)
    emit_tool(client, "tool_search", "builtin", result, t0)
    {args, result}
  end

  defp run_tool(client, toolkit, name, args, id, turn) do
    case unwrap_call(client, name, args) do
      {real, inner, true} ->
        {a, result} = run_tool_direct(client, toolkit, real, inner, id, turn)
        {%{"name" => real, "arguments" => a}, result}

      _ ->
        run_tool_direct(client, toolkit, name, args, id, turn)
    end
  end

  defp run_tool_direct(client, toolkit, name, args, id, turn) do
    {source, hints} =
      case find_tool(toolkit, name) do
        %Tool{source: s, hints: h} -> {s, h}
        nil -> {"custom", nil}
      end

    t0 = now_ms()

    {args, short} =
      case hook(client, :before_tool) do
        f when is_function(f, 1) ->
          case f.(%{name: name, args: args, id: id, turn: turn, hints: hints, run: client.run}) do
            %{result: %ToolResult{} = r} -> {args, r}
            %{args: %{} = a} -> {a, nil}
            _ -> {args, nil}
          end

        _ ->
          {args, nil}
      end

    if short do
      # short-circuit (deny/cache/dry-run, or a guard-raised suspension); still a tool call
      # for metrics, but a suspension is classified pending, never an error.
      emit_tool(client, name, source, short, t0)
      {args, short}
    else
      result = execute_tool(toolkit, name, args, %Context{call_id: id, run: client.run})

      # A suspension (§10) is not a real result: skip after_tool on it — the resolved result
      # (post-wait_for) still flows through after_tool in resolve_pending.
      result =
        case hook(client, :after_tool) do
          f when is_function(f, 1) ->
            if pending_of(result) do
              result
            else
              case f.(%{name: name, args: args, result: result, id: id, turn: turn, run: client.run}) do
                %{result: %ToolResult{} = r} -> r
                _ -> result
              end
            end

          _ ->
            result
        end

      emit_tool(client, name, source, result, t0)
      {args, result}
    end
  end

  # §10: resolve a suspended tool result. Returns {result, halted_request | nil}.
  defp resolve_pending(client, toolkit, name, args, %Request{} = request, id, turn, owner \\ nil) do
    {name, args, _} = unwrap_call(client, name, args)

    case {client.wait_for_ctx, client.wait_for} do
      {nil, nil} ->
        {%ToolResult{output: request.prompt, is_error: true}, request}

      {wait_for_ctx, wait_for} ->
        answer =
          if wait_for_ctx,
            do: wait_for_ctx.(%Context{call_id: id, signal: owner || self(), run: client.run}, request),
            else: wait_for.(request)

        if Answer.ok?(answer) do
          t0 = now_ms()
          answer = as_answer(answer)
          result = execute_tool(toolkit, name, args, %Context{call_id: id, answer: answer, run: client.run})

          result =
            case hook(client, :after_tool) do
              f when is_function(f, 1) ->
                case f.(%{name: name, args: args, result: result, id: id, turn: turn, run: client.run}) do
                  %{result: %ToolResult{} = r} -> r
                  _ -> result
                end

              _ ->
                result
            end

          source =
            case find_tool(toolkit, name) do
              %Tool{source: s} -> s
              nil -> "custom"
            end

          emit_tool(client, name, source, result, t0)

          # never loop forever on the same request
          result =
            if pending_of(result),
              do: %ToolResult{output: "unresolved: #{request.prompt}", is_error: true},
              else: result

          {result, nil}
        else
          {%ToolResult{output: "declined/expired: #{request.prompt}", is_error: true}, nil}
        end
    end
  end

  # §10 keys are fixed across ports, so an answer that made a JSON round-trip
  # (string keys) must be accepted exactly like an atom-keyed one (ADR 0026 / D4).
  defp as_answer(a), do: Answer.coerce(a)

  # One call's safety; looks through call_tool to the tool it names. Unknown ⇒ unsafe.
  defp call_safe?(client, toolkit, name, args) do
    if client.tool_tiers != nil and name == "tool_search" do
      true
    else
      {real, inner, _} = unwrap_call(client, name, if(is_map(args), do: args, else: %{}))
      tool = if toolkit, do: find_tool(toolkit, real)
      Toolnexus.ToolScheduling.concurrency_safe?(tool, if(is_map(inner), do: inner, else: %{}))
    end
  end

  # Run one response's calls under the tool schedule (SPEC §8 "Tool scheduling").
  defp schedule_calls(client, toolkit, items, key, fun) do
    Toolnexus.ToolScheduling.schedule(
      items,
      fn item ->
        {name, args} = key.(item)
        call_safe?(client, toolkit, name, args)
      end,
      Toolnexus.ToolScheduling.resolve_max_tool_concurrency(client.max_tool_concurrency),
      fun
    )
  end

  # Execute the tool calls of a turn under the tool schedule; results come back in call order.
  defp exec_calls(client, toolkit, calls, turn) do
    guard = TurnGuard.current()
    owner = self()

    schedule_calls(
      client,
      toolkit,
      calls,
      fn {_id, name, args} -> {name, args} end,
      fn {call_id, name, args} ->
        {args, result} = run_tool(client, toolkit, name, args, call_id, turn)
        report_tool(client, guard, call_id, name, result)

        {result, halted} =
          case pending_of(result) do
            nil -> {result, nil}
            req -> resolve_pending(client, toolkit, name, args, req, call_id, turn, owner)
          end

        %{id: call_id, name: name, args: args, result: result, halted: halted}
      end
    )
  end

  # ---- §1B content parts: canonical transcript in, provider blocks out ----

  # A string prompt yields the pre-0.17 message byte-for-byte; a parts list is stored as
  # its wire maps, preserving the caller's ordering (SPEC §7).
  defp user_message(prompt) when is_binary(prompt), do: %{"role" => "user", "content" => prompt}

  defp user_message(parts) when is_list(parts),
    do: %{"role" => "user", "content" => Enum.map(parts, &ContentPart.to_map/1)}

  defp parts_of(%ToolResult{parts: parts}) when is_list(parts), do: parts
  defp parts_of(_), do: []

  @doc false
  # SPEC §7G.6 model visibility: the parts of a tool result that message assembly (§8A)
  # emits to the model. For a `source: "media"` result only image parts — video and audio
  # stay in `tool_calls[].parts` / `RunResult.files`; the model sees just `output`.
  def model_parts(%ToolResult{metadata: %{source: "media"}} = result),
    do: Enum.filter(parts_of(result), &(&1.type == "image"))

  def model_parts(result), do: parts_of(result)

  # The canonical `tool` message. `parts`/`tool_name` are toolnexus keys, stripped before
  # the request goes out; a result with no parts is byte-identical to pre-0.17.
  defp tool_message(id, name, result) do
    base = %{"role" => "tool", "tool_call_id" => id, "content" => result.output}

    case model_parts(result) do
      [] ->
        base

      parts ->
        base
        |> Map.put("parts", Enum.map(parts, &ContentPart.to_map/1))
        |> Map.put("tool_name", name)
    end
  end

  # Hand a finished (non-suspended) tool result to the turn guard, encoded in the
  # active dialect, so a turn cancelled mid-batch keeps the results that finished.
  defp report_tool(_client, nil, _id, _name, _result), do: :ok

  defp report_tool(client, guard, id, name, result) do
    if pending_of(result) == nil do
      entry =
        if client.style == "anthropic",
          do: tool_result_block(id, result),
          else: tool_message(id, name, result)

      TurnGuard.tool_done(guard, id, entry)
    end

    :ok
  end

  defp tool_result_block(id, result) do
    base = %{
      "type" => "tool_result",
      "tool_use_id" => id,
      "content" => result.output,
      "is_error" => result.is_error
    }

    case model_parts(result) do
      [] -> base
      parts -> Map.put(base, "parts", Enum.map(parts, &ContentPart.to_map/1))
    end
  end

  # SPEC §8A. Turn the canonical transcript into provider messages: content parts become
  # provider blocks under a positive allowlist, and non-text tool-result parts ride
  # natively (anthropic) or are relocated into one synthetic `user` message (openai).
  # The synthetic message is an adapter artifact — it never enters `RunResult.messages`,
  # the ConversationStore, or `translate` output.
  defp wire_messages(client, messages, "anthropic"),
    do: Enum.map(messages, &encode_anthropic_message(client, &1))

  defp wire_messages(client, messages, "openai"),
    do: encode_openai_messages(client, messages, [], [])

  defp encode_openai_messages(_client, [], acc, relocated),
    do: Enum.reverse(flush_relocation(relocated, acc))

  defp encode_openai_messages(client, [m | rest], acc, relocated) do
    if is_map(m) and Map.get(m, "role") == "tool" do
      {msg, moved} = openai_tool_message(client, m)
      encode_openai_messages(client, rest, [msg | acc], relocated ++ moved)
    else
      acc = flush_relocation(relocated, acc)
      encode_openai_messages(client, rest, [encode_openai_message(client, m) | acc], [])
    end
  end

  defp flush_relocation([], acc), do: acc
  defp flush_relocation(blocks, acc), do: [%{"role" => "user", "content" => blocks} | acc]

  defp openai_tool_message(client, m) do
    parts = Map.get(m, "parts") || []
    # a harness that rendered the transcript names the tool in `name` (SPEC 8D); the canonical
    # transcript uses `tool_name`. Either way it never goes to the provider.
    name = Map.get(m, "tool_name") || if(parts != [], do: Map.get(m, "name")) || ""
    id = Map.get(m, "tool_call_id")
    msg = Map.drop(m, if(parts != [], do: ["parts", "tool_name", "name"], else: ["parts", "tool_name"]))

    {text_parts, non_text} =
      Enum.split_with(parts, &(is_map(&1) and Map.get(&1, "type") == "text"))

    msg =
      case text_parts do
        [] ->
          msg

        texts ->
          Map.put(
            msg,
            "content",
            [%{"type" => "text", "text" => Map.get(msg, "content") || ""}] ++
              encode_parts(client, texts, :derived, "openai")
          )
      end

    moved =
      Enum.flat_map(non_text, fn part ->
        [%{"type" => "text", "text" => "Output of tool #{name} (#{id}):"}] ++
          encode_parts(client, [part], :derived, "openai")
      end)

    {msg, moved}
  end

  defp encode_openai_message(client, m) when is_map(m) do
    case Map.get(m, "content") do
      content when is_list(content) ->
        Map.put(m, "content", encode_content_list(client, content, "openai"))

      _ ->
        m
    end
  end

  defp encode_openai_message(_client, m), do: m

  defp encode_anthropic_message(client, m) when is_map(m) do
    case Map.get(m, "content") do
      content when is_list(content) ->
        Map.put(m, "content", encode_content_list(client, content, "anthropic"))

      _ ->
        m
    end
  end

  defp encode_anthropic_message(_client, m), do: m

  defp encode_content_list(client, content, style) do
    Enum.flat_map(content, fn entry ->
      cond do
        ContentPart.part?(entry) ->
          encode_parts(client, [entry], :attached, style)

        is_map(entry) and Map.get(entry, "type") == "tool_result" ->
          [anthropic_tool_result(client, entry)]

        true ->
          [entry]
      end
    end)
  end

  # Anthropic keeps non-text tool-result parts natively, inside `tool_result.content`,
  # keyed to the `tool_use_id` — no relocation, no lost association (SPEC §8A).
  defp anthropic_tool_result(client, block) do
    case Map.get(block, "parts") do
      parts when is_list(parts) and parts != [] ->
        text = %{"type" => "text", "text" => Map.get(block, "content") || ""}

        block
        |> Map.delete("parts")
        |> Map.put("content", [text] ++ encode_parts(client, parts, :derived, "anthropic"))

      _ ->
        Map.delete(block, "parts")
    end
  end

  defp encode_parts(client, parts, provenance, style),
    do:
      ContentPart.encode(parts, style,
        provenance: provenance,
        on_unsupported: client.on_unsupported_part,
        max_part_bytes: client.max_part_bytes
      )

  defp tool_call_record(client, s), do: call_record(client, s.name, s.args, s.result, s.id)

  # A RunResult tool_calls entry. Under :tool_tiers a `call_tool` call records the REAL tool
  # and its inner args (after any before_tool rewrite), as hooks and stream events see it;
  # the transcript keeps the wrapper. tool_search stays tool_search.
  defp call_record(client, name, args, result, call_id) do
    {name, args, _} = unwrap_call(client, name, args)

    rec = %{
      name: name,
      args: args,
      output: result.output,
      is_error: result.is_error,
      metadata: result.metadata
    }

    # §8: `parts` present iff the ToolResult had parts. `:__call_id` is internal — it
    # feeds RunResult.files (callId) and is stripped before the record is returned.
    case result.parts do
      [_ | _] = parts ->
        rec
        |> Map.put(:parts, parts)
        |> Map.put(:__call_id, call_id)
        |> Map.put(:__paths, result.paths)

      _ ->
        rec
    end
  end

  # §8 RunResult: strip the internal call id and collect every non-text part, in call order.
  defp finish_calls(tool_calls) do
    {Enum.map(tool_calls, &Map.drop(&1, [:__call_id, :__paths])),
     run_files(tool_calls) ++ take_agent_files()}
  end

  @doc false
  # §8 RunResult.files from tool-call records (internal keys still on): every non-text part,
  # in call order; `path` iff the part came from a media file with a local path (§7G.12 D20).
  def run_files(tool_calls) do
    for %{parts: parts} = rec <- tool_calls,
        {%{type: type} = p, path} <- Enum.zip(parts, paths_for(rec, parts)),
        type != "text" do
      %{type: type, mime_type: p.mime_type, from: rec.name, call_id: rec[:__call_id]}
      |> then(fn f -> if p.url, do: Map.put(f, :url, p.url), else: f end)
      |> then(fn f -> if p.data, do: Map.put(f, :data, p.data), else: f end)
      |> then(fn f -> if Map.get(p, :name), do: Map.put(f, :name, p.name), else: f end)
      |> then(fn f -> if path, do: Map.put(f, :path, path), else: f end)
    end
  end

  defp paths_for(rec, parts) do
    case rec[:__paths] do
      paths when is_list(paths) and length(paths) == length(parts) -> paths
      _ -> List.duplicate(nil, length(parts))
    end
  end

  # ---- non-streaming: openai ----

  defp run_openai(client, prompt, toolkit, history) do
    key = resolve_key(client)
    run_start = now_ms()

    messages =
      if history && history != [] do
        history
      else
        sys = system(client, toolkit)
        if sys != "", do: [%{"role" => "system", "content" => sys}], else: []
      end

    messages = messages ++ [user_message(prompt)]
    tools = Enum.map(request_tools(client, toolkit), &to_openai_schema/1)

    st = %{
      messages: messages,
      tools: tools,
      tool_calls: [],
      usage: zero_usage(),
      turns: 0,
      model: client.model,
      rec: new_recovery()
    }

    loop_openai(client, toolkit, key, run_start, st, 0)
  end

  # §10 addendum / §7D: a maxTurns stop with the model still emitting tool calls is a
  # LIMIT stop — status "incomplete", never a silent "done".
  defp loop_openai(client, _toolkit, _key, run_start, st, turn) when turn >= client.max_turns do
    end_run(
      rc(client, st),
      run_start,
      last_text(st.messages),
      st.messages,
      st.tool_calls,
      st.turns,
      st.usage,
      "incomplete"
    )
  end

  defp loop_openai(client, toolkit, key, run_start, st, turn) do
    TurnGuard.checkpoint(st.messages)
    st = %{st | turns: st.turns + 1}
    {messages, tools, tmodel, send} = before_llm(client, st.messages, st.tools, turn)
    st = Map.merge(st, %{messages: messages, tools: tools, model: tmodel, send: send})

    {{data, tmodel}, st} =
      try do
        with_overflow(client, st, turn, fn messages ->
          llm_call_json(
            %{client | model: tmodel},
            openai_url(client),
            headers_for(client, key),
            fn m -> openai_body(%{client | model: m}, messages, tools, false) end
          )
        end)
      rescue
        e ->
          emit_run_error(rc(client, st), run_start, st.tool_calls, st.turns, st.usage, e)
          reraise e, __STACKTRACE__
      end

    st = %{st | model: tmodel}

    st = %{st | usage: add_usage(st.usage, data["usage"], client.style)}
    after_llm(client, data, turn, tmodel, call_usage(data["usage"], client.style))
    choice = data["choices"] |> List.first()
    msg = Map.get(choice, "message")
    st = %{st | messages: st.messages ++ [msg]}
    TurnGuard.checkpoint(st.messages)
    calls = msg["tool_calls"] || []
    malformed = Enum.any?(calls, &malformed_args?(&1["function"]["arguments"]))
    truncated = choice["finish_reason"] == "length"

    case recover(client, st, turn, calls != [], malformed, truncated, msg["content"] || "") do
      {:recover, st} ->
        loop_openai(client, toolkit, key, run_start, st, turn + 1)

      {:proceed, st} ->
        loop_openai_tail(client, toolkit, key, run_start, st, turn, msg, calls)
    end
  end

  defp loop_openai_tail(client, toolkit, key, run_start, st, turn, msg, calls) do
    if calls == [] do
      case round_end(client, st, turn, true, st.rec.carry <> (msg["content"] || "")) do
        {true, st} ->
          loop_openai(client, toolkit, key, run_start, reset_carry(st), turn + 1)

        {false, st} ->
          text = st.rec.carry <> (msg["content"] || "")

          case verify_gate(client, st, turn, text) do
            {:retry, st} ->
              loop_openai(client, toolkit, key, run_start, reset_carry(st), turn + 1)

            {:finish, st, v} ->
              end_verified(client, run_start, text, st, v)
          end
      end
    else
      st = reset_carry(st)

      call_specs =
        Enum.map(calls, fn call ->
          {call["id"], call["function"]["name"], safe_json(call["function"]["arguments"])}
        end)

      settled = exec_calls(client, toolkit, call_specs, turn)

      # Record in tool-call order; on the FIRST durable halt, surface it and stop (G3) —
      # later suspensions' placeholder results never enter the transcript.
      case fold_openai_results(client, st, settled) do
        {:halted, st, request} ->
          pending_run(
            rc(client, st),
            run_start,
            request,
            st.messages,
            st.tool_calls,
            st.turns,
            st.usage
          )

        {:ok, st} ->
          {_, st} = round_end(client, st, turn, false, "")
          loop_openai(client, toolkit, key, run_start, st, turn + 1)
      end
    end
  end

  defp fold_openai_results(client, st, settled) do
    Enum.reduce_while(settled, {:ok, st}, fn s, {:ok, st} ->
      st = %{
        st
        | tool_calls: st.tool_calls ++ [tool_call_record(client, s)],
          messages: st.messages ++ [tool_message(s.id, s.name, s.result)]
      }

      if s.halted, do: {:halt, {:halted, st, s.halted}}, else: {:cont, {:ok, st}}
    end)
  end

  # ---- non-streaming: anthropic ----

  defp run_anthropic(client, prompt, toolkit, history) do
    key = resolve_key(client)
    run_start = now_ms()
    sys = system(client, toolkit)

    messages =
      if history && history != [],
        do: history ++ [user_message(prompt)],
        else: [user_message(prompt)]

    tools = Enum.map(request_tools(client, toolkit), &to_anthropic_schema/1)

    st = %{
      messages: messages,
      tools: tools,
      tool_calls: [],
      usage: zero_usage(),
      turns: 0,
      model: client.model,
      rec: new_recovery()
    }

    loop_anthropic(client, toolkit, key, sys, run_start, st, 0)
  end

  defp loop_anthropic(client, _toolkit, _key, _sys, run_start, st, turn)
       when turn >= client.max_turns do
    end_run(
      rc(client, st),
      run_start,
      "",
      st.messages,
      st.tool_calls,
      st.turns,
      st.usage,
      "incomplete"
    )
  end

  defp loop_anthropic(client, toolkit, key, sys, run_start, st, turn) do
    TurnGuard.checkpoint(st.messages)
    st = %{st | turns: st.turns + 1}
    {messages, tools, tmodel, send} = before_llm(client, st.messages, st.tools, turn)
    st = Map.merge(st, %{messages: messages, tools: tools, model: tmodel, send: send})

    {{data, tmodel}, st} =
      try do
        with_overflow(client, st, turn, fn messages ->
          llm_call_json(
            %{client | model: tmodel},
            anthropic_url(client),
            headers_for(client, key),
            fn m -> anthropic_body(%{client | model: m}, sys, messages, tools, false) end
          )
        end)
      rescue
        e ->
          emit_run_error(rc(client, st), run_start, st.tool_calls, st.turns, st.usage, e)
          reraise e, __STACKTRACE__
      end

    st = %{st | model: tmodel}

    st = %{st | usage: add_usage(st.usage, data["usage"], client.style)}
    after_llm(client, data, turn, tmodel, call_usage(data["usage"], client.style))
    raw_content = data["content"] || []
    # §8.x: Anthropic rejects empty text blocks in history — omit them.
    content = raw_content |> Enum.map(&normalize_use/1) |> Enum.reject(&empty_text_block?/1)
    {st, appended} = append_assistant(st, content)
    TurnGuard.checkpoint(st.messages)
    uses = Enum.filter(content, &(&1["type"] == "tool_use"))
    text = content |> Enum.filter(&(&1["type"] == "text")) |> Enum.map_join("", & &1["text"])

    malformed =
      Enum.any?(raw_content, &(&1["type"] == "tool_use" and malformed_input?(&1["input"])))

    truncated = data["stop_reason"] == "max_tokens"

    case recover(client, st, turn, uses != [], malformed, truncated, text, appended) do
      {:recover, st} ->
        loop_anthropic(client, toolkit, key, sys, run_start, st, turn + 1)

      {:proceed, st} ->
        loop_anthropic_tail(client, toolkit, key, sys, run_start, st, turn, uses, text)
    end
  end

  defp loop_anthropic_tail(client, toolkit, key, sys, run_start, st, turn, uses, text) do
    if uses == [] do
      text = st.rec.carry <> text

      case round_end(client, st, turn, true, text) do
        {true, st} ->
          loop_anthropic(client, toolkit, key, sys, run_start, reset_carry(st), turn + 1)

        {false, st} ->
          case verify_gate(client, st, turn, text) do
            {:retry, st} ->
              loop_anthropic(client, toolkit, key, sys, run_start, reset_carry(st), turn + 1)

            {:finish, st, v} ->
              end_verified(client, run_start, text, st, v)
          end
      end
    else
      st = reset_carry(st)
      call_specs = Enum.map(uses, fn use -> {use["id"], use["name"], use["input"]} end)
      settled = exec_calls(client, toolkit, call_specs, turn)

      # Record in tool-call order; on the FIRST durable halt include that tool_result block,
      # stop building the content, and surface it (G3).
      {blocks, records, halted} =
        Enum.reduce_while(settled, {[], [], nil}, fn s, {blocks, records, _} ->
          blocks =
            blocks ++
              [tool_result_block(s.id, s.result)]

          records = records ++ [tool_call_record(client, s)]

          if s.halted,
            do: {:halt, {blocks, records, s.halted}},
            else: {:cont, {blocks, records, nil}}
        end)

      st = %{
        st
        | tool_calls: st.tool_calls ++ records,
          messages: st.messages ++ [%{"role" => "user", "content" => blocks}]
      }

      if halted do
        pending_run(
          rc(client, st),
          run_start,
          halted,
          st.messages,
          st.tool_calls,
          st.turns,
          st.usage
        )
      else
        {_, st} = round_end(client, st, turn, false, "")
        loop_anthropic(client, toolkit, key, sys, run_start, st, turn + 1)
      end
    end
  end

  # ---- streaming ----

  defp do_stream(client, prompt, toolkit, opts, emit) do
    id = opts[:id]
    client = client |> arm_deadline() |> start_run(id)

    try do
      do_stream_run(client, prompt, toolkit, opts, emit, id)
    after
      Toolnexus.Harness.end_run(client)
    end
  end

  defp do_stream_run(client, prompt, toolkit, opts, emit, id) do
    _ = opts
    toolkit = Toolnexus.Harness.tools_for_run(client, toolkit)
    history = if id, do: store_get(client.store, id) || [], else: nil

    emit_ev = fn
      %{type: "done", result: result} = ev ->
        if id do
          store_save(client.store, id, result.messages)
          TurnGuard.complete()
        end

        emit.(if id, do: %{ev | result: %{result | conversation_id: id}}, else: ev)

      ev ->
        emit.(ev)
    end

    # §8 Retry event: the streaming path alone carries a retry emitter into llm_request.
    sclient = %{client | retry_emit: emit_ev}

    # A stream is cancelled by halting it (its worker is killed) or by an error;
    # either way the guard saves the partial transcript (SPEC §8).
    TurnGuard.run(id, client.store, client.style, fn ->
      case client.style do
        "anthropic" -> stream_anthropic(sclient, prompt, toolkit, history, emit_ev)
        _ -> stream_openai(sclient, prompt, toolkit, history, emit_ev)
      end
    end)
  end

  # ---- streaming: openai ----

  defp stream_openai(client, prompt, toolkit, history, emit) do
    key = resolve_key(client)
    run_start = now_ms()

    messages =
      if history && history != [] do
        history
      else
        sys = system(client, toolkit)
        if sys != "", do: [%{"role" => "system", "content" => sys}], else: []
      end

    messages = messages ++ [user_message(prompt)]
    tools = Enum.map(request_tools(client, toolkit), &to_openai_schema/1)

    st = %{
      messages: messages,
      tools: tools,
      tool_calls: [],
      usage: zero_usage(),
      turns: 0,
      model: client.model,
      rec: new_recovery()
    }

    stream_loop_openai(client, toolkit, key, run_start, st, 0, emit)
  end

  defp stream_loop_openai(client, _toolkit, _key, run_start, st, turn, emit)
       when turn >= client.max_turns do
    emit.(%{
      type: "done",
      result:
        end_run(
          rc(client, st),
          run_start,
          last_text(st.messages),
          st.messages,
          st.tool_calls,
          st.turns,
          st.usage,
          "incomplete"
        )
    })
  end

  defp stream_loop_openai(client, toolkit, key, run_start, st, turn, emit) do
    TurnGuard.checkpoint(st.messages)
    st = %{st | turns: st.turns + 1}
    {messages, tools, tmodel, send} = before_llm(client, st.messages, st.tools, turn)
    st = Map.merge(st, %{messages: messages, tools: tools, model: tmodel, send: send})
    t0 = now_ms()
    %{prompt_tokens: before_p, completion_tokens: before_c} = st.usage
    {before_cr, before_cw} = usage_cache(st.usage)

    {{content, calls, usage, finish, tmodel}, st} =
      try do
        with_overflow(client, st, turn, fn messages ->
          {sse, served} =
            llm_call_sse(
              client,
              openai_url(client),
              headers_for(client, key),
              fn m -> openai_body(%{client | model: m}, messages, tools, true) end,
              tmodel,
              emit
            )

          {content, calls, usage, finish} = parse_openai_sse(sse, st.usage, emit)
          {content, calls, usage, finish, served}
        end)
      rescue
        e ->
          emit(client, %{
            event: "llm",
            model: tmodel,
            status: "error",
            ms: now_ms() - t0,
            prompt_tokens: 0,
            completion_tokens: 0,
            cache_read_tokens: 0,
            cache_write_tokens: 0,
            cache_hit_share: 0.0
          })

          emit_run_error(rc(client, st), run_start, st.tool_calls, st.turns, st.usage, e)
          reraise e, __STACKTRACE__
      end

    st = %{st | usage: usage, model: tmodel}

    emit(client, %{
      event: "llm",
      model: tmodel,
      status: "ok",
      ms: now_ms() - t0,
      prompt_tokens: usage.prompt_tokens - before_p,
      completion_tokens: usage.completion_tokens - before_c,
      cache_read_tokens: elem(usage_cache(usage), 0) - before_cr,
      cache_write_tokens: elem(usage_cache(usage), 1) - before_cw,
      cache_hit_share:
        cache_hit_share(
          client.style,
          usage.prompt_tokens - before_p,
          elem(usage_cache(usage), 0) - before_cr,
          elem(usage_cache(usage), 1) - before_cw
        )
    })

    after_llm(
      client,
      %{streamed: true, usage: usage},
      turn,
      tmodel,
      stream_call_usage(client, usage, before_p, before_c, before_cr, before_cw)
    )

    malformed = Enum.any?(calls, &malformed_args?(&1.args))
    probe = %{st | messages: st.messages ++ [%{"role" => "assistant", "content" => content}]}

    case recover(client, probe, turn, calls != [], malformed, finish == "length", content) do
      {:recover, st} ->
        stream_loop_openai(client, toolkit, key, run_start, st, turn + 1, emit)

      {:proceed, probe} ->
        st = %{st | rec: probe.rec}
        stream_openai_tail(client, toolkit, key, run_start, st, turn, emit, content, calls)
    end
  end

  defp stream_openai_tail(client, toolkit, key, run_start, st, turn, emit, content, calls) do
    if calls == [] do
      st = %{st | messages: st.messages ++ [%{"role" => "assistant", "content" => content}]}

      case round_end(client, st, turn, true, st.rec.carry <> content) do
        {true, st} ->
          stream_loop_openai(client, toolkit, key, run_start, reset_carry(st), turn + 1, emit)

        {false, st} ->
          text = st.rec.carry <> content

          case verify_gate(client, st, turn, text) do
            {:retry, st} ->
              stream_loop_openai(client, toolkit, key, run_start, reset_carry(st), turn + 1, emit)

            {:finish, st, v} ->
              emit.(%{type: "usage", usage: st.usage})
              emit.(%{type: "done", result: end_verified(client, run_start, text, st, v)})
          end
      end
    else
      st = reset_carry(st)

      assistant = %{
        "role" => "assistant",
        "content" => if(content == "", do: nil, else: content),
        "tool_calls" =>
          Enum.map(calls, fn c ->
            %{
              "id" => c.id,
              "type" => "function",
              "function" => %{"name" => c.name, "arguments" => c.args}
            }
          end)
      }

      st = %{st | messages: st.messages ++ [assistant]}
      TurnGuard.checkpoint(st.messages)
      guard = TurnGuard.current()

      Enum.each(calls, fn c ->
        emit.(tool_event(client, %{type: "tool_call", id: c.id}, c.name, safe_json(c.args)))
      end)

      settled =
        schedule_calls(client, toolkit, calls, fn c -> {c.name, safe_json(c.args)} end, fn c ->
          r = run_tool(client, toolkit, c.name, safe_json(c.args), c.id, turn)
          report_tool(client, guard, c.id, c.name, elem(r, 1))
          r
        end)

      outcome =
        calls
        |> Enum.zip(settled)
        |> Enum.reduce_while({:ok, st}, fn {c, {args, result}}, {:ok, st} ->
          {result, halted} =
            case pending_of(result) do
              nil ->
                {result, nil}

              req ->
                # surface BEFORE wait_for so a channel can push the link
                emit.(%{type: "pending", request: req})
                resolve_pending(client, toolkit, c.name, args, req, c.id, turn)
            end

          st = %{
            st
            | tool_calls: st.tool_calls ++ [call_record(client, c.name, args, result, c.id)],
              messages: st.messages ++ [tool_message(c.id, c.name, result)]
          }

          if halted do
            {:halt, {:halted, st, halted}}
          else
            emit.(
              tool_event(
                client,
                %{
                  type: "tool_result",
                  id: c.id,
                  output: result.output,
                  is_error: result.is_error,
                  metadata: result.metadata
                },
                c.name,
                safe_json(c.args)
              )
              |> Map.delete(:args)
            )

            {:cont, {:ok, st}}
          end
        end)

      case outcome do
        {:halted, st, request} ->
          emit.(%{
            type: "done",
            result:
              pending_run(
                rc(client, st),
                run_start,
                request,
                st.messages,
                st.tool_calls,
                st.turns,
                st.usage
              )
          })

        {:ok, st} ->
          {_, st} = round_end(client, st, turn, false, "")
          stream_loop_openai(client, toolkit, key, run_start, st, turn + 1, emit)
      end
    end
  end

  defp parse_openai_sse(body, usage, emit) do
    acc0 = %{content: "", slots: %{}, order: [], usage: usage, finish: nil}

    lines =
      case body do
        {:sse_stream, chunks} ->
          Stream.flat_map(chunks, fn
            {:event, _} = ev -> [ev]
            chunk -> sse_lines(chunk)
          end)

        _ ->
          sse_lines(body)
      end

    acc =
      lines
      |> Enum.reduce_while(acc0, fn
        {:event, ev}, acc ->
          # A pass-through event from an in-process streaming generate (a thought, a
          # coding agent's own tool use): reported to the consumer, never executed.
          emit.(ev)
          {:cont, acc}

        line, acc ->
          if String.starts_with?(line, "data:") do
            payload = line |> String.slice(5..-1//1) |> String.trim()

            if payload == "[DONE]" do
              {:halt, acc}
            else
              {:cont, apply_openai_chunk(acc, safe_parse(payload), emit)}
            end
          else
            {:cont, acc}
          end
      end)

    calls = Enum.map(acc.order, &acc.slots[&1])
    {acc.content, calls, acc.usage, acc.finish}
  end

  defp apply_openai_chunk(acc, nil, _emit), do: acc

  defp apply_openai_chunk(acc, j, emit) do
    acc = if j["usage"], do: %{acc | usage: add_usage(acc.usage, j["usage"], "openai")}, else: acc
    choice = j["choices"] |> List.wrap() |> List.first()
    delta = choice && choice["delta"]

    acc =
      case choice && choice["finish_reason"] do
        fr when is_binary(fr) and fr != "" -> %{acc | finish: fr}
        _ -> acc
      end

    acc =
      case delta && delta["content"] do
        d when is_binary(d) and d != "" ->
          emit.(%{type: "text", delta: d})
          %{acc | content: acc.content <> d}

        _ ->
          acc
      end

    Enum.reduce(List.wrap(delta && delta["tool_calls"]), acc, fn tc, acc ->
      index = tc["index"]
      slot = Map.get(acc.slots, index, %{id: "", name: "", args: ""})
      slot = if tc["id"], do: %{slot | id: tc["id"]}, else: slot
      f = tc["function"] || %{}
      slot = if f["name"], do: %{slot | name: slot.name <> f["name"]}, else: slot
      slot = if f["arguments"], do: %{slot | args: slot.args <> f["arguments"]}, else: slot
      order = if index in acc.order, do: acc.order, else: acc.order ++ [index]
      %{acc | slots: Map.put(acc.slots, index, slot), order: order}
    end)
  end

  # ---- streaming: anthropic ----

  defp stream_anthropic(client, prompt, toolkit, history, emit) do
    key = resolve_key(client)
    run_start = now_ms()
    sys = system(client, toolkit)

    messages =
      if history && history != [],
        do: history ++ [user_message(prompt)],
        else: [user_message(prompt)]

    tools = Enum.map(request_tools(client, toolkit), &to_anthropic_schema/1)

    st = %{
      messages: messages,
      tools: tools,
      tool_calls: [],
      usage: zero_usage(),
      turns: 0,
      model: client.model,
      rec: new_recovery()
    }

    stream_loop_anthropic(client, toolkit, key, sys, run_start, st, 0, emit)
  end

  defp stream_loop_anthropic(client, _toolkit, _key, _sys, run_start, st, turn, emit)
       when turn >= client.max_turns do
    emit.(%{
      type: "done",
      result:
        end_run(
          rc(client, st),
          run_start,
          "",
          st.messages,
          st.tool_calls,
          st.turns,
          st.usage,
          "incomplete"
        )
    })
  end

  defp stream_loop_anthropic(client, toolkit, key, sys, run_start, st, turn, emit) do
    TurnGuard.checkpoint(st.messages)
    st = %{st | turns: st.turns + 1}
    {messages, tools, tmodel, send} = before_llm(client, st.messages, st.tools, turn)
    st = Map.merge(st, %{messages: messages, tools: tools, model: tmodel, send: send})
    t0 = now_ms()
    %{prompt_tokens: before_p, completion_tokens: before_c} = st.usage
    {before_cr, before_cw} = usage_cache(st.usage)

    {{blocks, stop_reason, usage, tmodel}, st} =
      try do
        with_overflow(client, st, turn, fn messages ->
          {sse, served} =
            llm_call_sse(
              client,
              anthropic_url(client),
              headers_for(client, key),
              fn m -> anthropic_body(%{client | model: m}, sys, messages, tools, true) end,
              tmodel,
              emit
            )

          {blocks, stop_reason, usage} = parse_anthropic_sse(sse, st.usage, emit)
          {blocks, stop_reason, usage, served}
        end)
      rescue
        e ->
          emit(client, %{
            event: "llm",
            model: tmodel,
            status: "error",
            ms: now_ms() - t0,
            prompt_tokens: 0,
            completion_tokens: 0,
            cache_read_tokens: 0,
            cache_write_tokens: 0,
            cache_hit_share: 0.0
          })

          emit_run_error(rc(client, st), run_start, st.tool_calls, st.turns, st.usage, e)
          reraise e, __STACKTRACE__
      end

    st = %{st | usage: usage, model: tmodel}

    emit(client, %{
      event: "llm",
      model: tmodel,
      status: "ok",
      ms: now_ms() - t0,
      prompt_tokens: usage.prompt_tokens - before_p,
      completion_tokens: usage.completion_tokens - before_c,
      cache_read_tokens: elem(usage_cache(usage), 0) - before_cr,
      cache_write_tokens: elem(usage_cache(usage), 1) - before_cw,
      cache_hit_share:
        cache_hit_share(
          client.style,
          usage.prompt_tokens - before_p,
          elem(usage_cache(usage), 0) - before_cr,
          elem(usage_cache(usage), 1) - before_cw
        )
    })

    after_llm(
      client,
      %{streamed: true, usage: usage},
      turn,
      tmodel,
      stream_call_usage(client, usage, before_p, before_c, before_cr, before_cw)
    )

    content =
      Enum.map(blocks, fn b ->
        if b.type == "tool_use" do
          %{
            "type" => "tool_use",
            "id" => b.id,
            "name" => b.name,
            "input" => safe_json(if(b.json == "", do: "{}", else: b.json))
          }
        else
          %{"type" => "text", "text" => b.text}
        end
      end)
      # §8.x: Anthropic rejects empty text blocks in history — omit them.
      |> Enum.reject(&empty_text_block?/1)

    {st, appended} = append_assistant(st, content)
    TurnGuard.checkpoint(st.messages)
    uses = Enum.filter(content, &(&1["type"] == "tool_use"))
    text = content |> Enum.filter(&(&1["type"] == "text")) |> Enum.map_join("", & &1["text"])
    malformed = Enum.any?(blocks, &(&1.type == "tool_use" and malformed_args?(&1.json)))
    truncated = stop_reason == "max_tokens"

    case recover(client, st, turn, uses != [], malformed, truncated, text, appended) do
      {:recover, st} ->
        stream_loop_anthropic(client, toolkit, key, sys, run_start, st, turn + 1, emit)

      {:proceed, st} ->
        tail = {uses, text, stop_reason}
        stream_anthropic_tail(client, toolkit, key, sys, run_start, st, turn, emit, tail)
    end
  end

  defp stream_anthropic_tail(client, toolkit, key, sys, run_start, st, turn, emit, tail) do
    {uses, text, stop_reason} = tail

    if stop_reason != "tool_use" or uses == [] do
      text = st.rec.carry <> text

      case round_end(client, st, turn, true, text) do
        {true, st} ->
          stream_loop_anthropic(
            client,
            toolkit,
            key,
            sys,
            run_start,
            reset_carry(st),
            turn + 1,
            emit
          )

        {false, st} ->
          case verify_gate(client, st, turn, text) do
            {:retry, st} ->
              stream_loop_anthropic(
                client,
                toolkit,
                key,
                sys,
                run_start,
                reset_carry(st),
                turn + 1,
                emit
              )

            {:finish, st, v} ->
              emit.(%{type: "usage", usage: st.usage})
              emit.(%{type: "done", result: end_verified(client, run_start, text, st, v)})
          end
      end
    else
      st = reset_carry(st)

      Enum.each(uses, fn u ->
        emit.(tool_event(client, %{type: "tool_call", id: u["id"]}, u["name"], u["input"]))
      end)

      guard = TurnGuard.current()

      settled =
        schedule_calls(client, toolkit, uses, fn u -> {u["name"], u["input"] || %{}} end, fn u ->
          r = run_tool(client, toolkit, u["name"], u["input"] || %{}, u["id"], turn)
          report_tool(client, guard, u["id"], u["name"], elem(r, 1))
          r
        end)

      outcome =
        uses
        |> Enum.zip(settled)
        |> Enum.reduce_while({:ok, st, []}, fn {u, {args, result}}, {:ok, st, results} ->
          {result, halted} =
            case pending_of(result) do
              nil ->
                {result, nil}

              req ->
                emit.(%{type: "pending", request: req})
                resolve_pending(client, toolkit, u["name"], args, req, u["id"], turn)
            end

          st = %{
            st
            | tool_calls: st.tool_calls ++ [call_record(client, u["name"], args, result, u["id"])]
          }

          results = results ++ [tool_result_block(u["id"], result)]

          if halted do
            {:halt,
             {:halted,
              %{st | messages: st.messages ++ [%{"role" => "user", "content" => results}]},
              halted}}
          else
            emit.(
              tool_event(
                client,
                %{
                  type: "tool_result",
                  id: u["id"],
                  output: result.output,
                  is_error: result.is_error,
                  metadata: result.metadata
                },
                u["name"],
                u["input"]
              )
              |> Map.delete(:args)
            )

            {:cont, {:ok, st, results}}
          end
        end)

      case outcome do
        {:halted, st, request} ->
          emit.(%{
            type: "done",
            result:
              pending_run(
                rc(client, st),
                run_start,
                request,
                st.messages,
                st.tool_calls,
                st.turns,
                st.usage
              )
          })

        {:ok, st, results} ->
          st = %{st | messages: st.messages ++ [%{"role" => "user", "content" => results}]}
          {_, st} = round_end(client, st, turn, false, "")
          stream_loop_anthropic(client, toolkit, key, sys, run_start, st, turn + 1, emit)
      end
    end
  end

  defp parse_anthropic_sse(body, usage, emit) do
    acc0 = %{blocks: %{}, order: [], stop_reason: "", usage: usage}

    acc =
      body
      |> sse_lines()
      |> Enum.reduce(acc0, fn line, acc ->
        if String.starts_with?(line, "data:") do
          apply_anthropic_chunk(
            acc,
            safe_parse(line |> String.slice(5..-1//1) |> String.trim()),
            emit
          )
        else
          acc
        end
      end)

    {Enum.map(acc.order, &acc.blocks[&1]), acc.stop_reason, acc.usage}
  end

  defp apply_anthropic_chunk(acc, nil, _emit), do: acc

  defp apply_anthropic_chunk(acc, %{"type" => "message_start"} = j, _emit),
    do: %{acc | usage: add_usage(acc.usage, get_in(j, ["message", "usage"]), "anthropic")}

  defp apply_anthropic_chunk(
         acc,
         %{"type" => "content_block_start", "index" => i, "content_block" => cb},
         _emit
       ) do
    block = %{type: cb["type"], id: cb["id"], name: cb["name"], text: "", json: ""}
    %{acc | blocks: Map.put(acc.blocks, i, block), order: acc.order ++ [i]}
  end

  defp apply_anthropic_chunk(
         acc,
         %{"type" => "content_block_delta", "index" => i, "delta" => delta},
         emit
       ) do
    block = acc.blocks[i]

    block =
      case delta["type"] do
        "text_delta" ->
          emit.(%{type: "text", delta: delta["text"]})
          %{block | text: block.text <> delta["text"]}

        "input_json_delta" ->
          %{block | json: block.json <> delta["partial_json"]}

        _ ->
          block
      end

    %{acc | blocks: Map.put(acc.blocks, i, block)}
  end

  defp apply_anthropic_chunk(acc, %{"type" => "message_delta"} = j, _emit) do
    stop = get_in(j, ["delta", "stop_reason"]) || acc.stop_reason
    %{acc | stop_reason: stop, usage: add_usage(acc.usage, j["usage"], "anthropic")}
  end

  defp apply_anthropic_chunk(acc, _j, _emit), do: acc

  # ---- helpers ----

  defp sse_lines(body) do
    body
    |> String.split("\n")
    |> Enum.map(&String.trim_trailing(&1, "\r"))
  end

  defp safe_parse(s) do
    case Jason.decode(s) do
      {:ok, v} -> v
      _ -> nil
    end
  end

  defp safe_json(s) when is_map(s), do: s

  defp safe_json(s) do
    case Jason.decode(if(s in [nil, ""], do: "{}", else: s)) do
      {:ok, v} when is_map(v) -> v
      _ -> %{}
    end
  end

  # ---- stop-reason recovery (SPEC §8, opt-in `:stop_recovery`) ----

  @stop_nudge "Your previous response contained no answer. Continue and give your answer."
  @stop_continue "Your previous response was cut off at the output token limit. Continue exactly where it stopped, without repeating anything."
  @stop_corrective "Your previous tool call could not be used: its arguments were not a valid JSON object. Call the tool again with arguments that are a single valid JSON object matching its input schema."

  @doc false
  def stop_recovery_messages,
    do: %{nudge: @stop_nudge, continue: @stop_continue, corrective: @stop_corrective}

  defp new_recovery, do: %{correct: 0, cont: 0, nudges: 0, carry: ""}

  defp reset_carry(st), do: %{st | rec: %{st.rec | carry: ""}}

  # `st.messages` ends with the assembled assistant message. Returns `{:recover, st}` with the
  # pinned user message appended (assistant dropped for corrective/nudge), or `{:proceed, st}`.
  # §8.x: an anthropic text block whose text is "" is never stored in history.
  defp empty_text_block?(%{"type" => "text"} = b), do: (b["text"] || "") == ""
  defp empty_text_block?(_), do: false

  # §8.x: an assistant reply with no remaining block is not appended at all.
  defp append_assistant(st, []), do: {st, false}

  defp append_assistant(st, content),
    do: {%{st | messages: st.messages ++ [%{"role" => "assistant", "content" => content}]}, true}

  defp recover(client, st, turn, has_calls, malformed, truncated, text, appended \\ true) do
    rec = st.rec

    decision =
      cond do
        not client.stop_recovery or turn >= client.max_turns - 1 ->
          nil

        has_calls and malformed and rec.correct < 1 ->
          {@stop_corrective, true, %{rec | correct: 1}}

        not has_calls and truncated and rec.cont < 3 ->
          {@stop_continue, false, %{rec | cont: rec.cont + 1, carry: rec.carry <> text}}

        not has_calls and not truncated and String.trim(text) == "" and rec.nudges < 1 ->
          {@stop_nudge, true, %{rec | nudges: 1}}

        true ->
          nil
      end

    case decision do
      nil ->
        {:proceed, st}

      {msg, drop, rec} ->
        messages = if drop and appended, do: Enum.drop(st.messages, -1), else: st.messages

        {:recover,
         %{st | rec: rec, messages: messages ++ [%{"role" => "user", "content" => msg}]}}
    end
  end

  # A raw arguments string is malformed when non-blank and not a JSON object.
  defp malformed_args?(nil), do: false
  defp malformed_args?(raw) when is_map(raw), do: false

  defp malformed_args?(raw) when is_binary(raw) do
    t = String.trim(raw)
    t != "" and not match?({:ok, %{}}, Jason.decode(t))
  end

  defp malformed_args?(_), do: true

  defp malformed_input?(nil), do: false
  defp malformed_input?(in_) when is_map(in_), do: false
  defp malformed_input?(_), do: true

  # A tool_use whose input is not an object runs with (and is recorded as) `{}`.
  defp normalize_use(%{"type" => "tool_use"} = b),
    do: Map.put(b, "input", if(is_map(b["input"]), do: b["input"], else: %{}))

  defp normalize_use(b), do: b

  defp last_text(messages) do
    messages
    |> Enum.reverse()
    |> Enum.find_value("", fn m ->
      if m["role"] == "assistant" and is_binary(m["content"]), do: m["content"], else: nil
    end)
  end

  defp store_get(%mod{} = store, id), do: mod.get(store, id)
  defp store_save(%mod{} = store, id, messages), do: mod.save(store, id, messages)
end

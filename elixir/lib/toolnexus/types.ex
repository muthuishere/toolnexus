defmodule Toolnexus.Request do
  @moduledoc """
  A §10 suspension request. JSON keys are byte-identical across ports:
  `{id, kind, prompt, url?, data?, expiresAt?}`.
  """
  @enforce_keys [:id, :kind, :prompt]
  defstruct [:id, :kind, :prompt, :url, :data, :expires_at]

  @type t :: %__MODULE__{
          id: String.t(),
          kind: String.t(),
          prompt: String.t(),
          url: String.t() | nil,
          data: map() | nil,
          expires_at: String.t() | nil
        }

  defimpl Jason.Encoder do
    def encode(%{id: id, kind: kind, prompt: prompt} = r, opts) do
      %{"id" => id, "kind" => kind, "prompt" => prompt}
      |> maybe_put("url", r.url)
      |> maybe_put("data", r.data)
      |> maybe_put("expiresAt", r.expires_at)
      |> Jason.Encode.map(opts)
    end

    defp maybe_put(m, _k, nil), do: m
    defp maybe_put(m, k, v), do: Map.put(m, k, v)
  end

  @doc "Decode from a JSON-shaped map (string keys, `expiresAt` spelling)."
  @spec from_map(map()) :: t()
  def from_map(m) do
    %__MODULE__{
      id: m["id"],
      kind: m["kind"],
      prompt: m["prompt"],
      url: m["url"],
      data: m["data"],
      expires_at: m["expiresAt"]
    }
  end
end

defmodule Toolnexus.Answer do
  @moduledoc "A §10 answer: `{id, ok, data?}` — keys byte-identical across ports."
  @enforce_keys [:id, :ok]
  defstruct [:id, :ok, :data, :reason]

  @type t :: %__MODULE__{
          id: String.t(),
          ok: boolean(),
          data: map() | nil,
          reason: String.t() | nil
        }

  defimpl Jason.Encoder do
    def encode(%{id: id, ok: ok} = a, opts) do
      %{"id" => id, "ok" => ok}
      |> maybe_put("data", a.data)
      |> maybe_put("reason", a.reason)
      |> Jason.Encode.map(opts)
    end

    defp maybe_put(m, _k, nil), do: m
    defp maybe_put(m, k, v), do: Map.put(m, k, v)
  end

  @doc "Decode from a JSON-shaped map (string keys)."
  @spec from_map(map()) :: t()
  def from_map(m) do
    %__MODULE__{id: m["id"], ok: m["ok"], data: m["data"], reason: m["reason"]}
  end

  @doc """
  The answer to a §10 `kind: "input"` suspension: the resolution IS the payload.

  Hand-building `%{id: id, ok: true, data: %{"output" => value}}` is the one place a
  host had to know an unwritten required key (ADR 0026); this constructor removes it.
  `output` must be a STRING — anything else raises rather than degrading to `""`.

      iex> Toolnexus.Answer.answer_output("req-1", "42").data
      %{"output" => "42"}
  """
  @spec answer_output(String.t(), String.t()) :: t()
  def answer_output(id, output) when is_binary(output),
    do: %__MODULE__{id: id, ok: true, data: %{"output" => output}}

  def answer_output(_id, output),
    do:
      raise(
        ArgumentError,
        "Answer.answer_output/2: output must be a string, got: #{inspect(output)}"
      )

  @doc """
  The answer to a §10 suspension the human REFUSED (addendum A9). `reason` is
  carried verbatim; `"declined"` is the spelling an MCP elicitation maps back to a
  `decline` action, anything else maps to `cancel`.

      iex> Toolnexus.Answer.answer_declined("req-1", "declined").ok
      false
  """
  @spec answer_declined(String.t(), String.t() | nil) :: t()
  def answer_declined(id, reason \\ "declined")

  def answer_declined(id, reason) when is_binary(reason) or is_nil(reason),
    do: %__MODULE__{id: id, ok: false, reason: reason}

  def answer_declined(_id, reason),
    do:
      raise(
        ArgumentError,
        "Answer.answer_declined/2: reason must be a string, got: #{inspect(reason)}"
      )

  @doc """
  Read a §10 answer's fields from an `%Answer{}` OR a plain map with ATOM or STRING
  keys. §10 fixes the key spelling across every port, so a host resuming out of a
  JSON column must not crash on `%{"ok" => true}` (ADR 0026 / D4).
  """
  @spec get(t() | map(), :id | :ok | :data | :reason) :: term()
  def get(%__MODULE__{} = a, key), do: Map.get(a, key)

  def get(m, key) when is_map(m), do: Map.get(m, key, Map.get(m, Atom.to_string(key)))

  def get(_, _), do: nil

  @doc "True when this answer resolves the request affirmatively (atom or string keys)."
  @spec ok?(t() | map() | term()) :: boolean()
  def ok?(a), do: get(a, :ok) == true

  @doc "Coerce an `%Answer{}` or a plain atom/string-keyed map into an `%Answer{}`."
  @spec coerce(t() | map()) :: t()
  def coerce(%__MODULE__{} = a), do: a

  def coerce(m) when is_map(m),
    do: %__MODULE__{
      id: get(m, :id),
      ok: get(m, :ok),
      data: get(m, :data),
      reason: get(m, :reason)
    }
end

defmodule Toolnexus.Tool do
  @moduledoc """
  The uniform tool: a named, described, JSON-Schema'd callable (SPEC §1).

  `execute` is `(args :: map, ctx :: Toolnexus.Context.t()) -> Toolnexus.ToolResult.t()`.
  `source` is one of `"mcp" | "skill" | "native" | "http" | "builtin" | "a2a" | "media" | "custom"`.

  `hints` (`Toolnexus.ToolHints`, SPEC §4C) say what the tool may do, for a host
  permission gate in `hooks.before_tool` (the event carries them as `:hints`).
  `nil` = unknown; treat as mutating. Builtins always carry hints; MCP tools carry
  them when the server sends annotations. Advisory, and never sent to the model.

  `concurrency_safe` (`fn args -> boolean end`, optional) decides per call whether the
  tool may run alongside other safe calls of one model response (SPEC §8 "Tool
  scheduling"); `nil` ⇒ safe only when `hints.read_only`.

  `output_schema` (SPEC §1) is the JSON Schema of `ToolResult.structured`; MCP serve
  advertises it as `outputSchema`. `annotations` (`Toolnexus.ToolAnnotations`, §7C.1)
  are sent verbatim by `Toolnexus.McpHandler`; `nil` ⇒ derived from `hints`, else omitted.
  """
  @enforce_keys [:name, :description, :input_schema, :source, :execute]
  defstruct [
    :name,
    :description,
    :input_schema,
    :source,
    :execute,
    :hints,
    :concurrency_safe,
    :output_schema,
    :annotations
  ]

  @type t :: %__MODULE__{
          name: String.t(),
          description: String.t(),
          input_schema: map(),
          source: String.t(),
          execute: (map(), Toolnexus.Context.t() -> Toolnexus.ToolResult.t()),
          hints: Toolnexus.ToolHints.t() | nil,
          concurrency_safe: (map() -> boolean()) | nil,
          output_schema: map() | nil,
          annotations: Toolnexus.ToolAnnotations.t() | nil
        }

  @doc "sanitize(x): replace every character outside [a-zA-Z0-9_-] with `_` (SPEC §0.2)."
  @spec sanitize(String.t()) :: String.t()
  def sanitize(name), do: String.replace(name, ~r/[^a-zA-Z0-9_-]/, "_")
end

defmodule Toolnexus.ToolAnnotations do
  @moduledoc """
  MCP tool annotations a served tool advertises (SPEC §7C.1). Every field is
  optional; `nil` fields are omitted on the wire.
  """
  defstruct [:title, :read_only_hint, :destructive_hint, :idempotent_hint, :open_world_hint]

  @type t :: %__MODULE__{
          title: String.t() | nil,
          read_only_hint: boolean() | nil,
          destructive_hint: boolean() | nil,
          idempotent_hint: boolean() | nil,
          open_world_hint: boolean() | nil
        }
end

defmodule Toolnexus.ToolHints do
  @moduledoc """
  Advisory tool behavior hints (SPEC §4C), named after MCP tool annotations:
  `read_only` (does not change its environment), `destructive` (may overwrite or
  delete; meaningful when not read-only), `open_world` (reaches outside the host).
  """
  defstruct read_only: false, destructive: false, open_world: false

  @type t :: %__MODULE__{read_only: boolean(), destructive: boolean(), open_world: boolean()}
end

defmodule Toolnexus.ToolResult do
  @moduledoc """
  Uniform tool result (SPEC §1). `metadata.pending` carrying a Request = suspension (§10).

  `parts` carries non-text output (SPEC §1B) — an image, a PDF, an audio clip. `output`
  stays required and remains what the transcript, compaction, token estimation and any
  text-only provider see; a result setting no `parts` is byte-identical to pre-0.17.

  `paths` is port-internal (SPEC §7G.12 D20): when set, a list aligned with `parts` giving
  each part's absolute local file path (or `nil`). It feeds `RunResult.files[].path` only and
  is never sent to a model, over A2A, or inside a part.

  `structured` is the machine-readable result (MCP `structuredContent`) and `meta` the
  protocol metadata (MCP `_meta`); both `nil` ⇒ the wire is unchanged.
  """
  defstruct output: "",
            is_error: false,
            parts: nil,
            metadata: nil,
            paths: nil,
            structured: nil,
            meta: nil

  @type t :: %__MODULE__{
          output: String.t(),
          is_error: boolean(),
          parts: [Toolnexus.ContentPart.t()] | nil,
          metadata: map() | nil,
          paths: [String.t() | nil] | nil,
          structured: term() | nil,
          meta: map() | nil
        }

  @doc "Convenience: an error result with the given text."
  @spec error(String.t()) :: t()
  def error(text), do: %__MODULE__{output: text, is_error: true}

  @doc "Convenience: a success result with the given text."
  @spec ok(String.t()) :: t()
  def ok(text), do: %__MODULE__{output: text, is_error: false}

  @doc "True when this result is a §10 suspension (metadata.pending is a Request)."
  @spec pending?(t()) :: boolean()
  def pending?(%__MODULE__{metadata: %{pending: %Toolnexus.Request{}}}), do: true
  def pending?(_), do: false
end

defmodule Toolnexus.Context do
  @moduledoc """
  Execution context passed to every tool (SPEC §1).

  `answer` is set only on the §10 re-execution after a `wait_for` resolved a suspension.

  `signal` is the cooperative cancellation token: a zero-arity predicate
  (aborted when it returns true — the caller owns the backing state) or a pid
  (aborted when the process is no longer alive). `nil` means never cancelled.
  """
  defstruct [:session_id, :message_id, :agent, :call_id, :extra, :answer, :timeout, :signal, :run]

  @type t :: %__MODULE__{
          session_id: String.t() | nil,
          message_id: String.t() | nil,
          agent: String.t() | nil,
          call_id: String.t() | nil,
          extra: map() | nil,
          answer: Toolnexus.Answer.t() | nil,
          timeout: non_neg_integer() | nil,
          signal: (-> boolean()) | pid() | nil,
          run: Toolnexus.RunInfo.t() | nil
        }
end

defmodule Toolnexus.RunInfo do
  @moduledoc """
  Identifies the run a hook, tool or harness call belongs to (SPEC 8D.1). The loop puts it on every
  hook event (`:run`) and on the tool's `Toolnexus.Context` (`ctx.run`).

    * `id` - unique per run in this VM
    * `conversation_id` - the `ask`/`stream` id, `nil` for `run`
    * `style` - the client's provider style, `"openai"` or `"anthropic"`
    * `host_hooks` - the host's own hooks on the client running this run, before any harness's were
      chained on (`nil` when none); a harness that runs tool calls on the model's behalf gates them
      with these
    * `pid` - the process running the run
  """
  defstruct [:id, :conversation_id, :style, :host_hooks, :pid]

  @type t :: %__MODULE__{
          id: String.t(),
          conversation_id: String.t() | nil,
          style: String.t(),
          host_hooks: map() | nil,
          pid: pid() | nil
        }
end

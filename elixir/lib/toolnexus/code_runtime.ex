defmodule Toolnexus.CodeRuntime.RuntimeUnavailableError do
  @moduledoc """
  Returned (or raised) at creation when an engine is not usable. `reason` is `"missing"`,
  `"too-old"`, `"broken"` or `"unknown"` (an unregistered runtime name).
  """
  defexception [:runtime, :reason, :version, :min, :detail, :message]

  @impl true
  def exception(opts) do
    e = struct(__MODULE__, opts)
    %{e | message: e.message || render(e)}
  end

  defp render(%{reason: "too-old"} = e),
    do: "coderuntime: runtime #{inspect(e.runtime)} version #{e.version} is below the minimum #{e.min}"

  defp render(%{reason: "missing"} = e),
    do: "coderuntime: runtime #{inspect(e.runtime)} not found on PATH: #{inspect(e.detail)}"

  defp render(%{reason: "unknown"} = e),
    do: "coderuntime: unknown runtime #{inspect(e.runtime)} (registered: #{e.detail})"

  defp render(e), do: "coderuntime: runtime #{inspect(e.runtime)} unusable: #{inspect(e.detail)}"
end

defmodule Toolnexus.CodeRuntime.SessionLostError do
  @moduledoc """
  The engine child died or was killed by the host watchdog; the session's scope is gone and
  the session must be reopened. `timeout` is true when the watchdog killed an unresponsive child.
  """
  defexception [:session, :reason, timeout: false, message: nil]

  @impl true
  def exception(opts) do
    e = struct(__MODULE__, opts)
    %{e | message: "coderuntime: session #{e.session} lost: #{e.reason}"}
  end
end

defmodule Toolnexus.CodeRuntime.RunResult do
  @moduledoc """
  The outcome of a run or a poll. `status` is one of `"running"`, `"done"`, `"error"`,
  `"cancelled"`, `"timeout"`, `"limit"` or `"check"` (pre-flight diagnostics, nothing ran).
  """
  defstruct status: nil,
            done: false,
            detached: false,
            handle: nil,
            value: nil,
            error: nil,
            events: [],
            diagnostics: [],
            limit: nil

  @type t :: %__MODULE__{}
end

defmodule Toolnexus.CodeRuntime do
  @moduledoc """
  Runs model-written JavaScript in a long-lived child (node or bun) over runtime protocol v1
  (SPEC 8D). A runtime opens sessions (`Toolnexus.CodeRuntime.Session`) over a set of
  operations; scripts reach them as `ops.<name>(args)`. Sessions keep top-level declarations
  between runs, support detached runs collected with poll, per-run cancellation (a caller that
  dies cancels its run, never the session) and a host-side watchdog (a synchronous infinite
  loop cannot be interrupted inside the engine, so the host kills the child and reports the
  session lost). node and bun are NOT sandboxes: a script has the engine's full authority.

  `new/2` resolves the engine and its version immediately and fails with a typed
  `Toolnexus.CodeRuntime.RuntimeUnavailableError` naming the cause when it is missing or too
  old. Names: `"node"`, `"bun"`, `"auto"` (node, then bun; also `nil` and `""`).

  An operation is a map `%{name:, description:, schema:, waiting:, handler:}`; `handler.(call, args)`
  runs in its own process and returns `{:ok, value}`, `{:error, message}` or a bare value. `call` is
  `%{id:, run:, session:, name:, meta:, raw:}`. `waiting: true` marks an operation that blocks on a
  human or other slow party: while a call to it is outstanding the run's time limit is paused.

  ## Config (keyword)

    * `:state_dir` — driver copy + process ledger (default: `Toolnexus.CodeRuntime.Ledger.state_dir/0`)
    * `:default_timeout_ms` (120_000), `:watchdog_grace_ms` (3_000), `:reply_timeout_ms` (10_000),
      `:heartbeat_ms` (30_000)
    * `:command` — engine binary (name or path) for a node/bun runtime; version checks still apply
    * `:look_path` — `(name -> {:ok, path} | :error)` and `:exec` — `(path, args -> {:ok, out} | {:error, term})`,
      injectable for tests
    * `:driver_path` — run this driver file instead of the embedded one (tests)
  """

  alias Toolnexus.CodeRuntime.{Ledger, RuntimeUnavailableError, Session}

  @protocol_version 1
  @min_versions %{"node" => "18.0.0", "bun" => "1.3.14"}

  defstruct [:name, :version, :path, :cfg, :reg]

  @type t :: %__MODULE__{}

  @doc "The protocol version this module speaks."
  def protocol_version, do: @protocol_version

  @doc """
  The oldest engines the driver is supported on. node: the driver header needs >= 18. bun: 1.3.14
  is the oldest run (42/42 conformance cases); a lower floor needs a test first.
  """
  @spec min_versions() :: %{String.t() => String.t()}
  def min_versions, do: @min_versions

  @doc "Registered runtime names."
  def names, do: ["auto", "bun", "node"]

  @doc """
  Resolve the runtime named `name` (`"node"`, `"bun"`, `"auto"`). Returns `{:ok, runtime}` or
  `{:error, %RuntimeUnavailableError{}}`. A quiet sweep of dead hosts' children is NOT run here
  (the adapter does it).
  """
  @spec new(String.t() | nil, keyword()) :: {:ok, t()} | {:error, Exception.t()}
  def new(name \\ "auto", cfg \\ [])
  def new(nil, cfg), do: new("auto", cfg)
  def new("", cfg), do: new("auto", cfg)

  def new(name, cfg) when name in ["node", "bun"] do
    cfg = defaults(cfg)

    with {:ok, e} <- resolve_engine(name, cfg) do
      {:ok, build(e, cfg)}
    end
  end

  def new("auto", cfg) do
    cfg = defaults(cfg)

    {found, errs} =
      Enum.reduce_while(["node", "bun"], {nil, []}, fn n, {_, errs} ->
        case resolve_engine(n, cfg) do
          {:ok, e} -> {:halt, {e, errs}}
          {:error, err} -> {:cont, {nil, errs ++ [Exception.message(err)]}}
        end
      end)

    case found do
      nil ->
        {:error,
         RuntimeUnavailableError.exception(
           runtime: "auto",
           reason: "missing",
           detail: "no usable engine: " <> Enum.join(errs, "; ")
         )}

      e ->
        {:ok, build(e, cfg)}
    end
  end

  def new(name, _cfg) do
    {:error, RuntimeUnavailableError.exception(runtime: name, reason: "unknown", detail: Enum.join(names(), ", "))}
  end

  @doc "Like `new/2`, raising on error."
  def new!(name \\ "auto", cfg \\ []) do
    case new(name, cfg) do
      {:ok, rt} -> rt
      {:error, e} -> raise e
    end
  end

  defp build(e, cfg) do
    {:ok, reg} = Agent.start_link(fn -> MapSet.new() end)
    %__MODULE__{name: e.name, version: e.version, path: e.path, cfg: cfg, reg: reg}
  end

  defp defaults(cfg) do
    cfg = Map.new(cfg)

    %{
      state_dir: Map.get(cfg, :state_dir),
      default_timeout_ms: Map.get(cfg, :default_timeout_ms) || 120_000,
      watchdog_grace_ms: Map.get(cfg, :watchdog_grace_ms) || 3_000,
      reply_timeout_ms: Map.get(cfg, :reply_timeout_ms) || 10_000,
      heartbeat_ms: Map.get(cfg, :heartbeat_ms) || 30_000,
      command: Map.get(cfg, :command),
      look_path: Map.get(cfg, :look_path) || (&look_path/1),
      exec: Map.get(cfg, :exec) || (&exec/2),
      driver_path: Map.get(cfg, :driver_path)
    }
  end

  defp look_path(bin) do
    found =
      if String.contains?(bin, "/") do
        if File.regular?(bin), do: Path.expand(bin)
      else
        System.find_executable(bin)
      end

    if found, do: {:ok, found}, else: :error
  end

  defp exec(path, args) do
    task =
      Task.async(fn ->
        try do
          System.cmd(path, args, stderr_to_stdout: true)
        rescue
          e -> {Exception.message(e), 126}
        end
      end)

    case Task.yield(task, 10_000) || Task.shutdown(task, :brutal_kill) do
      {:ok, {out, 0}} -> {:ok, out}
      {:ok, {out, n}} -> {:error, "exit status #{n}: #{out}"}
      {:exit, r} -> {:error, r}
      nil -> {:error, :timeout}
    end
  rescue
    e -> {:error, Exception.message(e)}
  end

  defp resolve_engine(name, cfg) do
    bin = cfg.command || name

    case cfg.look_path.(bin) do
      {:ok, path} -> check_version(name, bin, path, cfg)
      _ -> {:error, RuntimeUnavailableError.exception(runtime: name, reason: "missing", detail: :not_found)}
    end
  end

  defp check_version(name, bin, path, cfg) do
    case cfg.exec.(path, ["--version"]) do
      {:ok, out} ->
        text = String.trim(out)

        case parse_version(text) do
          nil ->
            {:error,
             RuntimeUnavailableError.exception(
               runtime: name,
               reason: "broken",
               detail: "#{bin} --version printed #{inspect(text)}"
             )}

          v ->
            min = Map.fetch!(@min_versions, name)

            if v < parse_version(min) do
              {:error,
               RuntimeUnavailableError.exception(runtime: name, reason: "too-old", version: fmt(v), min: min)}
            else
              {:ok, %{name: name, path: path, version: fmt(v)}}
            end
        end

      {:error, e} ->
        {:error,
         RuntimeUnavailableError.exception(runtime: name, reason: "broken", detail: "#{bin} --version: #{inspect(e)}")}
    end
  end

  @doc false
  # major.minor.patch from "v26.7.0", "1.4.3" or "bun 1.4.3 (x)"; nil when none.
  def parse_version(s) do
    case Regex.run(~r/(\d+)\.(\d+)(?:\.(\d+))?/, s) do
      nil -> nil
      [_, a, b] -> {String.to_integer(a), String.to_integer(b), 0}
      [_, a, b, c] -> {String.to_integer(a), String.to_integer(b), String.to_integer(c)}
    end
  end

  defp fmt({a, b, c}), do: "#{a}.#{b}.#{c}"

  @doc """
  Open a session over `ops`: spawns one engine child, completes the protocol handshake
  (version, create, session.open) and records the child in the process ledger before any
  script runs. Returns `{:ok, session}` (a pid) or `{:error, reason}`.

  Options: `:id` (session id, the ledger key; default generated), `:limits` (`%{"max_calls" => n,
  "max_events" => n}`), `:on_log` (`(run, text -> any)`), `:owner` (a pid: when it dies the
  session closes and the child is killed; default none), `:raw` (skip the handshake, for the
  conformance replay).
  """
  @spec open(t(), [map()], keyword()) :: {:ok, pid()} | {:error, term()}
  def open(%__MODULE__{} = rt, ops \\ [], opts \\ []) do
    case Session.start(rt, ops, opts) do
      {:ok, pid} ->
        Agent.update(rt.reg, &MapSet.put(&1, pid))
        {:ok, pid}

      err ->
        err
    end
  end

  @doc "Close every session this runtime opened and release it. Idempotent."
  @spec close(t()) :: :ok
  def close(%__MODULE__{reg: reg}) do
    if Process.alive?(reg) do
      reg |> Agent.get(& &1) |> Enum.each(&Session.close/1)
      Agent.stop(reg)
    end

    :ok
  catch
    :exit, _ -> :ok
  end

  @doc "Format a diagnostic as `line:col message (did you mean X?)`."
  def diagnostic_to_string(%{line: l, col: c, message: m} = d) do
    s = "#{l}:#{c} #{m}"
    if d[:hint] in [nil, ""], do: s, else: s <> " (did you mean #{d.hint}?)"
  end

  @doc "The state directory (see `Toolnexus.CodeRuntime.Ledger.state_dir/0`)."
  defdelegate state_dir(), to: Ledger
  @doc "`Toolnexus.CodeRuntime.Ledger.list_procs/1`."
  defdelegate list_procs(state_dir \\ nil), to: Ledger
  @doc "`Toolnexus.CodeRuntime.Ledger.reap_stale/1`."
  defdelegate reap_stale(opts \\ []), to: Ledger
  @doc "The Hex sha256 of the embedded driver."
  defdelegate driver_sha256(), to: Toolnexus.CodeRuntime.Driver, as: :sha256
end

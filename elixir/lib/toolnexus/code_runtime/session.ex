defmodule Toolnexus.CodeRuntime.Session do
  @moduledoc """
  One persistent script scope backed by one engine child (SPEC 8D runtime protocol v1).

  A session is an unlinked, long-lived GenServer that owns the engine's port. It never blocks:
  callers wait on `GenServer.call/3` replies, operation handlers run in their own processes and
  the run watchdog is driven by timers.

  Cancellation is process death: a caller that dies while its `run/3` is outstanding cancels that
  run (not the session), exactly as a cancelled turn does. A run's operation handlers are killed
  when the run ends, is cancelled, or the session closes or is lost.
  """

  use GenServer

  alias Toolnexus.CodeRuntime.{Driver, Ledger, RunResult, SessionLostError}

  @tick_ms 25

  # ---- public API ----------------------------------------------------------

  @doc false
  def start(rt, ops, opts), do: GenServer.start(__MODULE__, {rt, ops, opts})

  @doc """
  Execute `src`. Options: `:input`, `:timeout_ms` (0/nil = the runtime default; the clock pauses
  while a waiting operation call is outstanding), `:detach` + `:detach_after_ms` (return a handle
  when still running after that long; collect with `poll/3`), `:limits`
  (`%{"max_calls" => n, "max_events" => n}`), `:meta` (handed to operation handlers as `call.meta`).
  Returns `{:ok, %RunResult{}}` or `{:error, %SessionLostError{}}`.
  """
  @spec run(pid(), String.t(), keyword()) :: {:ok, RunResult.t()} | {:error, term()}
  def run(session, src, opts \\ []), do: call(session, {:run, src, opts})

  @doc "Syntax errors and unknown operation names as diagnostics; runs nothing."
  def check(session, src) do
    with {:ok, res} <- must_ok(session, "check", %{"src" => src}) do
      {:ok, diags(res["diagnostics"])}
    end
  end

  @doc "Events since the last poll and, when done, the outcome of a detached run; waits up to `wait_ms`."
  @spec poll(pid(), String.t(), non_neg_integer()) :: {:ok, RunResult.t()} | {:error, term()}
  def poll(session, handle, wait_ms \\ 0), do: call(session, {:poll, handle, wait_ms})

  @doc "Stop a run by handle; the session keeps its scope. Returns `{:ok, cancelled?}`."
  def cancel(session, handle) do
    with {:ok, res} <- must_ok(session, "cancel", %{"run" => handle}) do
      call(session, {:kill_handlers, handle})
      {:ok, res["cancelled"] == true}
    end
  end

  @doc "The persisted top-level bindings, sorted by name."
  def vars(session) do
    with {:ok, res} <- must_ok(session, "session.vars", %{"session" => id(session)}) do
      {:ok, (res["vars"] || []) |> Enum.sort_by(& &1["name"])}
    end
  end

  @doc "Clear the session scope (running runs are cancelled)."
  def reset(session) do
    with {:ok, _} <- must_ok(session, "session.reset", %{"session" => id(session)}), do: :ok
  end

  @doc "Replace the operation set; the scope is kept."
  def set_operations(session, ops) do
    case call(session, {:set_ops, ops}) do
      {:ok, %{"ok" => true}} -> :ok
      {:ok, m} -> {:error, "coderuntime: create: #{inspect(m["error"])}"}
      other -> other
    end
  end

  @doc "The session id (the ledger key)."
  def id(session), do: GenServer.call(session, :id)

  @doc "The OS pid of the engine child."
  def os_pid(session), do: GenServer.call(session, :os_pid)

  @doc "End the session and its child. Idempotent."
  def close(session) do
    GenServer.call(session, :close, 15_000)
  catch
    :exit, _ -> :ok
  end

  @doc """
  Send one raw protocol request and return `{:ok, reply_map}`, or `{:error, :no_reply}` after
  `timeout_ms` WITHOUT losing the session (the conformance replay drives the protocol this way).
  """
  def raw_request(session, method, params, timeout_ms \\ 4000),
    do: call(session, {:raw_req, method, params, timeout_ms})

  @doc "Close the child's stdin without closing the session (conformance: the driver must exit)."
  def close_stdin(session), do: call(session, :close_stdin)

  defp call(session, msg) do
    GenServer.call(session, msg, :infinity)
  catch
    :exit, _ -> {:error, :closed}
  end

  defp must_ok(session, method, params) do
    case call(session, {:req, method, params, nil}) do
      {:ok, %{"ok" => true} = m} -> {:ok, m["result"] || %{}}
      {:ok, m} -> {:error, "coderuntime: #{method}: #{inspect(m["error"])}"}
      other -> other
    end
  end

  # ---- init / handshake ----------------------------------------------------

  @impl true
  def init({rt, ops, opts}) do
    cfg = rt.cfg
    n = :erlang.unique_integer([:positive])
    id = Keyword.get(opts, :id) || "s#{Ledger.host_pid()}-#{System.system_time(:millisecond)}-#{n}"

    with {:ok, driver} <- driver_path(cfg),
         {:ok, port} <- open_port(rt, driver, id) do
      {:os_pid, os_pid} = Port.info(port, :os_pid)
      started = DateTime.utc_now() |> DateTime.truncate(:second)

      st = %{
        rt: rt,
        cfg: cfg,
        id: id,
        port: port,
        os_pid: os_pid,
        buf: "",
        ops: Map.new(ops, &{&1.name, &1}),
        limits: Keyword.get(opts, :limits),
        on_log: Keyword.get(opts, :on_log),
        raw: Keyword.get(opts, :raw, false),
        next_id: 0,
        waits: %{},
        next_run: 0,
        runs: %{},
        lost: nil,
        closed: false,
        ticking: false,
        entry: nil,
        owner_mon: nil
      }

      with {:ok, st} <- handshake(st),
           {:ok, st} <- register(st, started) do
        owner = Keyword.get(opts, :owner)
        st = if owner, do: %{st | owner_mon: Process.monitor(owner)}, else: st
        Process.send_after(self(), :heartbeat, cfg.heartbeat_ms)
        {:ok, st}
      else
        {:error, reason} ->
          kill_os(os_pid, port)
          {:stop, reason}
      end
    else
      {:error, reason} -> {:stop, reason}
    end
  end

  defp driver_path(%{driver_path: p}) when is_binary(p), do: {:ok, p}

  defp driver_path(cfg) do
    case Driver.ensure(cfg.state_dir) do
      {:ok, p} -> {:ok, p}
      {:error, e} -> {:error, "coderuntime: writing driver: #{inspect(e)}"}
    end
  end

  defp open_port(rt, driver, id) do
    {:ok,
     Port.open({:spawn_executable, rt.path}, [
       :binary,
       :exit_status,
       :hide,
       args: [driver, "--toolnexus-proc=" <> id],
       env: [{~c"TOOLNEXUS_PROC", String.to_charlist(id)}]
     ])}
  rescue
    e -> {:error, "coderuntime: starting #{rt.name}: #{Exception.message(e)}"}
  end

  defp ops_wire(ops) do
    ops
    |> Enum.sort_by(& &1.name)
    |> Enum.map(fn o ->
      %{"name" => o.name}
      |> put_if("description", Map.get(o, :description))
      |> put_if("schema", Map.get(o, :schema))
      |> put_if("waiting", if(Map.get(o, :waiting), do: true))
    end)
  end

  defp put_if(m, _k, v) when v in [nil, ""], do: m
  defp put_if(m, k, v), do: Map.put(m, k, v)

  defp handshake(%{raw: true} = st), do: {:ok, st}

  defp handshake(st) do
    with {:ok, ver, st} <- sync(st, "version", nil),
         :ok <- check_protocol(ver),
         p = %{"operations" => ops_wire(Map.values(st.ops))} |> put_if("limits", st.limits),
         {:ok, %{"ok" => true}, st} <- sync(st, "create", p),
         {:ok, %{"ok" => true}, st} <- sync(st, "session.open", %{"session" => st.id}) do
      {:ok, st}
    else
      {:ok, %{"error" => e}, _} -> {:error, "coderuntime: handshake: #{inspect(e)}"}
      {:error, _} = err -> err
      other -> {:error, "coderuntime: handshake failed: #{inspect(other)}"}
    end
  end

  defp check_protocol(%{"result" => %{"protocol" => 1}}), do: :ok

  defp check_protocol(m),
    do: {:error, "coderuntime: engine driver speaks protocol #{inspect(m["result"])}, host speaks 1"}

  # A blocking request/reply used only while the session is being opened.
  defp sync(st, method, params) do
    id = st.next_id + 1
    st = %{st | next_id: id}
    msg = %{"id" => id, "method" => method} |> put_if("params", params)
    Port.command(st.port, [Jason.encode_to_iodata!(msg), ?\n])
    sync_wait(st, id, System.monotonic_time(:millisecond) + 15_000)
  rescue
    e -> {:error, "coderuntime: writing to engine: #{Exception.message(e)}"}
  end

  defp sync_wait(st, id, deadline) do
    left = max(deadline - System.monotonic_time(:millisecond), 0)
    port = st.port

    receive do
      {^port, {:data, d}} ->
        {lines, rest} = split_lines(st.buf <> d)
        st = %{st | buf: rest}

        case Enum.find(lines, &match?(%{"id" => ^id}, &1)) do
          nil -> sync_wait(st, id, deadline)
          m -> {:ok, m, st}
        end

      {^port, {:exit_status, n}} ->
        {:error, "coderuntime: engine exited during handshake (status #{n})"}
    after
      left -> {:error, "coderuntime: no reply from the engine during handshake"}
    end
  end

  defp register(st, started) do
    ps =
      case Ledger.proc_start_time(st.os_pid) do
        {:ok, s} -> s
        _ -> ""
      end

    iso = DateTime.to_iso8601(started)

    entry = %{
      "pid" => st.os_pid,
      "startedAt" => iso,
      "procStart" => ps,
      "hostPid" => Ledger.host_pid(),
      "hostStartedAt" => Ledger.host_started_at(),
      "runtime" => st.rt.name,
      "runtimeVersion" => st.rt.version,
      "sessionId" => st.id,
      "lastSeenAt" => iso
    }

    case Ledger.write_entry(st.cfg.state_dir, entry) do
      :ok -> {:ok, %{st | entry: entry}}
      {:error, e} -> {:error, "coderuntime: writing ledger entry: #{inspect(e)}"}
    end
  end

  # ---- calls ---------------------------------------------------------------

  @impl true
  def handle_call(:id, _from, st), do: {:reply, st.id, st}
  def handle_call(:os_pid, _from, st), do: {:reply, st.os_pid, st}

  def handle_call(_msg, _from, %{closed: true} = st), do: {:reply, {:error, :closed}, st}

  def handle_call({:kill_handlers, rid}, _from, st) do
    case st.runs[rid] do
      nil -> {:reply, :ok, st}
      rec -> {:reply, :ok, put_in(st.runs[rid], kill_handlers(rec))}
    end
  end

  def handle_call(:close, _from, st) do
    {:stop, :normal, :ok, do_close(st)}
  end

  def handle_call(_msg, _from, %{lost: %SessionLostError{} = e} = st), do: {:reply, {:error, e}, st}

  def handle_call(:close_stdin, _from, st) do
    # No half-close on an Erlang port: closing it ends both pipes, which is what the driver waits on.
    try do
      Port.close(st.port)
    rescue
      _ -> :ok
    end

    {:reply, :ok, st}
  end

  def handle_call({:req, method, params, timeout}, from, st) do
    send_wait(st, method, params, {:call, from}, timeout || st.cfg.reply_timeout_ms, :lose)
  end

  def handle_call({:raw_req, method, params, timeout}, from, st) do
    send_wait(st, method, params, {:raw, from}, timeout, :soft)
  end

  def handle_call({:set_ops, ops}, from, st) do
    st = %{st | ops: Map.new(ops, &{&1.name, &1})}
    p = %{"operations" => ops_wire(ops)} |> put_if("limits", st.limits)
    send_wait(st, "create", p, {:call, from}, st.cfg.reply_timeout_ms, :lose)
  end

  def handle_call({:poll, handle, wait_ms}, from, st) do
    p = %{"handle" => handle} |> then(&if(wait_ms > 0, do: Map.put(&1, "wait_ms", wait_ms), else: &1))
    send_wait(st, "poll", p, {:poll, from, handle}, wait_ms + st.cfg.reply_timeout_ms, :lose)
  end

  def handle_call({:run, src, opts}, {caller, _} = from, st) do
    rid = Integer.to_string(st.next_run + 1)
    limit = pos(opts[:timeout_ms]) || st.cfg.default_timeout_ms

    params =
      %{"session" => st.id, "run" => rid, "src" => src, "timeout_ms" => limit}
      |> put_if("input", opts[:input])
      |> put_if("limits", if(opts[:limits] not in [nil, %{}], do: opts[:limits]))
      |> then(fn p ->
        if opts[:detach], do: Map.put(p, "detach_ms", opts[:detach_after_ms] || 0), else: p
      end)

    rec = %{
      id: rid,
      limit: limit,
      elapsed: 0,
      last: now(),
      waiting: 0,
      detached: false,
      handlers: MapSet.new(),
      from: from,
      mon: Process.monitor(caller),
      meta: opts[:meta],
      probing: false,
      watch: true
    }

    st = %{st | next_run: st.next_run + 1, runs: Map.put(st.runs, rid, rec)}

    case send_wait(st, "run", params, {:run, rid}, nil, :none) do
      {:noreply, st} -> {:noreply, ensure_tick(st)}
      {:reply, _, st} = r -> {:reply, elem(r, 1), drop_run(st, rid)}
    end
  end

  defp pos(n) when is_integer(n) and n > 0, do: n
  defp pos(_), do: nil
  defp now, do: System.monotonic_time(:millisecond)

  # Send a request and park the waiter. timer: :lose (no reply => session lost),
  # :soft (no reply => {:error, :no_reply}) or :none.
  defp send_wait(st, method, params, waiter, timeout, timer) do
    id = st.next_id + 1
    msg = %{"id" => id, "method" => method} |> put_if("params", params)

    case write(st, msg) do
      :ok ->
        tref =
          case timer do
            :none -> nil
            kind -> Process.send_after(self(), {:req_timeout, id, kind, method, timeout}, timeout)
          end

        {:noreply, %{st | next_id: id, waits: Map.put(st.waits, id, {waiter, tref})}}

      {:error, e} ->
        {:reply, {:error, e}, st}
    end
  end

  defp write(st, msg) do
    Port.command(st.port, [Jason.encode_to_iodata!(msg), ?\n])
    :ok
  rescue
    e -> {:error, "coderuntime: writing to engine: #{Exception.message(e)}"}
  end

  # ---- port traffic --------------------------------------------------------

  @impl true
  def handle_info({port, {:data, d}}, %{port: port} = st) do
    {lines, rest} = split_lines(st.buf <> d)
    {:noreply, Enum.reduce(lines, %{st | buf: rest}, &dispatch/2)}
  end

  def handle_info({port, {:exit_status, _n}}, %{port: port} = st) do
    if st.closed or st.lost do
      {:noreply, st}
    else
      {:noreply, lose(st, "engine process exited", false)}
    end
  end

  def handle_info({:req_timeout, id, kind, method, ms}, st) do
    case Map.pop(st.waits, id) do
      {nil, _} ->
        {:noreply, st}

      {{waiter, _}, waits} ->
        st = %{st | waits: waits}

        case kind do
          :soft ->
            fail_waiter(waiter, {:error, :no_reply})
            {:noreply, st}

          :lose ->
            fail_waiter(waiter, {:error, :no_reply})
            {:noreply, lose(st, "no reply to #{inspect(method)} within #{ms}ms (engine wedged)", true)}
        end
    end
  end

  def handle_info({:call_done, pid, rid, cid, waiting, result}, st) do
    st =
      case st.runs[rid] do
        nil ->
          st

        rec ->
          rec = %{rec | handlers: MapSet.delete(rec.handlers, pid)}
          rec = if waiting, do: %{rec | waiting: max(rec.waiting - 1, 0)}, else: rec
          put_in(st.runs[rid], rec)
      end

    {:noreply, send_call_result(st, cid, result)}
  end

  def handle_info({:DOWN, mon, :process, _, _}, %{owner_mon: mon} = st) do
    {:stop, :normal, do_close(st)}
  end

  def handle_info({:DOWN, mon, :process, _, _}, st) do
    # a caller died while its run was outstanding: cancel that run (never the session)
    case Enum.find(st.runs, fn {_, r} -> r.mon == mon and r.from != nil end) do
      nil ->
        {:noreply, st}

      {rid, rec} ->
        rec = %{rec | from: nil}
        st = put_in(st.runs[rid], rec)
        {:noreply, cancel_orphan(st, rid)}
    end
  end

  def handle_info({:cancel_deadline, rid}, st) do
    case st.runs[rid] do
      nil -> {:noreply, st}
      _ -> {:noreply, lose(st, "no reply to \"run\" within 3000ms after cancel (engine wedged)", true)}
    end
  end

  def handle_info(:tick, st) do
    st = %{st | ticking: false}
    st = if st.lost || st.closed || st.raw, do: st, else: Enum.reduce(Map.keys(st.runs), st, &watch/2)
    {:noreply, ensure_tick(st)}
  end

  def handle_info(:heartbeat, st) do
    cond do
      st.closed or st.lost ->
        {:noreply, st}

      true ->
        entry = Map.put(st.entry, "lastSeenAt", DateTime.utc_now() |> DateTime.truncate(:second) |> DateTime.to_iso8601())

        case Ledger.write_entry_if_present(st.cfg.state_dir, entry) do
          :ok ->
            Process.send_after(self(), :heartbeat, st.cfg.heartbeat_ms)
            {:noreply, %{st | entry: entry}}

          _ ->
            {:noreply, st}
        end
    end
  end

  def handle_info(_other, st), do: {:noreply, st}

  @impl true
  def terminate(_reason, st) do
    unless st.closed, do: do_close(st)
    :ok
  end

  defp split_lines(data) do
    parts = String.split(data, "\n")
    {rest, lines} = List.pop_at(parts, -1)

    decoded =
      lines
      |> Enum.reject(&(&1 == ""))
      |> Enum.flat_map(fn l ->
        case Jason.decode(l) do
          {:ok, %{} = m} -> [m]
          _ -> []
        end
      end)

    {decoded, rest}
  end

  # ---- dispatch ------------------------------------------------------------

  defp dispatch(%{"call" => c}, st) when is_map(c), do: on_call(c, st)

  defp dispatch(%{"log" => txt} = m, st) when is_binary(txt) do
    if is_function(st.on_log, 2) do
      try do
        st.on_log.(m["run"], txt)
      rescue
        _ -> :ok
      end
    end

    st
  end

  defp dispatch(%{"id" => id} = m, st) do
    case Map.pop(st.waits, id) do
      {nil, _} ->
        st

      {{waiter, tref}, waits} ->
        if tref, do: Process.cancel_timer(tref)
        complete(waiter, m, %{st | waits: waits})
    end
  end

  defp dispatch(_, st), do: st

  defp complete({:call, from}, m, st), do: reply(from, {:ok, m}, st)
  defp complete({:raw, from}, m, st), do: reply(from, {:ok, m}, st)
  defp complete(:ignore, _m, st), do: st

  defp complete({:poll, from, handle}, m, st) do
    if m["ok"] == true do
      v = m["result"] || %{}

      r = %RunResult{
        handle: handle,
        status: v["status"],
        done: v["done"] == true,
        error: v["error"],
        value: v["value"],
        events: str_list(v["events"])
      }

      st = if r.done, do: drop_run(st, handle), else: st
      reply(from, {:ok, r}, st)
    else
      reply(from, {:error, "coderuntime: poll #{handle}: #{inspect(m["error"])}"}, st)
    end
  end

  defp complete({:probe, rid}, m, st) do
    case st.runs[rid] do
      nil ->
        st

      rec ->
        res = m["result"]

        rec =
          cond do
            is_map(res) and res["done"] == true -> %{rec | watch: false}
            is_map(res) -> %{rec | elapsed: rec.limit, probing: false, last: now()}
            m["ok"] != true -> %{rec | watch: false}
            true -> %{rec | elapsed: rec.limit, probing: false, last: now()}
          end

        put_in(st.runs[rid], rec)
    end
  end

  defp complete({:run, rid}, m, st) do
    case st.runs[rid] do
      nil ->
        st

      rec ->
        res = parse_run(m)
        res = %{res | handle: rid}

        if res.detached do
          if rec.mon, do: Process.demonitor(rec.mon, [:flush])
          if rec.from, do: GenServer.reply(rec.from, {:ok, res})
          put_in(st.runs[rid], %{rec | detached: true, mon: nil, from: nil})
        else
          if rec.from, do: GenServer.reply(rec.from, {:ok, res})
          drop_run(st, rid)
        end
    end
  end

  defp reply(from, msg, st) do
    GenServer.reply(from, msg)
    st
  end

  defp fail_waiter({:call, from}, e), do: GenServer.reply(from, e)
  defp fail_waiter({:raw, from}, e), do: GenServer.reply(from, e)
  defp fail_waiter({:poll, from, _}, e), do: GenServer.reply(from, e)
  defp fail_waiter(_, _), do: :ok

  defp str_list(l) when is_list(l), do: Enum.filter(l, &is_binary/1)
  defp str_list(_), do: []

  @doc false
  def parse_run(%{"detached" => true}), do: %RunResult{detached: true, status: "running"}

  def parse_run(m) do
    r = %RunResult{
      status: m["status"],
      error: m["error"],
      limit: m["limit"],
      events: str_list(m["events"])
    }

    r = if is_list(m["diagnostics"]), do: %{r | status: "check", diagnostics: diags(m["diagnostics"])}, else: r

    cond do
      m["ok"] == true -> %{r | status: "done", done: true, value: m["result"]}
      true -> %{r | status: r.status || "error", done: true}
    end
  end

  defp diags(ds) when is_list(ds) do
    Enum.map(ds, fn d ->
      %{line: d["line"], col: d["col"], message: d["message"], hint: d["hint"], kind: d["kind"]}
    end)
  end

  defp diags(_), do: []

  # ---- operation calls -----------------------------------------------------

  defp on_call(c, st) do
    cid = c["id"]
    rid = c["run"]
    name = c["name"]
    args = if is_map(c["args"]), do: c["args"], else: %{}
    rec = st.runs[rid]
    op = st.ops[name]
    waiting = c["waiting"] == true or (op != nil and Map.get(op, :waiting) == true)

    cond do
      op == nil or not is_function(Map.get(op, :handler), 2) or (rec == nil and not st.raw) ->
        send_call_result(
          st,
          cid,
          {:error, "operation #{inspect(name)} unavailable (run #{inspect(rid)} finished or unknown)"}
        )

      true ->
        info = %{id: cid, run: rid, session: st.id, name: name, meta: rec && rec.meta, raw: c}
        server = self()

        pid =
          spawn(fn ->
            send(server, {:call_done, self(), rid, cid, waiting, invoke(op, info, args)})
          end)

        if rec do
          rec = %{rec | handlers: MapSet.put(rec.handlers, pid), waiting: rec.waiting + if(waiting, do: 1, else: 0)}
          put_in(st.runs[rid], rec)
        else
          st
        end
    end
  end

  defp invoke(op, info, args) do
    case op.handler.(info, args) do
      {:ok, v} -> {:ok, v}
      {:error, e} -> {:error, if(is_binary(e), do: e, else: inspect(e))}
      v -> {:ok, v}
    end
  rescue
    e -> {:error, "operation #{inspect(op.name)} panicked: #{Exception.message(e)}"}
  catch
    kind, r -> {:error, "operation #{inspect(op.name)} panicked: #{inspect({kind, r})}"}
  end

  defp send_call_result(%{lost: nil, closed: false} = st, cid, result) do
    msg =
      case result do
        {:ok, v} -> %{"id" => cid, "ok" => true, "result" => v}
        {:error, e} -> %{"id" => cid, "ok" => false, "error" => e}
      end

    case write(st, %{"callResult" => msg}) do
      :ok ->
        st

      {:error, _} ->
        # not JSON-encodable (or the pipe is gone): tell the script instead of hanging it
        write(st, %{"callResult" => %{"id" => cid, "ok" => false, "error" => "operation result is not JSON-encodable"}})
        st
    end
  end

  defp send_call_result(st, _cid, _result), do: st

  # ---- runs ----------------------------------------------------------------

  defp kill_handlers(rec) do
    Enum.each(rec.handlers, &Process.exit(&1, :kill))
    %{rec | handlers: MapSet.new()}
  end

  defp drop_run(st, rid) do
    case Map.pop(st.runs, rid) do
      {nil, _} ->
        st

      {rec, runs} ->
        kill_handlers(rec)
        if rec.mon, do: Process.demonitor(rec.mon, [:flush])
        %{st | runs: runs}
    end
  end

  # The caller of a run died: ask the engine to stop that run so the script dies uncatchably.
  defp cancel_orphan(st, rid) do
    case send_wait(st, "cancel", %{"run" => rid}, :ignore, 3000, :lose) do
      {:noreply, st} ->
        Process.send_after(self(), {:cancel_deadline, rid}, 3000)
        st

      {:reply, _, st} ->
        drop_run(st, rid)
    end
  end

  defp ensure_tick(%{ticking: true} = st), do: st

  defp ensure_tick(st) do
    if map_size(st.runs) > 0 and not st.raw and st.lost == nil do
      Process.send_after(self(), :tick, @tick_ms)
      %{st | ticking: true}
    else
      st
    end
  end

  # The host-side watchdog for one run: limit plus a grace period (the engine's own timer
  # fires first on a healthy child), the clock paused while a waiting call is outstanding.
  # On expiry it probes the run: no reply means the child is wedged (killed, session lost);
  # a reply means the engine is alive and its own timer is authoritative.
  defp watch(rid, st) do
    case st.runs[rid] do
      %{watch: true, probing: false} = rec ->
        t = now()
        elapsed = if rec.waiting > 0, do: rec.elapsed, else: rec.elapsed + (t - rec.last)
        rec = %{rec | elapsed: elapsed, last: t}

        if elapsed >= rec.limit + st.cfg.watchdog_grace_ms do
          rec = %{rec | probing: true}
          st = put_in(st.runs[rid], rec)

          case send_wait(st, "poll", %{"handle" => rid}, {:probe, rid}, 2000, :lose) do
            {:noreply, st} -> st
            {:reply, _, st} -> st
          end
        else
          put_in(st.runs[rid], rec)
        end

      _ ->
        st
    end
  end

  # ---- loss / close --------------------------------------------------------

  defp lose(st, reason, timeout?) do
    st =
      if st.lost == nil and not st.closed,
        do: %{st | lost: SessionLostError.exception(session: st.id, reason: reason, timeout: timeout?)},
        else: st

    if st.lost do
      kill_os(st.os_pid, st.port)
      Ledger.remove_entry(st.cfg.state_dir, st.id)
    end

    err = {:error, st.lost || :closed}

    for {_, {waiter, tref}} <- st.waits do
      if tref, do: Process.cancel_timer(tref)
      fail_waiter(waiter, err)
    end

    for {_, rec} <- st.runs do
      kill_handlers(rec)
      if rec.from, do: GenServer.reply(rec.from, err)
    end

    %{st | waits: %{}, runs: %{}}
  end

  defp kill_os(os_pid, port) do
    Ledger.force_kill(os_pid)

    try do
      Port.close(port)
    rescue
      _ -> :ok
    end
  end

  defp do_close(%{closed: true} = st), do: st

  defp do_close(st) do
    st = lose(%{st | closed: true}, "closed", false)

    try do
      Port.close(st.port)
    rescue
      _ -> :ok
    end

    # stdin EOF is the child's cue to exit; kill it if it does not within 2s
    unless wait_dead(st.os_pid, 2000) do
      Ledger.force_kill(st.os_pid)
      wait_dead(st.os_pid, 1000)
    end

    Ledger.remove_entry(st.cfg.state_dir, st.id)
    st
  end

  defp wait_dead(pid, ms) do
    deadline = now() + ms

    Stream.repeatedly(fn ->
      cond do
        not Ledger.pid_alive?(pid) -> :dead
        now() >= deadline -> :alive
        true -> Process.sleep(20) && :wait
      end
    end)
    |> Enum.find(&(&1 != :wait))
    |> Kernel.==(:dead)
  end
end

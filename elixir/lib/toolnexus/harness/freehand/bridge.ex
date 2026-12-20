defmodule Toolnexus.Harness.Freehand.Bridge do
  @moduledoc false
  # The host end of tn-tool (SPEC 8D freehand): a private directory holding the script and the request
  # FIFO, and a reader that serves requests until closed. Reads and writes of the FIFOs go through
  # small `sh` ports, so nothing in the BEAM ever blocks on opening a FIFO, and a stuck one is killed
  # by its OS pid. There is no network listener.

  use GenServer

  alias Toolnexus.{Context, ContentPart, ToolResult, Toolkit}
  alias Toolnexus.Harness.Freehand.Fmt
  alias Toolnexus.Harness.Shell

  # POSIX sh; needs only mkfifo, cat, rm and base64. Protocol: it writes ONE line
  # "<reply fifo>\t<base64(request json)>" (or "\t@<file>" for a request whose line would exceed 512
  # bytes) to $TOOLNEXUS_BRIDGE/req, then reads the reply fifo: a status line ("ok", "err" or
  # "exit N"), then the output bytes.
  @script ~S"""
#!/bin/sh
# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.
LC_ALL=C
export LC_ALL
usage() {
	printf '%s\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2
	exit 2
}
dir=${TOOLNEXUS_BRIDGE:-}
if [ -z "$dir" ] || [ ! -p "$dir/req" ]; then
	printf '%s\n' 'tn-tool: no tool bridge in this shell' >&2
	exit 2
fi
parent=${TOOLNEXUS_CALL_ID:-}
case $parent in *[\"\\]*) parent= ;; esac
run=${TOOLNEXUS_RUN:-}
case $run in *[!0-9a-f]*) run= ;; esac
op=${1:-}
name=
case $op in
list) [ $# -le 2 ] || usage; name=${2:-} ;;
help) [ $# -eq 2 ] || usage; name=$2 ;;
call) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;
*) usage ;;
esac
if [ "$op" != list ] || [ -n "$name" ]; then
	case $name in
	'' | *[!A-Za-z0-9_.:-]*)
		printf 'tn-tool: unknown tool %s\n' "$name" >&2
		exit 2
		;;
	esac
fi
req='{"op":"'$op'","parent":"'$parent'","run":"'$run'"'
req=$req',"name":"'$name'"'
if [ "$op" = call ]; then
	args=${3:-}
	[ -n "$args" ] || args='{}'
	req=$req',"args":'$args
fi
req=$req'}'
r=$dir/r.$$.1
q=
trap 'rm -f "$r" ${q:+"$q"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
rm -f "$r"
mkfifo -m 600 "$r" || exit 2
b=$(printf '%s' "$req" | base64) || exit 2
nl='
'
oifs=$IFS
IFS=$nl
set -f
set -- $b
IFS=
b="$*"
IFS=$oifs
set +f
line="$r	$b"
# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,
# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)
if [ ${#line} -gt 511 ]; then
	q=$dir/q.$$.1
	(umask 077 && printf '%s' "$req" >"$q") || exit 2
	line="$r	@$q"
fi
printf '%s\n' "$line" >"$dir/req" || exit 2
exec 3<"$r"
st=
IFS= read -r st <&3
case $st in
ok) cat <&3; code=0 ;;
err) cat <&3; code=1 ;;
'exit '*) cat <&3 >&2; code=${st#exit } ;;
*) printf '%s\n' 'tn-tool: no reply from the host' >&2; code=2 ;;
esac
exec 3<&-
exit "$code"
"""

  @usage_line "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]"
  @closed_reply "tn-tool: bridge closed\n"
  @drain_ms 150
  @close_grace_ms 2000

  def script, do: @script
  def usage_line, do: @usage_line

  # ---- tool set ----------------------------------------------------------------

  @doc "The bridged tools of one run: `%{base, by_key, names}` (names in code point order)."
  def tool_set(base, tools) do
    by_key = Enum.reduce(tools, %{}, fn t, acc -> Map.put_new(acc, t.name, t) end)
    %{base: base, by_key: by_key, names: by_key |> Map.keys() |> Enum.sort()}
  end

  # ---- the process -------------------------------------------------------------

  @doc "Start a bridge. `hooks` is `(run -> hooks map | nil)`, `seq` an :atomics ref numbering calls."
  def start(seq, hooks) do
    GenServer.start(__MODULE__, {seq, hooks})
  end

  def dir(b), do: GenServer.call(b, :dir)

  @doc "Register one bash command; returns its token."
  def enter(b, run), do: GenServer.call(b, {:enter, run})
  def leave(b, token), do: GenServer.cast(b, {:leave, token})

  @doc "Cancel in-flight calls, close the request FIFO, wait for every handler, remove the directory."
  def close(b) do
    GenServer.call(b, :close, 15_000)
  catch
    :exit, _ -> :ok
  end

  @impl true
  def init({seq, hooks}) do
    Process.flag(:trap_exit, true)
    base = System.tmp_dir!() |> Path.expand()
    dir = Path.join(base, "toolnexus-freehand-" <> Base.encode16(:crypto.strong_rand_bytes(5), case: :lower))

    with :ok <- File.mkdir(dir),
         :ok <- File.chmod(dir, 0o700),
         :ok <- File.write(Path.join(dir, "tn-tool"), @script),
         :ok <- File.chmod(Path.join(dir, "tn-tool"), 0o700),
         req = Path.join(dir, "req"),
         {_, 0} <- System.cmd("mkfifo", ["-m", "600", req], stderr_to_stdout: true) do
      sh = System.find_executable("sh")

      port =
        Port.open(
          {:spawn_executable, sh},
          [:binary, :exit_status, {:line, 65_536}, args: ["-c", ~s(exec 3<>"$1"; exec cat <&3), "sh", req]]
        )

      {:os_pid, os_pid} = Port.info(port, :os_pid)

      {:ok,
       %{dir: dir, port: port, os_pid: os_pid, runs: %{}, closed: false, handlers: %{}, seq: seq, hooks: hooks, closer: nil, drained: false}}
    else
      err ->
        File.rm_rf(dir)
        {:stop, {:bridge_start_failed, err}}
    end
  end

  @impl true
  def handle_call(:dir, _from, st), do: {:reply, st.dir, st}

  def handle_call({:enter, run}, _from, st) do
    token = Base.encode16(:crypto.strong_rand_bytes(16), case: :lower)
    {:reply, token, %{st | runs: Map.put(st.runs, token, run)}}
  end

  def handle_call({:lookup, token}, _from, st), do: {:reply, Map.get(st.runs, token), st}
  def handle_call(:closed?, _from, st), do: {:reply, st.closed, st}

  def handle_call(:close, from, %{closed: true} = st), do: {:noreply, %{st | closer: from}}

  def handle_call(:close, from, st) do
    for {h, _} <- st.handlers, do: send(h, :bridge_closed)
    # An atomic swap of the request FIFO for a symlink that cannot be opened (tn-tool/closed: a path
    # through a regular file), so a tn-tool that has not opened req yet fails at once.
    req = Path.join(st.dir, "req")
    tomb = Path.join(st.dir, "req.closed")

    if File.ln_s("tn-tool/closed", tomb) != :ok or File.rename(tomb, req) != :ok, do: File.rm(req)

    Process.send_after(self(), :drain_done, @drain_ms)
    Process.send_after(self(), :force, 8_000)
    {:noreply, %{st | closed: true, closer: from}}
  end

  @impl true
  def handle_cast({:leave, token}, st), do: {:noreply, %{st | runs: Map.delete(st.runs, token)}}

  @impl true
  def handle_info({port, {:data, {:eol, line}}}, %{port: port} = st) do
    me = self()
    {pid, ref} = spawn_monitor(fn -> handle_line(me, st.dir, st.seq, st.hooks, line) end)
    {:noreply, %{st | handlers: Map.put(st.handlers, pid, ref)}}
  end

  def handle_info({port, _}, %{port: port} = st), do: {:noreply, st}
  def handle_info({:DOWN, _ref, :process, pid, _}, st), do: maybe_finish(%{st | handlers: Map.delete(st.handlers, pid)})
  def handle_info(:drain_done, st) do
    Shell.kill_tree(st.os_pid)

    try do
      Port.close(st.port)
    rescue
      _ -> :ok
    end

    maybe_finish(%{st | drained: true})
  end

  def handle_info(:force, st) do
    for {h, _} <- st.handlers, do: Process.exit(h, :kill)
    finish(%{st | handlers: %{}, drained: true})
  end

  def handle_info(_, st), do: {:noreply, st}

  @impl true
  def terminate(_reason, st) do
    if Map.get(st, :os_pid), do: Shell.kill_tree(st.os_pid)
    File.rm_rf(st.dir)
    :ok
  end

  defp maybe_finish(%{closer: c, drained: true, handlers: h} = st) when c != nil and map_size(h) == 0, do: finish(st)
  defp maybe_finish(st), do: {:noreply, st}

  defp finish(st) do
    res = rm_dir(st.dir, 3)
    if st.closer, do: GenServer.reply(st.closer, res)
    {:stop, :normal, %{st | closer: nil}}
  end

  defp rm_dir(dir, tries) do
    case File.rm_rf(dir) do
      {:ok, _} ->
        :ok

      {:error, _, _} = e ->
        if tries > 1 do
          Process.sleep(10)
          rm_dir(dir, tries - 1)
        else
          {:error, e}
        end
    end
  end

  # ---- one request line ----------------------------------------------------------

  defp in_dir?(dir, p, prefix),
    do: Path.dirname(Path.expand(p)) == dir and String.starts_with?(Path.basename(p), prefix)

  defp handle_line(b, dir, seq, hooks, line) do
    ctx = %{
      lookup: fn token -> GenServer.call(b, {:lookup, token}) end,
      closed?: fn -> GenServer.call(b, :closed?) end,
      hooks: hooks,
      seq: seq
    }

    with [reply, payload] <- String.split(line, "\t", parts: 2), true <- in_dir?(dir, reply, "r.") do
      body =
        case payload do
          "@" <> qp ->
            if in_dir?(dir, qp, "q.") and match?({:ok, %File.Stat{type: :regular}}, File.lstat(qp)) do
              r = File.read(qp)
              File.rm(qp)
              r
            else
              {:error, :bad}
            end

          b64 ->
            Base.decode64(b64, ignore: :whitespace) |> then(fn :error -> {:error, :bad}; {:ok, x} -> {:ok, x} end)
        end

      {run, status, out} =
        case body do
          {:ok, bin} -> dispatch(ctx, bin)
          _ -> {nil, "exit 2", "tn-tool: bad request\n"}
        end

      write_reply(dir, reply, status <> "\n" <> out, run)
    end

    :ok
  end

  # Hand tn-tool its reply: a writer `sh` opens the reply FIFO (blocking until tn-tool opens its end)
  # and copies the reply into it. It is killed when the bash command ends (a killed tn-tool never
  # opens it), and 2s after the bridge closes.
  defp write_reply(dir, path, data, run) do
    try do
      with {:ok, %File.Stat{type: :other}} <- File.lstat(path) do
        tmp = Path.join(dir, "w." <> Base.encode16(:crypto.strong_rand_bytes(4), case: :lower))
        File.write!(tmp, data)
        sh = System.find_executable("sh")

        port =
          Port.open({:spawn_executable, sh}, [:binary, :exit_status, args: ["-c", ~s(cat "$1" > "$2"), "sh", tmp, path]])

        {:os_pid, os_pid} = Port.info(port, :os_pid)
        owner_mon = if run && run[:owner], do: Process.monitor(run.owner)
        limit = if run, do: :infinity, else: 5_000
        wait_reply(port, os_pid, limit, owner_mon, false)
        File.rm(tmp)
      end
    after
      File.rm(path)
    end
  end

  defp wait_reply(port, os_pid, limit, owner_mon, closing) do
    receive do
      {^port, {:exit_status, _}} ->
        :ok

      {^port, _} ->
        wait_reply(port, os_pid, limit, owner_mon, closing)

      :bridge_closed ->
        if closing do
          wait_reply(port, os_pid, limit, owner_mon, closing)
        else
          Process.send_after(self(), :reply_deadline, @close_grace_ms)
          wait_reply(port, os_pid, limit, owner_mon, true)
        end

      :reply_deadline ->
        kill_writer(port, os_pid)

      {:DOWN, ^owner_mon, :process, _, _} ->
        kill_writer(port, os_pid)
    after
      limit ->
        kill_writer(port, os_pid)
    end
  end

  defp kill_writer(port, os_pid) do
    Shell.kill_tree(os_pid)

    try do
      Port.close(port)
    rescue
      _ -> :ok
    end

    :ok
  end

  # ---- dispatch -------------------------------------------------------------------

  @doc """
  Run one request and return `{run | nil, status, output}`. `ctx` is `%{lookup:, closed?:, hooks:, seq:}`.
  """
  def dispatch(ctx, body) do
    {raw_args, s} =
      case :binary.match(body, ~s(,"args":)) do
        {i, len} ->
          if String.ends_with?(body, "}") do
            {binary_part(body, i + len, byte_size(body) - i - len - 1), binary_part(body, 0, i) <> "}"}
          else
            {nil, body}
          end

        :nomatch ->
          {nil, body}
      end

    case envelope(s) do
      :error ->
        {nil, "exit 2", @usage_line <> "\n"}

      {:ok, env} ->
        cond do
          ctx.closed?.() ->
            {nil, "err", @closed_reply}

          true ->
            case ctx.lookup.(env.run) do
              nil -> {nil, "exit 2", "tn-tool: no tool bridge in this shell\n"}
              run -> op(ctx, run, env, raw_args)
            end
        end
    end
  end

  defp envelope(s) do
    case Jason.decode(s) do
      {:ok, %{} = m} ->
        get = fn k ->
          case Enum.find(m, fn {key, _} -> String.downcase(key) == k end) do
            nil -> {:ok, ""}
            {_, v} when is_binary(v) -> {:ok, v}
            {_, nil} -> {:ok, ""}
            _ -> :error
          end
        end

        with {:ok, op} <- get.("op"), {:ok, name} <- get.("name"), {:ok, parent} <- get.("parent"), {:ok, run} <- get.("run") do
          {:ok, %{op: op, name: name, parent: parent, run: run}}
        end

      _ ->
        :error
    end
  end

  defp op(ctx, run, env, raw_args) do
    set = run.set
    unknown = {run, "exit 2", "tn-tool: unknown tool #{env.name}\n"}

    case env.op do
      "list" ->
        out =
          for n <- set.names, String.starts_with?(n, env.name), into: "" do
            n <> " - " <> list_desc(set.by_key[n].description) <> "\n"
          end

        {run, "ok", out}

      "help" ->
        case set.by_key[env.name] do
          nil ->
            unknown

          t ->
            {run, "ok", t.name <> "\n" <> (t.description || "") <> "\n" <> Fmt.canon(t.input_schema || %{}) <> "\n"}
        end

      "call" ->
        case set.by_key[env.name] do
          nil -> unknown
          t -> call_op(ctx, run, t, raw_args)
        end

      _ ->
        {run, "exit 2", @usage_line <> "\n"}
    end
  end

  defp call_op(ctx, run, t, raw_args) do
    parsed =
      case raw_args do
        nil ->
          {:ok, %{}}

        raw ->
          case Jason.decode(raw) do
            {:ok, %{} = m} -> {:ok, m}
            {:ok, _} -> {:error, "not a JSON object"}
            {:error, e} -> {:error, Fmt.json_detail(e)}
          end
      end

    case parsed do
      {:error, d} ->
        {run, "exit 2", "tn-tool: invalid JSON arguments: " <> d <> "\n"}

      {:ok, args} ->
        res = call_cancellable(ctx, run, t, args)

        cond do
          ctx.closed?.() ->
            {run, "err", @closed_reply}

          res == :pending ->
            {run, "exit 1", "tn-tool: #{t.name} needs host input and cannot run from bash\n"}

          match?({:hook_error, _}, res) ->
            {:hook_error, msg} = res
            {run, "exit 1", "tn-tool: hook error: " <> msg <> "\n"}

          res == :cancelled ->
            {run, "err", @closed_reply}

          true ->
            {:ok, %ToolResult{} = r} = res
            out = with_part_lines(r.output || "", run, r.parts)
            {run, if(r.is_error, do: "err", else: "ok"), out}
        end
    end
  end

  # The call runs in its own process so a closing bridge or a finished bash command can stop it.
  defp call_cancellable(ctx, run, t, args) do
    me = self()
    ref = make_ref()
    {pid, mon} = spawn_monitor(fn -> send(me, {ref, call(ctx, run, t, args)}) end)
    owner_mon = if run[:owner], do: Process.monitor(run.owner)

    receive do
      {^ref, res} ->
        Process.demonitor(mon, [:flush])
        res

      {:DOWN, ^mon, :process, ^pid, reason} ->
        {:ok, %ToolResult{output: "tool #{t.name} panicked: #{inspect(reason)}", is_error: true}}

      :bridge_closed ->
        Process.exit(pid, :kill)
        :cancelled

      {:DOWN, ^owner_mon, :process, _, _} ->
        Process.exit(pid, :kill)
        :cancelled
    end
  end

  # One bridged call, the way the client loop runs a model tool call: before_tool (the host's
  # permission gate: it may deny, answer or rewrite args), execute (call id = the bridged id),
  # after_tool. Its id is <parent>.<n> and parent_id is the bash call id. A hook error comes back as
  # {:hook_error, msg}; a suspension as :pending, without after_tool. No tool metric is emitted.
  defp call(ctx, run, t, args) do
    id = "#{run.parent}.#{:atomics.add_get(ctx.seq, 1, 1)}"
    h = ctx.hooks.(run) || %{}
    info = run[:info]

    try do
      short =
        case h[:before_tool] do
          f when is_function(f, 1) ->
            case f.(%{name: t.name, args: args, id: id, parent_id: run.parent, turn: nil, hints: t.hints, run: info}) do
              %{result: %ToolResult{} = r} -> {:result, r}
              %{args: %{} = a} -> {:args, a}
              _ -> nil
            end

          _ ->
            nil
        end

      case short do
        {:result, r} ->
          {:ok, r}

        _ ->
          args = if match?({:args, _}, short), do: elem(short, 1), else: args

          case Toolkit.get(run.set.base, t.name) do
            %{execute: ex} = cur when is_function(ex, 2) ->
              res = safe_execute(cur, args, %Context{call_id: id, run: info})

              cond do
                ToolResult.pending?(res) ->
                  :pending

                true ->
                  case h[:after_tool] do
                    f when is_function(f, 1) ->
                      case f.(%{name: t.name, args: args, result: res, id: id, parent_id: run.parent, turn: nil, run: info}) do
                        %{result: %ToolResult{} = r} -> {:ok, r}
                        _ -> {:ok, res}
                      end

                    _ ->
                      {:ok, res}
                  end
              end

            _ ->
              {:ok, %ToolResult{output: "Unknown tool: " <> t.name, is_error: true}}
          end
      end
    rescue
      e -> {:hook_error, Exception.message(e)}
    catch
      kind, v -> {:hook_error, Exception.format_banner(kind, v)}
    end
  end

  # A panic in a tool becomes an error result, so one bad tool cannot leave tn-tool waiting on its reply.
  defp safe_execute(t, args, ctx) do
    case t.execute.(args, ctx) do
      %ToolResult{} = r -> r
      other -> %ToolResult{output: to_string(other)}
    end
  rescue
    e -> %ToolResult{output: "tool #{t.name} panicked: #{Exception.message(e)}", is_error: true}
  catch
    kind, v -> %ToolResult{output: "tool #{t.name} panicked: #{Exception.format_banner(kind, v)}", is_error: true}
  end

  @doc "The first description line, trimmed, capped at 120 code points with an ellipsis only when cut."
  def list_desc(d) do
    first = (d || "") |> String.split("\n", parts: 2) |> hd() |> String.trim()
    cps = String.codepoints(first)
    if length(cps) > 120, do: Enum.join(Enum.take(cps, 120)) <> "…", else: first
  end

  defp with_part_lines(out, run, parts) do
    save = run[:save]

    if parts in [nil, []] or save == nil do
      out
    else
      case save.(Enum.map(parts, &ContentPart.to_map/1)) do
        [] ->
          out

        lines ->
          out = if out != "" and not String.ends_with?(out, "\n"), do: out <> "\n", else: out
          out <> Enum.join(lines, "\n") <> "\n"
      end
    end
  end
end

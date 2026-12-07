defmodule Toolnexus.CodeMode do
  @moduledoc """
  OPT-IN client style: the model sees ONLY `REPL` and `Poll`. Inside `REPL` every tool
  of the wrapped toolkit is `tools.<name>(args)`, an RPC (stdio JSON lines, `@@`
  prefix) from a Node subprocess back into `Toolnexus.Toolkit.execute/4`.

  Built only on the public toolnexus API; core is untouched and nothing here is
  loaded unless you call it.

  TRUSTED MODE: tool calls made inside a REPL script deliberately skip
  `before_tool`/`after_tool` hooks and any permission gating; only the outer `REPL`
  call passes them. A one-time stderr warning says so unless you pass
  `acknowledge_trusted: true`.

  ## Options

    * `:tools` — the real `Toolnexus.Toolkit` exposed inside the REPL (required)
    * `:client` — keyword list for `Toolnexus.Client.create/1`
    * `:node` — JS runtime binary, default `"node"`
    * `:script_timeout_ms` — cap on one script, default 120_000; the child is killed
    * `:acknowledge_trusted` — silence the one-time warning
  """

  alias Toolnexus.{Client, Tool, ToolResult, Toolkit}

  @prompt "You have two tools. REPL runs JavaScript (Node): every available capability is a function tools.<name>(args) returning a string; use await, Promise.all for parallel calls, log(...) to print. Set detach=true to run long work in the background, then call Poll to collect the output. Only what you log is returned to you. Available tools: "

  @warning "toolnexus/codemode: trusted mode - calls made inside REPL scripts do not pass BeforeTool/AfterTool or permission gating; only the outer REPL call does. Set acknowledge_trusted to silence."

  @prelude ~S"""
  const rl=require('readline').createInterface({input:process.stdin});let id=0;const pend={};
  rl.on('line',l=>{const m=JSON.parse(l);pend[m.id](m.result);delete pend[m.id]});
  const tools=new Proxy({},{get:(_,n)=>a=>new Promise(r=>{const i=++id;pend[i]=r;console.log('@@'+JSON.stringify({id:i,name:n,args:a||{}}))})});
  const log=(...a)=>console.log(a.map(x=>typeof x==='string'?x:JSON.stringify(x)).join(' '));
  """

  @warned_key {__MODULE__, :warned}

  defstruct [:client, :front]

  @type t :: %__MODULE__{client: Client.t(), front: Toolkit.t()}

  @doc "The system prompt prefix this style installs (the tool names are appended)."
  def prompt, do: @prompt

  @doc "Like `create/1`, raising on error."
  def create!(opts) do
    case create(opts) do
      {:ok, c} -> c
      {:error, msg} -> raise ArgumentError, msg
    end
  end

  @doc """
  Build a CodeMode client. Returns `{:ok, t}`, or `{:error, message}` when the JS
  runtime is not on the PATH.
  """
  @spec create(keyword()) :: {:ok, t()} | {:error, String.t()}
  def create(opts) do
    warn_once(Keyword.get(opts, :acknowledge_trusted, false))
    node = Keyword.get(opts, :node) || "node"
    limit = Keyword.get(opts, :script_timeout_ms) || 120_000
    tools = Keyword.fetch!(opts, :tools)

    case System.find_executable(node) do
      nil ->
        {:error, "codemode: runtime #{inspect(node)} not found in PATH"}

      node_path ->
        {:ok, st} = Agent.start_link(fn -> %{next: 0, events: [], running: []} end)
        run = fn code -> run_script(node_path, code, limit, tools) end

        repl = %Tool{
          name: "REPL",
          description:
            "Run JavaScript. Every capability is tools.<name>(args). detach=true runs in the background; collect with Poll.",
          source: "native",
          input_schema: %{
            "type" => "object",
            "required" => ["code"],
            "properties" => %{"code" => %{"type" => "string"}, "detach" => %{"type" => "boolean"}}
          },
          execute: fn args, _ctx ->
            code = to_string(args["code"])

            if args["detach"] == true do
              id = Agent.get_and_update(st, fn s -> {s.next + 1, %{s | next: s.next + 1}} end)

              pid =
                spawn(fn ->
                  out = run.(code)
                  Agent.update(st, fn s -> %{s | events: s.events ++ [{id, out}]} end)
                end)

              Agent.update(st, fn s -> %{s | running: [pid | s.running]} end)
              ToolResult.ok("script #{id} detached; call Poll")
            else
              ToolResult.ok(run.(code))
            end
          end
        }

        poll = %Tool{
          name: "Poll",
          description: "Wait for detached scripts to finish and return their output.",
          source: "native",
          input_schema: %{"type" => "object", "properties" => %{}},
          execute: fn _args, _ctx ->
            Agent.get(st, & &1.running) |> Enum.each(&await_down/1)

            events =
              Agent.get_and_update(st, fn s -> {s.events, %{s | events: [], running: []}} end)

            case events do
              [] -> ToolResult.ok("(no pending events)")
              evs -> ToolResult.ok(Enum.map_join(evs, "\n", fn {i, o} -> "script #{i}: #{o}" end))
            end
          end
        }

        front = Toolnexus.create_toolkit!(builtins: false) |> Toolkit.register([repl, poll])
        names = tools |> Toolkit.tools() |> Enum.map_join(", ", & &1.name)

        client_opts =
          opts |> Keyword.get(:client, []) |> Keyword.put(:system_prompt, @prompt <> names)

        {:ok, %__MODULE__{client: Client.create(client_opts), front: front}}
    end
  end

  @doc "Run a prompt. Extra `opts` go to `Toolnexus.Client.run/4`."
  def run(%__MODULE__{client: c, front: f}, prompt, opts \\ []),
    do: Client.run(c, prompt, f, opts)

  @doc false
  def reset_warning, do: :persistent_term.erase(@warned_key)

  defp warn_once(true), do: :ok

  defp warn_once(_) do
    unless :persistent_term.get(@warned_key, false) do
      :persistent_term.put(@warned_key, true)
      IO.puts(:stderr, @warning)
    end

    :ok
  end

  defp await_down(pid) do
    ref = Process.monitor(pid)

    receive do
      {:DOWN, ^ref, _, _, _} -> :ok
    end
  end

  # ---- one script = one node child ----

  defp run_script(node, code, limit, tools) do
    src =
      @prelude <>
        "(async()=>{" <>
        code <>
        "\n})().then(()=>process.exit(0)).catch(e=>{console.log('error: '+(e&&e.message||e));process.exit(1)})"

    try do
      port =
        Port.open({:spawn_executable, node}, [
          :binary,
          :exit_status,
          :stderr_to_stdout,
          :hide,
          {:line, 1_048_576},
          args: ["-e", src]
        ])

      ref = make_ref()
      deadline = System.monotonic_time(:millisecond) + limit
      pump(port, ref, tools, deadline, [], "", [])
    rescue
      e -> "error: " <> Exception.message(e)
    end
  end

  defp pump(port, ref, tools, deadline, out, partial, rpcs) do
    left = max(deadline - System.monotonic_time(:millisecond), 0)

    receive do
      {^port, {:data, {:noeol, p}}} ->
        pump(port, ref, tools, deadline, out, partial <> p, rpcs)

      {^port, {:data, {:eol, l}}} ->
        line = partial <> l

        case line do
          "@@" <> json ->
            owner = self()
            pid = spawn(fn -> rpc(owner, ref, tools, json) end)
            pump(port, ref, tools, deadline, out, "", [pid | rpcs])

          _ ->
            pump(port, ref, tools, deadline, [out, line, "\n"], "", rpcs)
        end

      {^ref, id, txt} ->
        reply = Jason.encode!(%{"id" => id, "result" => txt}) <> "\n"

        try do
          Port.command(port, reply)
        rescue
          _ -> :ok
        end

        pump(port, ref, tools, deadline, out, partial, rpcs)

      {^port, {:exit_status, status}} ->
        kill_all(rpcs)
        text = IO.iodata_to_binary(out)
        text = if status != 0 and text == "", do: "error: exit status #{status}\n", else: text
        String.trim(text)

      {^port, {:data, _}} ->
        pump(port, ref, tools, deadline, out, partial, rpcs)
    after
      left ->
        kill_child(port)
        kill_all(rpcs)
        String.trim(IO.iodata_to_binary(out) <> "error: script timed out\n")
    end
  end

  defp rpc(owner, ref, tools, json) do
    case Jason.decode(json) do
      {:ok, %{"id" => id, "name" => name} = m} ->
        txt =
          try do
            Toolkit.execute(tools, name, m["args"] || %{}).output
          rescue
            e -> "error: " <> Exception.message(e)
          catch
            kind, reason -> "error: " <> inspect({kind, reason})
          end

        send(owner, {ref, id, txt})

      _ ->
        :ok
    end
  end

  defp kill_all(pids), do: Enum.each(pids, &Process.exit(&1, :kill))

  defp kill_child(port) do
    with {:os_pid, pid} <- Port.info(port, :os_pid) do
      System.cmd("kill", ["-9", Integer.to_string(pid)], stderr_to_stdout: true)
    end

    try do
      Port.close(port)
    rescue
      _ -> :ok
    end
  end
end

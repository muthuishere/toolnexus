defmodule Toolnexus.TestScriptedLlm do
  @moduledoc false
  # Scripted OpenAI-shaped chat-completions server over :gen_tcp (localhost, no network).
  # steps: list of `fn request_map -> assistant_message_map end`; past the end it answers text.
  alias Toolnexus.{Tool, ToolResult}

  def start(steps) do
    {:ok, ls} =
      :gen_tcp.listen(0, [:binary, packet: :http_bin, active: false, reuseaddr: true, ip: {127, 0, 0, 1}])

    {:ok, port} = :inet.port(ls)
    {:ok, st} = Agent.start(fn -> %{i: 0, reqs: [], sizes: []} end)
    pid = spawn(fn -> loop(ls, steps, st) end)
    %{url: "http://127.0.0.1:#{port}", st: st, pid: pid, ls: ls}
  end

  def reqs(m), do: Agent.get(m.st, &Enum.reverse(&1.reqs))
  def sizes(m), do: Agent.get(m.st, &Enum.reverse(&1.sizes))

  def stop(m) do
    Process.exit(m.pid, :kill)
    :gen_tcp.close(m.ls)
    Agent.stop(m.st)
  end

  def call(id, name, args),
    do: %{
      "role" => "assistant",
      "content" => nil,
      "tool_calls" => [
        %{"id" => id, "type" => "function", "function" => %{"name" => name, "arguments" => Jason.encode!(args)}}
      ]
    }

  def text(t), do: %{"role" => "assistant", "content" => t}

  def tool(name, desc, props, fun) do
    %Tool{
      name: name,
      description: desc,
      source: "native",
      input_schema: %{"type" => "object", "properties" => props},
      execute: fn args, _ctx -> ToolResult.ok(fun.(args)) end
    }
  end

  def client_opts(url), do: [base_url: url, style: "openai", model: "mock", api_key: "YOUR_KEY_HERE", retry_base_ms: 1]

  def tool_names(req), do: req["tools"] |> List.wrap() |> Enum.map(& &1["function"]["name"])

  defp loop(ls, steps, st) do
    case :gen_tcp.accept(ls) do
      {:ok, s} ->
        handle(s, steps, st)
        loop(ls, steps, st)

      _ ->
        :ok
    end
  end

  defp handle(s, steps, st) do
    len = headers(s, 0)
    :inet.setopts(s, packet: :raw)
    {:ok, body} = if len > 0, do: :gen_tcp.recv(s, len, 5000), else: {:ok, ""}
    req = Jason.decode!(body)

    n =
      Agent.get_and_update(st, fn m ->
        {m.i, %{m | i: m.i + 1, reqs: [req | m.reqs], sizes: [byte_size(body) | m.sizes]}}
      end)

    msg =
      if n < length(steps),
        do: Enum.at(steps, n).(req),
        else: %{"role" => "assistant", "content" => "(script exhausted)"}

    fin = if msg["tool_calls"], do: "tool_calls", else: "stop"

    out =
      Jason.encode!(%{
        "id" => "x",
        "object" => "chat.completion",
        "model" => "mock",
        "choices" => [%{"index" => 0, "message" => msg, "finish_reason" => fin}],
        "usage" => %{"prompt_tokens" => 1, "completion_tokens" => 1, "total_tokens" => 2}
      })

    :gen_tcp.send(
      s,
      "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: #{byte_size(out)}\r\nconnection: close\r\n\r\n" <> out
    )

    :gen_tcp.close(s)
  end

  defp headers(s, len) do
    case :gen_tcp.recv(s, 0, 5000) do
      {:ok, {:http_request, _, _, _}} -> headers(s, len)
      {:ok, {:http_header, _, :"Content-Length", _, v}} -> headers(s, String.to_integer(v))
      {:ok, {:http_header, _, _, _, _}} -> headers(s, len)
      {:ok, :http_eoh} -> len
    end
  end
end

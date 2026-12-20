defmodule Toolnexus.Harness.Freehand.Bash do
  @moduledoc false
  # The freehand bash tool: the output cut by the cap, then one tail line; the full output is kept
  # under outputs/ (SPEC 8D).

  alias Toolnexus.Harness.Freehand.Fmt
  alias Toolnexus.Harness.Shell

  @description "Run a shell command; returns its combined stdout and stderr, then a line [exit N, S.Ss] (or [killed after Ts timeout]). Set timeout_s for a slow command; for a long job run nohup CMD > LOG 2>&1 & and read LOG later."

  def description, do: @description

  def default_timeout_s, do: 120
  @default_max_chars 40_000
  def default_max_chars, do: @default_max_chars

  def schema do
    %{
      "type" => "object",
      "required" => ["command"],
      "properties" => %{
        "command" => %{"type" => "string", "description" => "the command line, run by bash -lc"},
        "timeout_s" => %{"type" => "integer", "description" => "seconds before the command is killed (default 120)"}
      }
    }
  end

  @doc """
  The tool result text: the output cut by the cap, exactly one newline after a non-empty body (so
  everything before the last newline is the output byte for byte), then the tail line.
  `elapsed_ns` is the command's wall time in nanoseconds.
  """
  def result(out, limit, out_file, timed_out, secs, code, elapsed_ns) do
    tail =
      if timed_out,
        do: "[killed after #{secs}s timeout]",
        else: "[exit #{code}, #{Fmt.fixed(div(elapsed_ns, 1_000_000_000) + rem(elapsed_ns, 1_000_000_000) / 1.0e9, 1)}s]"

    body = cap_output(out, limit, out_file)
    body = if body != "", do: body <> "\n", else: body
    body <> tail
  end

  @doc "ToolOutputMaxChars option to a cap (0 = no cap)."
  def max_chars(n) when is_integer(n) and n < 0, do: 0
  def max_chars(n) when n in [0, nil], do: @default_max_chars
  def max_chars(n), do: n

  @doc """
  Keep the first `limit/2` and the last `limit - limit/2` characters (code points) of an output
  longer than `limit`, with a marker naming the file that holds all of it. `limit` 0 = no cap.
  """
  def cap_output(out, limit, file) do
    if limit <= 0 do
      out
    else
      cps = String.codepoints(out)
      n = length(cps)

      if n <= limit do
        out
      else
        head = div(limit, 2)
        tail = limit - head
        file = if file in [nil, ""], do: "(not saved)", else: file
        marker = "\n…[#{n - limit} chars truncated; full output: #{file}]…\n"
        Enum.join(Enum.take(cps, head)) <> marker <> Enum.join(Enum.take(cps, -tail))
      end
    end
  end

  @doc "A numeric argument as a number (accepts numeric strings, like Go's Sscan)."
  def number_arg(args, key) do
    case args[key] do
      n when is_number(n) ->
        {:ok, n}

      s when is_binary(s) ->
        case Float.parse(String.trim(s)) do
          {f, ""} -> {:ok, f}
          _ -> :error
        end

      _ ->
        :error
    end
  end

  def timeout_secs(args, default) do
    secs = if default > 0, do: default, else: default_timeout_s()

    case number_arg(args, "timeout_s") do
      {:ok, v} when v > 0 ->
        trunc(v)

      _ ->
        case number_arg(args, "timeout_seconds") do
          {:ok, v} when v > 0 -> trunc(v)
          _ -> secs
        end
    end
  end

  @doc "Run `command` and return `%{output, code, timed_out, elapsed_ns}`."
  def run(shell, command, dir, secs, env) do
    case Shell.exec(shell, command, dir, max(round(secs * 1000), 1), env) do
      %{output: o, code: c, timed_out: t, elapsed_us: us} -> %{output: o, code: c, timed_out: t, elapsed_ns: us * 1000}
      _ -> %{output: "", code: -1, timed_out: false, elapsed_ns: 0}
    end
  end

  @doc "Environment changes that remove the variables whose name matches a glob pattern."
  def exclude_env([]), do: []

  def exclude_env(patterns) do
    res = Enum.map(patterns, &glob_regex/1)
    for {name, _} <- System.get_env(), Enum.any?(res, &Regex.match?(&1, name)), do: {name, false}
  end

  defp glob_regex(glob) do
    body =
      glob
      |> String.graphemes()
      |> Enum.map_join(fn
        "*" -> "[^/]*"
        "?" -> "[^/]"
        c -> Regex.escape(c)
      end)

    Regex.compile!("^" <> body <> "$")
  end

  def posix_shell?(prog), do: Path.basename(prog) in ~w(bash sh dash zsh ksh ash busybox)
end

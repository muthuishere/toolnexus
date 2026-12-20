defmodule Toolnexus.Harness.Freehand.ContextBlock do
  @moduledoc false
  # The first-message context block of a new transcript (SPEC 8D): the environment line, the skills
  # the toolkit offers, the bridged-tools line and the attachments of the first user message.

  @skills_header "Skills (read a skill's SKILL.md when a task matches):"
  @attachments_header "Attachments (files on disk, open them from bash):"

  def skills_header, do: @skills_header
  def attachments_header, do: @attachments_header

  @doc "The context-block line naming the `n` bridged tools and the MCP servers they come from."
  def tools_line(n, servers) do
    s = if servers != [], do: " (" <> Enum.join(servers, ", ") <> ")", else: ""

    "#{n} more tools are reachable from bash#{s}: tn-tool list [PREFIX] to see them, tn-tool help NAME for one's input, tn-tool call NAME '<json>' to call one."
  end

  @doc """
  The skill lines for `skills` (maps with `:name`, `:description`, `:location`, `:origin`), in name
  order (byte-wise = code points); a skill without a description is left out.
  """
  def skill_lines(skills) do
    skills
    |> Enum.sort_by(& &1.name)
    |> Enum.reject(&((&1.description || "") == ""))
    |> Enum.map(fn s ->
      where =
        if s.origin in [:logical, "logical"] or (s.location || "") == "",
          do: "tn-tool call skill '{\"name\":\"" <> s.name <> "\"}'",
          else: s.location

      "- " <> s.name <> ": " <> s.description <> " (" <> where <> ")"
    end)
  end

  @doc "The OS name of the Environment line (Go's GOOS)."
  def os_name do
    case :os.type() do
      {:unix, :darwin} -> "darwin"
      {:unix, :linux} -> "linux"
      {:unix, other} -> Atom.to_string(other)
      {:win32, _} -> "windows"
    end
  end

  @doc "The repository root of `dir` (\"\" outside one)."
  def git_root(dir) do
    case System.find_executable("git") do
      nil ->
        ""

      git ->
        task =
          Task.async(fn ->
            try do
              System.cmd(git, ["-C", dir, "rev-parse", "--show-toplevel"], stderr_to_stdout: false)
            rescue
              _ -> {"", 1}
            end
          end)

        case Task.yield(task, 2000) || Task.shutdown(task, :brutal_kill) do
          {:ok, {out, 0}} -> String.trim(out)
          _ -> ""
        end
    end
  end

  @doc "Today's date in the machine's local time, YYYY-MM-DD."
  def today do
    {{y, m, d}, _} = :calendar.local_time()
    :io_lib.format("~4..0B-~2..0B-~2..0B", [y, m, d]) |> IO.iodata_to_binary()
  end

  def default_env(dir), do: %{os: os_name(), date: today(), git_root: git_root(dir)}

  def environment_line(st) do
    cwd = st.cfg.work_dir
    env = st.cfg.env.(cwd)
    line = "Environment: cwd #{cwd} | OS #{env.os} | shell #{Path.basename(hd(st.cfg.shell))} | date #{env.date}"
    if (env.git_root || "") != "", do: line <> " | git root " <> env.git_root, else: line
  end

  @doc "The text of the leading user item of a new transcript."
  def build(st, attached) do
    lines = [environment_line(st)]
    info = st.info

    lines = if info.skills != [], do: lines ++ [@skills_header | info.skills], else: lines
    lines = if info.bridged > 0, do: lines ++ [tools_line(info.bridged, info.servers)], else: lines

    lines =
      if attached != [] do
        lines ++
          [@attachments_header |
           for p <- attached do
             "- #{Path.join([st.dir, "blobs", p["blob"]])}  #{p["mimeType"] || ""}  #{p["name"] || ""}  #{p["bytes"] || 0} bytes"
           end]
      else
        lines
      end

    Enum.join(lines, "\n")
  end
end

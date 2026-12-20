defmodule Toolnexus.Harness.Freehand.Run do
  @moduledoc false
  # A run's transcript state behind an Agent. Every operation is a function `state -> {result,
  # state}` run inside the agent (so the model-edit protocol is serialized between the loop's
  # process and the bash tool's process); the callbacks it queued (OnTranscriptEdit, OnMeter) are fired
  # afterwards, outside the agent.

  alias Toolnexus.Harness.Freehand.{Attach, Items, Transcript}

  def start(st) do
    {:ok, pid} = Agent.start(fn -> st end)
    pid
  end

  def stop(pid) do
    if Process.alive?(pid), do: Agent.stop(pid)
    :ok
  catch
    :exit, _ -> :ok
  end

  @doc "Run `fun` on the state; returns its result (nil when the run's state is gone)."
  def update(nil, _fun), do: nil

  def update(pid, fun) do
    {ret, events, cfg} =
      Agent.get_and_update(
        pid,
        fn st ->
          {ret, st2} = fun.(st)
          {{ret, st2.events, st2.cfg}, %{st2 | events: []}}
        end,
        :infinity
      )

    Enum.each(events, fn
      {:edit, e} -> if f = cfg.on_transcript_edit, do: f.(e)
      {:meter, m} -> if f = cfg.on_meter, do: f.(m)
    end)

    ret
  catch
    :exit, _ -> nil
  end

  def get(nil, _fun), do: nil

  def get(pid, fun) do
    Agent.get(pid, fun, :infinity)
  catch
    :exit, _ -> nil
  end

  @doc "Flush the transcript when it has unsaved changes."
  def flush(pid) do
    update(pid, fn st -> {:ok, if(st.dirty, do: Transcript.save(st), else: st)} end)
  end

  @doc "Store a bridged tool's non-text parts; one announcement line per part."
  def save_tool_parts(pid, parts) do
    update(pid, fn st ->
      lines =
        for cp <- parts, (cp["type"] || "text") not in ["", "text"] do
          p = Attach.store_part(st, cp)

          cond do
            (p["blob"] || "") != "" ->
              "[#{p["type"]} saved: #{Path.join([st.dir, "blobs", p["blob"]])} #{p["mimeType"] || ""} #{p["bytes"] || 0} bytes; add it to transcript.json to view it]"

            (p["url"] || "") != "" ->
              "[#{cp["type"]} at #{p["url"]} #{cp["mimeType"] || ""}]"

            true ->
              p["text"] || ""
          end
        end

      {lines, st}
    end) || []
  end

  def save_output(pid, out) do
    update(pid, fn st ->
      {st, path} = Transcript.save_output(st, out)
      {path, st}
    end) || ""
  end

  def text_item(text), do: Items.item("note", [{"text", text}])
end

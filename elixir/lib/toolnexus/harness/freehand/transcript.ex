defmodule Toolnexus.Harness.Freehand.Transcript do
  @moduledoc false
  # One run's (or one conversation's) transcript state (SPEC 8D): the items, the harness's own
  # bookkeeping (freehand.json), the model-edit protocol of transcript.json, the meter note and the
  # rollback point. Every function takes and returns the state map; user callbacks are NOT called
  # here: they are queued in `st.events` and fired by the caller outside any lock.

  alias Toolnexus.Harness.Freehand.{Attach, ContextBlock, Fmt, Items, Wire}

  @placeholder "{transcript_path}"

  @note_refused "[harness] transcript.json was edited but could not be loaded (%s); the previous transcript is used."
  @note_rollback "[harness] the provider rejected your edited transcript.json; restored the last accepted version."

  def new_meta,
    do: %{"hostSeen" => 0, "nextId" => 0, "calls" => 0, "in" => 0, "cached" => 0, "out" => 0, "cost" => 0.0, "costKnown" => true}

  @doc "A fresh state for a run in `dir` (not yet loaded)."
  def new(cfg, dir, style, info) do
    %{
      cfg: cfg,
      dir: dir,
      style: style || "openai",
      start: cfg.clock.(),
      items: [],
      meta: new_meta(),
      fresh: true,
      sha: "",
      size: 0,
      refused: "",
      sys: nil,
      pending: nil,
      bash_turn: 0,
      bash_k: 0,
      info: info,
      last_sent: [],
      last_accepted: [],
      since: [],
      accepted: false,
      edit_in_flight: false,
      dirty: false,
      events: []
    }
  end

  def transcript_path(st), do: Path.join(st.dir, "transcript.json")
  def meta_path(st), do: Path.join(st.dir, "freehand.json")

  def sha(b), do: Base.encode16(:crypto.hash(:sha256, b), case: :lower)

  @doc "Read a stored transcript and its bookkeeping, when present."
  def load(st) do
    st =
      with {:ok, b} <- File.read(meta_path(st)),
           {:ok, %{} = m} <- Jason.decode(b) do
        %{st | meta: Map.merge(zero_meta(), Map.take(m, Map.keys(zero_meta())))}
      else
        _ -> st
      end

    with {:ok, b} <- File.read(transcript_path(st)),
         {:ok, %{"items" => items}} when is_list(items) <- Jason.decode(b),
         {:ok, items} <- Items.normalize(items),
         {:ok, items} <- Items.validate(items) do
      %{st | items: items, sha: sha(b), size: byte_size(b)}
    else
      _ -> st
    end
  end

  # what a missing field of freehand.json decodes to (Go zero values)
  defp zero_meta,
    do: %{"hostSeen" => 0, "nextId" => 0, "calls" => 0, "in" => 0, "cached" => 0, "out" => 0, "cost" => 0.0, "costKnown" => false}

  def encode(items), do: Jason.encode_to_iodata!(%{"items" => items}, pretty: true) |> IO.iodata_to_binary() |> Kernel.<>("\n")

  @doc "Write transcript.json and freehand.json."
  def save(st) do
    b = encode(st.items)

    st =
      case Attach.write_atomic(transcript_path(st), b) do
        :ok -> %{st | sha: sha(b), size: byte_size(b)}
        _ -> st
      end

    _ = Attach.write_atomic(meta_path(st), Jason.encode!(st.meta))
    %{st | dirty: false}
  end

  def append_item(st, it) do
    {it, st} =
      if (it["id"] || "") == "" do
        n = st.meta["nextId"] + 1
        {Map.put(it, "id", "i#{n}"), put_in(st.meta["nextId"], n)}
      else
        {it, st}
      end

    st = %{st | items: st.items ++ [it], dirty: true}
    if st.accepted, do: %{st | since: st.since ++ [it]}, else: st
  end

  def note(st, text), do: append_item(st, Items.item("note", [{"text", text}]))

  defp emit(st, ev), do: %{st | events: st.events ++ [ev]}

  # ---- sync ----------------------------------------------------------------

  @doc """
  Bring the transcript up to date at a turn boundary: adopt (or refuse) a model edit of the file,
  append the messages the loop added since the last sync, then the notes, and write the file.
  """
  def sync(st, msgs, when_) do
    {st, adopt} = check_edit(st, when_)
    before = length(st.items)
    {st, fresh} = new_messages(st, msgs)
    {new_items, attached} = Wire.from_wire(st, fresh)

    st =
      if st.items == [] and adopt == nil do
        case ContextBlock.build(st, attached) do
          "" ->
            st

          block ->
            %{st | items: [Items.item("user", [{"id", "c0"}, {"parts", [Items.text_part(block)]}]) |> Map.put("id", "c0")], dirty: true}
        end
      else
        st
      end

    st = Enum.reduce(new_items, st, &append_item(&2, &1))

    st =
      if adopt do
        t = length(st.items) - before
        msg = "[harness] loaded your edited transcript.json (#{adopt.items_before} -> #{adopt.items_after} items"
        msg = if t > 0, do: msg <> "; the #{t} items of the current turn were appended after them", else: msg
        note(st, msg <> ").")
      else
        st
      end

    st =
      case st.pending do
        nil ->
          st

        p ->
          st = if not st.cfg.no_meter and (p.line || "") != "", do: note(st, p.line), else: st
          %{st | pending: nil}
      end

    st = if st.dirty, do: save(st), else: st

    if adopt && st.cfg.on_transcript_edit,
      do: emit(st, {:edit, Map.put(adopt, :turn, st.meta["calls"])}),
      else: st
  end

  # the loop messages not yet in the transcript
  defp new_messages(st, msgs) do
    seen = st.meta["hostSeen"]
    n = length(msgs)

    {st, out} =
      cond do
        st.fresh and st.items != [] and n <= seen ->
          # a resumed conversation whose host history is no longer than when the file was last
          # synced: the host rewound or dropped turns. Rebuild from the host's history (keeping c0).
          {%{st | items: keep_context_block(st.items)}, msgs}

        st.fresh and st.items != [] ->
          if seen > 0 and n > seen and not system?(Enum.at(msgs, seen)),
            do: {st, Enum.drop(msgs, seen)},
            else: {st, trailing_turn(msgs)}

        n >= seen ->
          {st, Enum.drop(msgs, seen)}

        true ->
          # the host shortened its working transcript (a reactive compaction): rebuild
          {%{st | items: keep_context_block(st.items)}, msgs}
      end

    {%{st | fresh: false, meta: Map.put(st.meta, "hostSeen", n)}, out}
  end

  defp keep_context_block(items), do: Enum.filter(items, &(&1["id"] == "c0"))

  defp system?(%{"role" => "system"}), do: true
  defp system?(_), do: false

  def trailing_turn(msgs) do
    idx =
      msgs
      |> Enum.with_index()
      |> Enum.reverse()
      |> Enum.find_value(fn
        {%{"role" => r}, i} when r in ["assistant", "tool", "model"] -> i
        {m, i} when is_map(m) -> if Wire.has_tool_result?(m), do: i
        _ -> nil
      end)

    if idx, do: Enum.drop(msgs, idx + 1), else: msgs
  end

  # ---- model edits -----------------------------------------------------------

  @doc "Compare transcript.json with what the harness last wrote and adopt a valid edit."
  def check_edit(st, when_) do
    with {:ok, b} <- File.read(transcript_path(st)),
         true <- st.sha != "" do
      sum = sha(b)

      if sum == st.sha or sum == st.refused do
        {st, nil}
      else
        ev = %{when: when_, items_before: length(st.items), bytes_before: st.size, bytes_after: byte_size(b)}

        case parse_edit(b) do
          {:error, reason, count} ->
            st = %{st | refused: sum}
            st = note(st, String.replace(@note_refused, "%s", reason))

            if st.cfg.on_transcript_edit do
              e = ev |> Map.merge(%{result: "refused", reason: reason, items_after: count, turn: st.meta["calls"]})
              {emit(st, {:edit, e}), nil}
            else
              {st, nil}
            end

          {:ok, items} ->
            items = Attach.load_input_parts(st, items)

            {items, st} =
              Enum.map_reduce(items, st, fn it, s ->
                if (it["id"] || "") == "" do
                  n = s.meta["nextId"] + 1
                  {Map.put(it, "id", "i#{n}"), put_in(s.meta["nextId"], n)}
                else
                  {it, s}
                end
              end)

            st = %{st | items: items, sha: sum, size: byte_size(b), edit_in_flight: true, dirty: true}
            {st, Map.merge(ev, %{result: "adopted", items_after: length(items), reason: ""})}
        end
      end
    else
      _ -> {st, nil}
    end
  end

  defp parse_edit(b) do
    case Jason.decode(b) do
      {:error, e} ->
        {:error, "not valid JSON: " <> Fmt.json_detail(e), 0}

      {:ok, %{} = raw} ->
        case raw["items"] do
          l when is_list(l) ->
            case Items.normalize(l) do
              {:error, d} ->
                {:error, "an item is not a valid object: " <> d, length(l)}

              {:ok, items} ->
                case Items.validate(items) do
                  {:ok, items} -> {:ok, items}
                  {:error, r} -> {:error, r, length(items)}
                end
            end

          _ ->
            {:error, "no items array", 0}
        end

      {:ok, _} ->
        {:error, "not valid JSON: json: cannot unmarshal into Go value of type map[string]json.RawMessage", 0}
    end
  end

  # ---- before the model call -------------------------------------------------

  @doc "Sync and render before a model call; returns `{st, send}`."
  def before_call(st, messages) do
    sys =
      case messages do
        [%{"role" => "system"} = s | _] -> current_system(st, s)
        _ -> nil
      end

    st = %{st | sys: sys}
    st = sync(st, messages, "before-call")
    send = Wire.render(st)
    {%{st | last_sent: st.items}, send}
  end

  @doc "A stored system message carries the transcript path an earlier run filled in; point it at this run's."
  def current_system(st, %{"content" => text} = sys) when is_binary(text) do
    path = st.cfg.transcript_path_in_shell || transcript_path(st)
    fixed = rerender_path(text, st.cfg.core_text, path)
    if fixed == text, do: sys, else: Map.put(sys, "content", fixed)
  end

  def current_system(_st, sys), do: sys

  defp rerender_path(system, core, path) do
    if path in [nil, ""] or not String.contains?(core, @placeholder) do
      system
    else
      parts = String.split(core, @placeholder)
      last = length(parts) - 1

      pattern =
        parts
        |> Enum.with_index()
        |> Enum.map_join(fn {p, i} ->
          sep =
            cond do
              i == 0 -> ""
              p == "" and i == last -> "[^\\n]*"
              true -> "[^\\n]*?"
            end

          sep <> Regex.escape(p)
        end)

      case Regex.compile(pattern) do
        {:ok, re} -> Regex.replace(re, system, fn _ -> String.replace(core, @placeholder, path) end)
        _ -> system
      end
    end
  end

  # ---- rollback --------------------------------------------------------------

  def mentions_messages?(body) do
    b = String.downcase(body || "")
    String.contains?(b, "message") or String.contains?(b, "input")
  end

  @doc "Restore the last transcript the provider accepted; returns `{st, send | nil}`."
  def on_rejected(st, status, body) do
    cond do
      not st.edit_in_flight or not st.accepted ->
        {st, nil}

      status != 400 and not (status == 422 and mentions_messages?(body)) ->
        {st, nil}

      true ->
        before = length(st.items)
        bytes_before = st.size
        st = %{st | items: st.last_accepted ++ st.since, edit_in_flight: false}
        st = st |> note(@note_rollback) |> save()

        st =
          if st.cfg.on_transcript_edit do
            emit(
              st,
              {:edit,
               %{
                 turn: st.meta["calls"],
                 when: "rejected",
                 items_before: before,
                 items_after: length(st.items),
                 bytes_before: bytes_before,
                 bytes_after: st.size,
                 result: "rolled back",
                 reason: ""
               }}
            )
          else
            st
          end

        send = Wire.render(st)
        {%{st | last_sent: st.items}, send}
    end
  end

  # ---- the meter ---------------------------------------------------------------

  @doc "Record one model call: the meter's numbers, and that the request was accepted."
  def observe(st, model, u) do
    calls = st.meta["calls"] + 1
    st = %{st | meta: Map.put(st.meta, "calls", calls), last_accepted: st.last_sent, since: [], accepted: true, edit_in_flight: false, dirty: true}
    p = u[:prompt_tokens] || 0
    c = u[:completion_tokens] || 0
    cr = u[:cache_read_tokens] || 0
    cw = u[:cache_write_tokens] || 0

    if p + c + cr + cw == 0 do
      st
    else
      ctx = p + cw
      ctx = if st.style == "anthropic", do: ctx + cr, else: ctx

      mu = %{
        model: model,
        context_tokens: ctx,
        prompt_tokens: p,
        completion_tokens: c,
        cache_read_tokens: cr,
        cache_write_tokens: cw,
        cache_hit_share: if(ctx > 0, do: cr / ctx, else: 0.0),
        turn: calls,
        line: ""
      }

      meta = st.meta |> Map.update!("in", &(&1 + ctx)) |> Map.update!("cached", &(&1 + cr)) |> Map.update!("out", &(&1 + c))

      meta =
        case st.cfg.cost do
          nil ->
            Map.put(meta, "costKnown", false)

          f ->
            case f.(mu) do
              {:ok, usd} when is_number(usd) ->
                if meta["costKnown"], do: Map.update!(meta, "cost", &(&1 + usd)), else: Map.put(meta, "costKnown", false)

              _ ->
                Map.put(meta, "costKnown", false)
            end
        end

      st = %{st | meta: meta}
      mu = if st.cfg.no_meter, do: mu, else: %{mu | line: meter_line(st, ctx)}
      st = %{st | pending: mu}
      if st.cfg.on_meter, do: emit(st, {:meter, mu}), else: st
    end
  end

  @doc "SPEC 8D's meter note."
  def meter_line(st, ctx_tokens) do
    m = st.meta
    b = "[harness] turn #{m["calls"]} | context #{Fmt.thousands(ctx_tokens)}"
    b = if (w = st.cfg.context_window) && w > 0, do: b <> " / " <> Fmt.thousands(w), else: b

    b =
      b <>
        " tokens | total in #{Fmt.thousands(m["in"])} (cached #{Fmt.thousands(m["cached"])}) out #{Fmt.thousands(m["out"])}"

    b = if m["costKnown"], do: b <> " | $" <> Fmt.fixed(m["cost"], 2), else: b
    b <> " | " <> Fmt.fixed(minutes(st.cfg.clock.() - st.start), 1) <> " min elapsed"
  end

  # Go's Duration.Minutes(): whole minutes plus the remaining nanoseconds / 6e10
  defp minutes(ms) do
    ns = ms * 1_000_000
    div(ns, 60_000_000_000) + rem(ns, 60_000_000_000) / 6.0e10
  end

  # ---- bash output files -----------------------------------------------------

  @doc "Keep one bash call's full output under outputs/; returns `{st, path | \"\"}`."
  def save_output(st, out) do
    turn = st.meta["calls"]
    {st, k} = if st.bash_turn != turn, do: {%{st | bash_turn: turn, bash_k: 1}, 1}, else: {%{st | bash_k: st.bash_k + 1}, st.bash_k + 1}
    dir = Path.join(st.dir, "outputs")

    path =
      with :ok <- File.mkdir_p(dir),
           p = Path.join(dir, "t" <> String.pad_leading(Integer.to_string(turn), 3, "0") <> "_c#{k}.txt"),
           :ok <- File.write(p, out) do
        File.chmod(p, 0o600)
        p
      else
        _ -> ""
      end

    {st, path}
  end
end

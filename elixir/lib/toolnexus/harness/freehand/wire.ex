defmodule Toolnexus.Harness.Freehand.Wire do
  @moduledoc false
  # Conversion between the loop's messages (openai or anthropic canonical shapes) and transcript
  # items, both ways (SPEC 8D). Messages are string-key maps; attachments are §1B part maps.

  alias Toolnexus.{ContentPart}
  alias Toolnexus.Harness.Freehand.{Attach, Items}

  defp maps(l) when is_list(l), do: Enum.filter(l, &is_map/1)
  defp maps(_), do: []

  defp str(m, k) do
    case Map.get(m, k) do
      s when is_binary(s) -> s
      _ -> ""
    end
  end

  # A §1B part list in any of its in-memory shapes, or :error.
  defp content_parts(l) when is_list(l) and l != [] do
    parts =
      Enum.map(l, fn
        %ContentPart{} = p -> ContentPart.to_map(p)
        %{"type" => t} = m when t in ["text", "image", "file", "audio"] -> part_from_map(m)
        _ -> :error
      end)

    if :error in parts, do: :error, else: {:ok, parts}
  end

  defp content_parts(_), do: :error

  # a §1B part, or an anthropic image block, as a part map
  defp part_from_map(%{"type" => "text"} = m), do: %{"type" => "text", "text" => str(m, "text")}

  defp part_from_map(%{"type" => t} = m) do
    base = %{"type" => t, "mimeType" => str(m, "mimeType"), "data" => str(m, "data"), "url" => str(m, "url"), "name" => str(m, "name")}

    case m["source"] do
      %{} = src -> %{base | "data" => str(src, "data"), "mimeType" => str(src, "media_type")}
      _ -> base
    end
  end

  def has_tool_result?(m),
    do: Enum.any?(maps(m["content"]), &(not is_struct(&1) and &1["type"] == "tool_result"))

  @doc "Items for the loop messages `msgs`, and the user attachments stored on the way."
  def from_wire(st, msgs) do
    {items, attached} =
      Enum.reduce(msgs, {[], []}, fn
        %{"role" => "system"}, acc ->
          acc

        %{"role" => "user"} = m, {items, att} ->
          if has_tool_result?(m) do
            {new, text} =
              Enum.reduce(maps(m["content"]), {[], []}, fn b, {n, t} ->
                case b["type"] do
                  "tool_result" ->
                    it = Items.item("tool", [{"call", str(b, "tool_use_id")}, {"parts", result_parts(st, b["content"], b["parts"])}])
                    {n ++ [it], t}

                  "text" ->
                    {n, t ++ [Items.text_part(str(b, "text"))]}

                  _ ->
                    {n, t}
                end
              end)

            tail = if text != [], do: [Items.item("user", [{"parts", text}])], else: []
            {items ++ new ++ tail, att}
          else
            parts = user_parts(st, m["content"])
            {items ++ [Items.item("user", [{"parts", parts}])], att ++ Enum.filter(parts, &((&1["blob"] || "") != ""))}
          end

        %{"role" => r} = m, {items, att} when r in ["assistant", "model"] ->
          {items ++ [assistant_item(m)], att}

        %{"role" => "tool"} = m, {items, att} ->
          it = Items.item("tool", [{"call", str(m, "tool_call_id")}, {"parts", result_parts(st, m["content"], m["parts"])}])
          {items ++ [it], att}

        _, acc ->
          acc
      end)

    {items, attached}
  end

  defp user_parts(_st, s) when is_binary(s), do: [Items.text_part(s)]

  defp user_parts(st, content) do
    case content_parts(content) do
      {:ok, cps} ->
        Enum.map(cps, &Attach.store_part(st, &1))

      :error ->
        out = for b <- maps(content), is_binary(b["text"]), do: Items.text_part(b["text"])
        if out == [], do: [Items.text_part(inspect_text(content))], else: out
    end
  end

  defp inspect_text(nil), do: "<nil>"
  defp inspect_text(v), do: to_string_any(v)
  defp to_string_any(v) when is_binary(v), do: v
  defp to_string_any(v), do: inspect(v)

  defp result_parts(st, content, parts) do
    out =
      case content do
        s when is_binary(s) ->
          [Items.text_part(s)]

        c ->
          case content_parts(c) do
            {:ok, cps} -> Enum.map(cps, &Attach.store_part(st, &1))
            :error -> for b <- maps(c), is_binary(b["text"]), do: Items.text_part(b["text"])
          end
      end

    out =
      case content_parts(parts) do
        {:ok, cps} -> out ++ Enum.map(cps, &Attach.store_part(st, &1))
        :error -> out
      end

    if out == [], do: [Items.text_part("")], else: out
  end

  defp assistant_item(m) do
    {parts, calls} =
      case m["content"] do
        s when is_binary(s) ->
          {if(s != "", do: [Items.text_part(s)], else: []), []}

        c ->
          Enum.reduce(maps(c), {[], []}, fn b, {p, cl} ->
            case b["type"] do
              "text" ->
                t = str(b, "text")
                {if(t != "", do: p ++ [Items.text_part(t)], else: p), cl}

              "tool_use" ->
                args = if is_map(b["input"]), do: b["input"], else: %{}
                {p, cl ++ [%{"id" => str(b, "id"), "name" => str(b, "name"), "args" => args}]}

              _ ->
                {p, cl}
            end
          end)
      end

    calls =
      calls ++
        for tc <- maps(m["tool_calls"]) do
          fn_ = if is_map(tc["function"]), do: tc["function"], else: %{}

          args =
            case fn_["arguments"] do
              a when is_binary(a) ->
                if String.trim(a) == "" do
                  %{}
                else
                  case Jason.decode(a) do
                    {:ok, %{} = d} -> d
                    _ -> %{"_raw" => a}
                  end
                end

              %{} = a ->
                a

              _ ->
                %{}
            end

          %{"id" => str(tc, "id"), "name" => str(fn_, "name"), "args" => args}
        end

    Items.item("assistant", [{"parts", parts}, {"calls", calls}])
  end

  defp join_text(parts) do
    parts |> Enum.filter(&(&1["type"] == "text")) |> Enum.map_join("\n", &(&1["text"] || ""))
  end

  @doc "The request messages for the style from the transcript items (and the leading system message for openai)."
  def render(st) do
    sys = if st.sys != nil and st.style != "anthropic", do: [st.sys], else: []
    sys ++ render_items(st, st.items, %{}, [])
  end

  defp render_items(_st, [], _names, acc), do: Enum.reverse(acc)

  defp render_items(st, [it | rest], names, acc) do
    anthropic = st.style == "anthropic"

    case it["role"] do
      "user" ->
        render_items(st, rest, names, [%{"role" => "user", "content" => user_content(st, Items.parts(it))} | acc])

      "note" ->
        {more, rest2} = Enum.split_while(rest, &(&1["role"] == "note"))
        text = Enum.map_join([it | more], "\n", &(&1["text"] || ""))
        render_items(st, rest2, names, [%{"role" => "user", "content" => text} | acc])

      "assistant" ->
        names = Enum.reduce(Items.calls(it), names, fn c, n -> Map.put(n, c["id"], c["name"]) end)

        cond do
          anthropic ->
            t = join_text(Items.parts(it))
            blocks = if t != "", do: [%{"type" => "text", "text" => t}], else: []

            blocks =
              blocks ++
                for c <- Items.calls(it),
                    do: %{"type" => "tool_use", "id" => c["id"], "name" => c["name"], "input" => c["args"] || %{}}

            if blocks == [],
              do: render_items(st, rest, names, acc),
              else: render_items(st, rest, names, [%{"role" => "assistant", "content" => blocks} | acc])

          true ->
            msg = %{"role" => "assistant", "content" => join_text(Items.parts(it))}

            msg =
              case Items.calls(it) do
                [] ->
                  msg

                calls ->
                  Map.put(
                    msg,
                    "tool_calls",
                    for c <- calls do
                      %{
                        "id" => c["id"],
                        "type" => "function",
                        "function" => %{"name" => c["name"], "arguments" => Jason.encode!(c["args"] || %{})}
                      }
                    end
                  )
              end

            render_items(st, rest, names, [msg | acc])
        end

      "tool" ->
        if anthropic do
          {more, rest2} = Enum.split_while(rest, &(&1["role"] == "tool"))

          blocks =
            for t <- [it | more] do
              {text, atts} = result_content(st, Items.parts(t))
              b = %{"type" => "tool_result", "tool_use_id" => t["call"] || "", "content" => text}
              if atts != [], do: Map.put(b, "parts", atts), else: b
            end

          render_items(st, rest2, names, [%{"role" => "user", "content" => blocks} | acc])
        else
          {text, atts} = result_content(st, Items.parts(it))
          msg = %{"role" => "tool", "tool_call_id" => it["call"] || "", "content" => text}

          msg =
            if atts != [],
              do: msg |> Map.put("parts", atts) |> Map.put("name", Map.get(names, it["call"], "")),
              else: msg

          render_items(st, rest, names, [msg | acc])
        end

      _ ->
        render_items(st, rest, names, acc)
    end
  end

  defp user_content(st, [%{"type" => "text"} = p]) when true do
    _ = st
    p["text"] || ""
  end

  defp user_content(st, parts) do
    case Enum.map(parts, &render_part(st, &1)) do
      [] -> ""
      out -> out
    end
  end

  defp result_content(st, parts) do
    {texts, atts} =
      Enum.reduce(parts, {[], []}, fn p, {t, a} ->
        cp = render_part(st, p)
        if cp["type"] == "text", do: {t ++ [cp["text"] || ""], a}, else: {t, a ++ [cp]}
      end)

    {Enum.join(texts, "\n"), atts}
  end

  @doc "A transcript part as a §1B part the style can carry, or a text note naming its file."
  def render_part(st, p) do
    type = p["type"] || ""
    blob = p["blob"] || ""
    url = p["url"] || ""

    cond do
      type == "text" ->
        txt(p["text"] || "")

      blob != "" ->
        case Attach.read_blob(st.dir, blob) do
          {:ok, data} ->
            cp = clean(%{"type" => type, "mimeType" => p["mimeType"], "data" => Base.encode64(data), "name" => p["name"]})

            if ContentPart.supported?(cp, st.style),
              do: cp,
              else: txt("[#{type} attached: blobs/#{blob} #{p["mimeType"] || ""} #{p["bytes"] || 0} bytes; open it from bash]")

          {:error, _} ->
            txt("[#{type} missing: blobs/#{blob}]")
        end

      Attach.remote_url?(url) ->
        cp = clean(%{"type" => type, "mimeType" => p["mimeType"], "url" => url, "name" => p["name"]})
        if ContentPart.supported?(cp, st.style), do: cp, else: txt("[#{type} attached: #{url}]")

      url != "" ->
        txt("[image not attached: not loaded]")

      true ->
        txt("")
    end
  end

  defp txt(""), do: %{"type" => "text"}
  defp txt(s), do: %{"type" => "text", "text" => s}

  defp clean(m), do: m |> Enum.reject(fn {_, v} -> v in [nil, ""] end) |> Map.new()
end

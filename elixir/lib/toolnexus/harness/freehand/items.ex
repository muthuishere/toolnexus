defmodule Toolnexus.Harness.Freehand.Items do
  @moduledoc false
  # The transcript.json item model (SPEC 8D): items are plain string-key maps with Go's omitempty
  # rules (an empty text, list or zero byte count is left out), validated before a model edit is
  # adopted.

  alias Toolnexus.Harness.Freehand.Fmt

  @part_str ~w(type text mimeType name blob url)
  @item_str ~w(id role call text)

  @doc "A part map: `type` always; the other fields only when non-empty."
  def part(type, fields \\ []) do
    Enum.reduce(fields, %{"type" => type}, fn {k, v}, acc ->
      if v in [nil, "", 0], do: acc, else: Map.put(acc, k, v)
    end)
  end

  def text_part(text), do: part("text", [{"text", text}])

  @doc "An item map: `id` and `role` always, the rest only when non-empty."
  def item(role, fields \\ []) do
    Enum.reduce(fields, %{"id" => "", "role" => role}, fn {k, v}, acc ->
      if v in [nil, "", []], do: acc, else: Map.put(acc, k, v)
    end)
  end

  def id(it), do: it["id"] || ""
  def role(it), do: it["role"] || ""
  def parts(it), do: it["parts"] || []
  def calls(it), do: it["calls"] || []

  # ---- strict decode of an edited file -------------------------------------

  @doc """
  Decode the `items` list of an edited transcript into normalized items, or `{:error, detail}`
  when an item is not a valid object (the analogue of Go's json type errors). Unknown fields are
  dropped.
  """
  @spec normalize([term()]) :: {:ok, [map()]} | {:error, String.t()}
  def normalize(list) when is_list(list) do
    Enum.reduce_while(list, {:ok, []}, fn raw, {:ok, acc} ->
      case norm_item(raw) do
        {:ok, it} -> {:cont, {:ok, [it | acc]}}
        {:error, d} -> {:halt, {:error, d}}
      end
    end)
    |> case do
      {:ok, acc} -> {:ok, Enum.reverse(acc)}
      e -> e
    end
  end

  defp norm_item(m) when is_map(m) do
    with {:ok, strs} <- strings(m, @item_str, "Item"),
         {:ok, parts} <- list_of(m["parts"], &norm_part/1, "Item.parts"),
         {:ok, calls} <- list_of(m["calls"], &norm_call/1, "Item.calls") do
      it = %{"id" => strs["id"] || "", "role" => strs["role"] || ""}
      it = if parts != [], do: Map.put(it, "parts", parts), else: it
      it = if calls != [], do: Map.put(it, "calls", calls), else: it
      it = if (strs["call"] || "") != "", do: Map.put(it, "call", strs["call"]), else: it
      it = if (strs["text"] || "") != "", do: Map.put(it, "text", strs["text"]), else: it
      {:ok, it}
    end
  end

  defp norm_item(other), do: {:error, "json: cannot unmarshal #{kind(other)} into Go value of type freehand.Item"}

  defp norm_part(m) when is_map(m) do
    with {:ok, strs} <- strings(m, @part_str, "Part"),
         {:ok, bytes} <- int_field(m["bytes"]) do
      p = part(strs["type"] || "", Enum.map(~w(text mimeType name blob url), &{&1, strs[&1]}) ++ [{"bytes", bytes}])
      {:ok, p}
    end
  end

  defp norm_part(other), do: {:error, "json: cannot unmarshal #{kind(other)} into Go value of type freehand.Part"}

  defp norm_call(m) when is_map(m) do
    with {:ok, strs} <- strings(m, ["id", "name"], "Call"),
         {:ok, args} <- args_field(m["args"]) do
      {:ok, %{"id" => strs["id"] || "", "name" => strs["name"] || "", "args" => args}}
    end
  end

  defp norm_call(other), do: {:error, "json: cannot unmarshal #{kind(other)} into Go value of type freehand.Call"}

  defp strings(m, keys, struct) do
    Enum.reduce_while(keys, {:ok, %{}}, fn k, {:ok, acc} ->
      case Map.get(m, k) do
        nil -> {:cont, {:ok, acc}}
        s when is_binary(s) -> {:cont, {:ok, Map.put(acc, k, s)}}
        v -> {:halt, {:error, "json: cannot unmarshal #{kind(v)} into Go struct field #{struct}.#{k} of type string"}}
      end
    end)
  end

  defp list_of(nil, _f, _l), do: {:ok, []}

  defp list_of(l, f, _label) when is_list(l) do
    Enum.reduce_while(l, {:ok, []}, fn e, {:ok, acc} ->
      case f.(e) do
        {:ok, v} -> {:cont, {:ok, [v | acc]}}
        {:error, d} -> {:halt, {:error, d}}
      end
    end)
    |> case do
      {:ok, acc} -> {:ok, Enum.reverse(acc)}
      e -> e
    end
  end

  defp list_of(v, _f, label), do: {:error, "json: cannot unmarshal #{kind(v)} into Go struct field #{label} of type array"}

  defp int_field(nil), do: {:ok, 0}
  defp int_field(n) when is_integer(n), do: {:ok, n}
  defp int_field(n) when is_float(n) and n == trunc(n), do: {:ok, trunc(n)}
  defp int_field(v), do: {:error, "json: cannot unmarshal #{kind(v)} into Go struct field Part.bytes of type int64"}

  defp args_field(nil), do: {:ok, nil}
  defp args_field(m) when is_map(m), do: {:ok, m}
  defp args_field(v), do: {:error, "json: cannot unmarshal #{kind(v)} into Go struct field Call.args of type map[string]interface {}"}

  defp kind(v) when is_binary(v), do: "string"
  defp kind(v) when is_number(v), do: "number"
  defp kind(v) when is_boolean(v), do: "bool"
  defp kind(v) when is_list(v), do: "array"
  defp kind(v) when is_map(v), do: "object"
  defp kind(_), do: "value"

  # ---- validation (SPEC 8D: the shape the file must have) --------------------

  @doc "Check the shape the file must have; `{:ok, items}` or `{:error, reason}`."
  @spec validate([map()]) :: {:ok, [map()]} | {:error, String.t()}
  def validate([]), do: {:error, "no items"}

  def validate([first | _] = items) do
    if role(first) != "user" do
      {:error, "the first item is not a user item"}
    else
      case walk(items, 1, %{}, MapSet.new()) do
        :ok -> {:ok, items}
        {:error, _} = e -> e
      end
    end
  end

  defp walk([], _i, open, _seen) do
    if map_size(open) > 0, do: {:error, "call #{first_key(open)} has no tool result"}, else: :ok
  end

  defp walk([it | rest], i, open, seen) do
    label = if id(it) == "", do: "#" <> Integer.to_string(i), else: id(it)

    case role(it) do
      r when r in ["user", "note"] ->
        walk(rest, i + 1, open, seen)

      "assistant" ->
        if map_size(open) > 0 do
          {:error, "call #{first_key(open)} has no tool result"}
        else
          case add_calls(calls(it), label, open, seen) do
            {:ok, o, s} -> walk(rest, i + 1, o, s)
            {:error, _} = e -> e
          end
        end

      "tool" ->
        call = it["call"] || ""

        cond do
          Map.has_key?(open, call) ->
            walk(rest, i + 1, Map.delete(open, call), seen)

          MapSet.member?(seen, call) ->
            {:error,
             "call #{call} has more than one tool result, or its result does not follow the assistant item that made it"}

          true ->
            {:error, "tool result #{label} answers no call"}
        end

      other ->
        {:error, "item #{label} has unknown role #{Fmt.quote_go(other)}"}
    end
  end

  defp add_calls([], _label, open, seen), do: {:ok, open, seen}

  defp add_calls([c | rest], label, open, seen) do
    cid = c["id"] || ""

    cond do
      cid == "" or (c["name"] || "") == "" -> {:error, "item #{label} has a call without an id or name"}
      MapSet.member?(seen, cid) -> {:error, "call id #{cid} is used twice"}
      true -> add_calls(rest, label, Map.put(open, cid, true), MapSet.put(seen, cid))
    end
  end

  defp first_key(m), do: m |> Map.keys() |> Enum.min()
end

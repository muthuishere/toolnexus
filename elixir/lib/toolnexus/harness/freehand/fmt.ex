defmodule Toolnexus.Harness.Freehand.Fmt do
  @moduledoc false
  # Number and JSON formatting that must match the Go reference byte for byte (SPEC 8D).

  import Bitwise

  @doc """
  `printf("%.<d>f", f)`: the EXACT binary value of `f` rounded to `d` decimals, an exact tie going
  to the even digit (0.25 -> "0.2", 0.125 with 2 decimals -> "0.12"). Erlang/JS formatters round
  ties differently, so it is done on the integer mantissa.
  """
  @spec fixed(number(), non_neg_integer()) :: String.t()
  def fixed(f, d) when is_number(f) and d >= 0 do
    f = f * 1.0
    <<sign::1, ex::11, frac::52>> = <<f::float-64>>
    {m, e2} = if ex == 0, do: {frac, -1074}, else: {1 <<< 52 ||| frac, ex - 1075}
    scale = pow10(d)

    q =
      if e2 >= 0 do
        m * scale * (1 <<< e2)
      else
        num = m * scale
        den = 1 <<< -e2
        {q, r} = {div(num, den), rem(num, den)}
        twice = 2 * r

        cond do
          twice > den -> q + 1
          twice < den -> q
          rem(q, 2) == 0 -> q
          true -> q + 1
        end
      end

    int = div(q, scale)
    sign_s = if sign == 1, do: "-", else: ""

    if d == 0 do
      sign_s <> Integer.to_string(int)
    else
      frac_s = q |> rem(scale) |> Integer.to_string() |> String.pad_leading(d, "0")
      sign_s <> Integer.to_string(int) <> "." <> frac_s
    end
  end

  defp pow10(0), do: 1
  defp pow10(n), do: 10 * pow10(n - 1)

  @doc "1234567 -> \"1,234,567\"."
  @spec thousands(integer()) :: String.t()
  def thousands(n) when is_integer(n) do
    s = Integer.to_string(abs(n))

    out =
      s
      |> String.reverse()
      |> String.graphemes()
      |> Enum.chunk_every(3)
      |> Enum.map_join(",", &Enum.join/1)
      |> String.reverse()

    if n < 0, do: "-" <> out, else: out
  end

  @doc "Compact JSON with keys sorted by byte and no HTML escaping (Go's encoder with SetEscapeHTML(false))."
  @spec canon(term()) :: String.t()
  def canon(nil), do: "null"
  def canon(true), do: "true"
  def canon(false), do: "false"
  def canon(n) when is_integer(n), do: Integer.to_string(n)
  def canon(f) when is_float(f), do: Jason.encode!(f)

  def canon(s) when is_binary(s) do
    s |> Jason.encode!() |> String.replace("\u2028", "\\u2028") |> String.replace("\u2029", "\\u2029")
  end

  def canon(a) when is_atom(a), do: canon(Atom.to_string(a))
  def canon(l) when is_list(l), do: "[" <> Enum.map_join(l, ",", &canon/1) <> "]"

  def canon(m) when is_map(m) do
    body =
      m
      |> Enum.map(fn {k, v} -> {to_string(k), v} end)
      |> Enum.sort_by(&elem(&1, 0))
      |> Enum.map_join(",", fn {k, v} -> canon(k) <> ":" <> canon(v) end)

    "{" <> body <> "}"
  end

  @doc "A Go %q-style quoted string (plain ASCII roles are what the fixtures pin)."
  @spec quote_go(String.t()) :: String.t()
  def quote_go(s) do
    inner =
      s
      |> String.replace("\\", "\\\\")
      |> String.replace("\"", "\\\"")
      |> String.replace("\n", "\\n")
      |> String.replace("\t", "\\t")
      |> String.replace("\r", "\\r")

    "\"" <> inner <> "\""
  end

  @doc "A JSON decoder error's text, with no parentheses (the notes that carry it end with one)."
  def json_detail(e), do: e |> Exception.message() |> String.replace("(", "[") |> String.replace(")", "]")

  @doc "Elapsed seconds as printf %.1f does it."
  def seconds_1(elapsed_us), do: fixed(elapsed_us / 1_000_000, 1)
end

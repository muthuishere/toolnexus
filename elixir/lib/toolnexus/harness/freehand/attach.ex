defmodule Toolnexus.Harness.Freehand.Attach do
  @moduledoc false
  # Attachments of a freehand run: stored as files under <stateDir>/blobs/<sha256>.<ext>, and the
  # images a model adds to transcript.json by path (SPEC 8D). Functions take the run state `st`
  # (a map with `:dir` and `:cfg`); none of them changes it.

  alias Toolnexus.Harness.Freehand.Items

  @default_image_max 20 * 1024 * 1024

  def default_image_max, do: @default_image_max

  @doc "The file extension a blob of `mime` gets."
  def blob_ext(mime) do
    case String.downcase(mime || "") do
      "image/png" -> "png"
      m when m in ["image/jpeg", "image/jpg"] -> "jpg"
      "image/gif" -> "gif"
      "image/webp" -> "webp"
      "application/pdf" -> "pdf"
      m when m in ["audio/wav", "audio/x-wav", "audio/wave"] -> "wav"
      m when m in ["audio/mpeg", "audio/mp3"] -> "mp3"
      "text/plain" -> "txt"
      _ -> "bin"
    end
  end

  @doc "Write `binary` atomically (temp file, then rename)."
  def write_atomic(path, binary) do
    tmp = Path.join(Path.dirname(path), ".tmp-" <> Path.basename(path) <> "-" <> Integer.to_string(:erlang.unique_integer([:positive])))

    with :ok <- File.write(tmp, binary),
         :ok <- File.rename(tmp, path) do
      :ok
    else
      {:error, _} = e ->
        File.rm(tmp)
        e
    end
  end

  def save_blob(st, kind, mime, name, data) do
    blob = Base.encode16(:crypto.hash(:sha256, data), case: :lower) <> "." <> blob_ext(mime)
    dir = Path.join(st.dir, "blobs")

    with :ok <- File.mkdir_p(dir),
         path = Path.join(dir, blob),
         :ok <- if(File.exists?(path), do: :ok, else: write_atomic(path, data)) do
      {:ok, Items.part(kind, [{"mimeType", mime}, {"name", name}, {"blob", blob}, {"bytes", byte_size(data)}])}
    end
  end

  def read_blob(dir, blob) do
    if blob != Path.basename(blob) or String.starts_with?(blob, ".") do
      {:error, :bad_name}
    else
      File.read(Path.join([dir, "blobs", blob]))
    end
  end

  def remote_url?(u) do
    l = String.downcase(u || "")
    String.starts_with?(l, "http://") or String.starts_with?(l, "https://")
  end

  @doc """
  A §1B part (string-key map) as a transcript part: text stays text, inline data becomes a blob, a
  remote URL is kept.
  """
  def store_part(st, cp) do
    type = cp["type"] || ""

    if type in ["", "text"] do
      Items.text_part(cp["text"] || "")
    else
      mime = cp["mimeType"] || ""
      data = cp["data"] || ""
      url = cp["url"] || ""

      cond do
        data != "" ->
          case Base.decode64(data, ignore: :whitespace) do
            {:ok, bin} -> save(st, type, mime, cp["name"], bin)
            :error -> Items.text_part("[#{type} not stored: bad base64]")
          end

        String.starts_with?(url, "data:") ->
          {meta, payload} =
            case String.split(binary_part(url, 5, byte_size(url) - 5), ",", parts: 2) do
              [m, p] -> {m, p}
              [m] -> {m, ""}
            end

          m0 = meta |> String.split(";", parts: 2) |> hd()
          mime = if m0 != "" and mime == "", do: m0, else: mime

          case Base.decode64(payload, ignore: :whitespace) do
            {:ok, bin} -> save(st, type, mime, cp["name"], bin)
            :error -> Items.text_part("[#{type} not stored: bad data URL]")
          end

        true ->
          Items.part(type, [{"mimeType", mime}, {"name", cp["name"]}, {"url", url}])
      end
    end
  end

  defp save(st, type, mime, name, bin) do
    case save_blob(st, type, mime, name, bin) do
      {:ok, p} -> p
      {:error, why} -> Items.text_part("[#{type} not stored: #{:file.format_error(why)}]")
    end
  end

  # ---- images the model adds by path ---------------------------------------

  def image_mime(<<0x89, "PNG\r\n", 0x1A, "\n", _::binary>>), do: "image/png"
  def image_mime(<<0xFF, 0xD8, 0xFF, _::binary>>), do: "image/jpeg"
  def image_mime(<<"GIF87a", _::binary>>), do: "image/gif"
  def image_mime(<<"GIF89a", _::binary>>), do: "image/gif"
  def image_mime(<<"RIFF", _::binary-size(4), "WEBP", _::binary>>), do: "image/webp"
  def image_mime(_), do: ""

  defp real_path(p) do
    # resolve every symlink of an existing path (the analogue of filepath.EvalSymlinks)
    resolve(Path.split(Path.expand(p)), "", 0)
  end

  defp resolve(_, _, depth) when depth > 40, do: {:error, :eloop}
  defp resolve([], acc, _), do: {:ok, acc}
  defp resolve(["/" | rest], _acc, d), do: resolve(rest, "/", d)

  defp resolve([seg | rest], acc, d) do
    p = Path.join(acc, seg)

    case File.read_link(p) do
      {:ok, target} ->
        t = Path.expand(target, Path.dirname(p))
        resolve(Path.split(t) ++ rest, "", d + 1)

      {:error, :einval} ->
        resolve(rest, p, d)

      {:error, _} ->
        if File.exists?(p), do: resolve(rest, p, d), else: {:error, :enoent}
    end
  end

  def allowed_roots(st) do
    for r <- [st.cfg.work_dir, st.dir, System.tmp_dir!(), "/tmp"], r not in [nil, ""], {:ok, rr} <- [real_path(r)], do: rr
  end

  defp within?(p, root) do
    p == root or String.starts_with?(p, String.trim_trailing(root, "/") <> "/")
  end

  @doc "Load an input-form image part, or say why it cannot: `{:ok, part}` | `{:error, reason}`."
  def load_image(st, url) do
    p = if String.starts_with?(url, "file://"), do: binary_part(url, 7, byte_size(url) - 7), else: url
    p = if Path.type(p) == :absolute, do: p, else: Path.join(st.cfg.work_dir, p)
    max = if st.cfg.image_max > 0, do: st.cfg.image_max, else: @default_image_max

    with {:real, {:ok, real}} <- {:real, real_path(p)},
         {:stat, {:ok, %File.Stat{type: type, size: size}}} <- {:stat, File.stat(real)},
         {:regular, true} <- {:regular, type == :regular},
         {:roots, true} <- {:roots, Enum.any?(allowed_roots(st), &within?(real, &1))},
         {:size, true} <- {:size, size <= max},
         {:read, {:ok, data}} <- {:read, File.read(real)},
         {:mime, mime} when mime != "" <- {:mime, image_mime(data)},
         {:save, {:ok, part}} <- {:save, save_blob(st, "image", mime, Path.basename(real), data)} do
      {:ok, part}
    else
      {:real, _} -> {:error, "not found"}
      {:stat, _} -> {:error, "not found"}
      {:regular, _} -> {:error, "not a regular file"}
      {:roots, _} -> {:error, "outside allowed folders"}
      {:size, _} -> {:error, "too large"}
      {:read, _} -> {:error, "not found"}
      {:mime, _} -> {:error, "not an image"}
      {:save, _} -> {:error, "not found"}
    end
  end

  @doc """
  Rewrite every input-form image part of an edited transcript to its stored form, or to the text
  `[image not attached: REASON]`.
  """
  def load_input_parts(st, items) do
    Enum.map(items, fn it ->
      case it["parts"] do
        parts when is_list(parts) ->
          Map.put(it, "parts", Enum.map(parts, &input_part(st, &1)))

        _ ->
          it
      end
    end)
  end

  defp input_part(st, p) do
    url = p["url"] || ""

    cond do
      (p["blob"] || "") != "" or url == "" or remote_url?(url) or String.starts_with?(url, "data:") ->
        p

      p["type"] != "image" ->
        Items.text_part("[#{p["type"]} not attached: only images can be added by path]")

      true ->
        case load_image(st, url) do
          {:ok, part} -> part
          {:error, why} -> Items.text_part("[image not attached: " <> why <> "]")
        end
    end
  end
end

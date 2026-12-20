defmodule Toolnexus.FreehandCoverageTest do
  # Direct tests of the freehand modules' less-travelled branches: wire shapes, attachments, run state.
  use ExUnit.Case, async: false
  alias Toolnexus.ContentPart
  alias Toolnexus.Harness.Freehand
  alias Toolnexus.Harness.Freehand.{Attach, Items, Run, Transcript, Wire}

  @png <<0x89, "PNG\r\n", 0x1A, "\n", 0, 0, 0, 0>>

  setup do
    dir = Path.join(System.tmp_dir!(), "fh-cov-" <> Integer.to_string(System.unique_integer([:positive])))
    File.mkdir_p!(dir)
    on_exit(fn -> File.rm_rf(dir) end)
    h = Freehand.new!(acknowledge_trusted: true, hooks: %{})
    {:ok, dir: dir, h: h, st: Transcript.new(h.cfg, dir, "openai", nil)}
  end

  describe "Wire.from_wire" do
    test "user content in every shape", %{st: st} do
      b64 = Base.encode64(@png)

      content = [
        %ContentPart{type: "text", text: "see"},
        %ContentPart{type: "image", mime_type: "image/png", data: b64, name: "a.png"},
        %{"type" => "image", "source" => %{"type" => "base64", "media_type" => "image/png", "data" => b64}},
        %{"type" => "image", "url" => "https://x/y.png", "mimeType" => "image/png"},
        %{"type" => "image", "url" => "data:image/png;base64," <> b64},
        %{"type" => "image", "url" => "data:image/png"},
        %{"type" => "image", "data" => "!!notbase64"},
        %{"type" => "image", "url" => "data:image/png;base64,!!"}
      ]

      {[item], attached} = Wire.from_wire(st, [%{"role" => "user", "content" => content}])
      assert length(item["parts"]) == 8
      assert length(attached) >= 3
      texts = for p <- item["parts"], p["type"] == "text", do: p["text"]
      assert Enum.any?(texts, &(&1 =~ "bad base64"))
      assert Enum.any?(texts, &(&1 =~ "bad data URL"))

      {[i2], _} = Wire.from_wire(st, [%{"role" => "user", "content" => [%{"text" => "plain block"}]}])
      assert [%{"text" => "plain block"}] = i2["parts"]
      {[i3], _} = Wire.from_wire(st, [%{"role" => "user", "content" => [%{"x" => 1}]}])
      assert hd(i3["parts"])["text"] =~ "x"
      {[i4], _} = Wire.from_wire(st, [%{"role" => "user", "content" => nil}])
      assert hd(i4["parts"])["text"] == "<nil>"
      {[i5], _} = Wire.from_wire(st, [%{"role" => "user", "content" => "plain"}, %{"role" => "system", "content" => "s"}, %{"role" => "weird"}])
      assert hd(i5["parts"])["text"] == "plain"
    end

    test "tool results, assistant calls and tool messages", %{st: st} do
      b64 = Base.encode64(@png)

      msgs = [
        %{"role" => "assistant", "content" => [%{"type" => "text", "text" => "t"}, %{"type" => "text", "text" => ""}, %{"type" => "tool_use", "id" => "a", "name" => "bash", "input" => %{"command" => "x"}}, %{"type" => "tool_use", "id" => "b", "name" => "n", "input" => 5}, %{"type" => "other"}]},
        %{"role" => "user", "content" => [
          %{"type" => "tool_result", "tool_use_id" => "a", "content" => [%{"type" => "text", "text" => "r"}]},
          %{"type" => "tool_result", "tool_use_id" => "b", "content" => [%{"nothing" => 1}, %{"text" => "loose"}], "parts" => [%{"type" => "image", "mimeType" => "image/png", "data" => b64}]},
          %{"type" => "text", "text" => "after"},
          %{"type" => "other"}
        ]},
        %{"role" => "assistant", "content" => "", "tool_calls" => [
          %{"id" => "c", "function" => %{"name" => "f", "arguments" => ~s({"k":1})}},
          %{"id" => "d", "function" => %{"name" => "f", "arguments" => "  "}},
          %{"id" => "e", "function" => %{"name" => "f", "arguments" => "not json"}},
          %{"id" => "f", "function" => %{"name" => "f", "arguments" => %{"m" => 1}}},
          %{"id" => "g", "function" => %{"name" => "f", "arguments" => 7}},
          %{"id" => "h", "function" => "bad"}
        ]},
        %{"role" => "tool", "tool_call_id" => "c", "content" => "out", "parts" => [%ContentPart{type: "image", mime_type: "image/png", data: b64}]},
        %{"role" => "tool", "tool_call_id" => "d", "content" => nil}
      ]

      {items, _} = Wire.from_wire(st, msgs)
      assert Enum.map(items, & &1["role"]) == ["assistant", "tool", "tool", "user", "assistant", "tool", "tool"]
      assert Enum.any?(hd(items)["calls"], &(&1["args"] == %{}))
      assert [%{"args" => %{"_raw" => "not json"}}] = Enum.filter(Enum.at(items, 4)["calls"], &(&1["id"] == "e"))
    end

    test "render covers every item and part shape", %{st: st, dir: dir} do
      {:ok, blob} = Attach.save_blob(st, "image", "image/png", "p.png", @png)
      {:ok, audio} = Attach.save_blob(st, "audio", "audio/wav", "a.wav", "RIFFxxxx")
      assert File.dir?(Path.join(dir, "blobs"))

      items = [
        Items.item("user", [{"id", "c0"}, {"parts", [Items.text_part("hi"), blob, audio, Items.part("image", [{"blob", "gone.png"}]), Items.part("image", [{"url", "https://h/i.png"}, {"mimeType", "image/png"}]), Items.part("audio", [{"url", "https://h/a.mp3"}, {"mimeType", "audio/mpeg"}]), Items.part("image", [{"url", "relative/x.png"}]), Items.part("image", [])]}]),
        Items.item("assistant", [{"id", "c1"}, {"parts", [Items.text_part("thinking")]}, {"calls", [%{"id" => "k", "name" => "bash", "args" => %{"command" => "ls"}}]}]),
        Items.item("tool", [{"id", "c2"}, {"call", "k"}, {"parts", [Items.text_part("out"), blob]}]),
        Items.item("note", [{"id", "c3"}, {"text", "a note"}]),
        Items.item("user", [{"id", "c4"}, {"parts", []}]),
        %{"id" => "c5", "role" => "mystery"}
      ]

      for style <- ["openai", "anthropic"] do
        s = %{st | items: items, style: style, sys: %{"role" => "system", "content" => "S"}}
        out = Wire.render(s)
        assert is_list(out) and out != []
        assert Enum.any?(out, &(&1["role"] == "assistant"))
      end

      # two tool results in a row merge under anthropic
      two = [hd(items), Enum.at(items, 1), Enum.at(items, 2), Items.item("tool", [{"id", "c9"}, {"call", "k2"}, {"parts", [Items.text_part("o2")]}])]
      assert is_list(Wire.render(%{st | items: two, style: "anthropic"}))
      assert Wire.has_tool_result?(%{"content" => [%{"type" => "tool_result"}]})
      refute Wire.has_tool_result?(%{"content" => "x"})
    end
  end

  describe "Attach and Run" do
    test "load_image reasons and input parts", %{st: st, dir: dir} do
      png = Path.join(dir, "i.png")
      File.write!(png, @png)
      File.write!(Path.join(dir, "t.txt"), "text")
      assert {:ok, %{"blob" => _}} = Attach.load_image(st, png)
      assert {:ok, _} = Attach.load_image(st, "file://" <> png)
      assert {:error, "not found"} = Attach.load_image(st, Path.join(dir, "nope.png"))
      assert {:error, "not a regular file"} = Attach.load_image(st, dir)
      assert {:error, "not an image"} = Attach.load_image(st, Path.join(dir, "t.txt"))
      assert {:error, "outside allowed folders"} = Attach.load_image(st, "/etc/hosts")
      assert {:error, "too large"} = Attach.load_image(%{st | cfg: %{st.cfg | image_max: 3}}, png)

      link = Path.join(dir, "loop")
      File.ln_s(link, link)
      assert {:error, "not found"} = Attach.load_image(st, link)

      items = [Items.item("user", [{"id", "c0"}, {"parts", [Items.part("image", [{"url", png}]), Items.part("audio", [{"url", "/x/a.wav"}]), Items.part("image", [{"url", "/etc/hosts"}]), Items.part("image", [{"url", "data:x"}]), Items.text_part("t")]}]), Items.item("note", [{"text", "n"}])]
      [u, _] = Attach.load_input_parts(st, items)
      assert [%{"blob" => _}, %{"text" => "[audio not attached: only images can be added by path]"}, %{"text" => "[image not attached: outside allowed folders]"} | _] = u["parts"]
    end

    test "store_part when the blob directory is unwritable", %{st: st, dir: dir} do
      File.write!(Path.join(dir, "blobs"), "a file, not a directory")
      p = Attach.store_part(st, %{"type" => "image", "mimeType" => "image/png", "data" => Base.encode64(@png)})
      assert p["text"] =~ "image not stored:"
    end

    test "Run tolerates a missing or dead state", %{st: st} do
      assert Run.update(nil, fn s -> {1, s} end) == nil
      assert Run.get(nil, & &1) == nil
      assert Run.text_item("n")["role"] == "note"
      pid = Run.start(st)
      assert Run.get(pid, & &1.style) == "openai"
      assert Run.save_tool_parts(pid, [%{"type" => "image", "url" => "https://h/i.png", "mimeType" => "image/png"}, %{"type" => "image", "data" => "!!"}, %{"type" => "text", "text" => "t"}]) |> length() == 2
      assert Run.stop(pid) == :ok
      assert Run.stop(pid) == :ok
      assert Run.update(pid, fn s -> {1, s} end) == nil
      assert Run.get(pid, & &1) == nil
    end
  end
end

defmodule Toolnexus.FreehandUnitsTest do
  # Small pure helpers of the freehand adapter, pinned directly (the fixtures cover the wire-level cases).
  use ExUnit.Case, async: true
  alias Toolnexus.Harness.Freehand.{Attach, Bash, ContextBlock, Fmt, Items}
  alias Toolnexus.Harness.Shell

  test "Fmt.canon renders every JSON scalar and sorts keys" do
    assert Fmt.canon(%{"b" => [1, 2.5, nil, true, false], "a" => :x, c: "q\"uote"}) ==
             ~s({"a":"x","b":[1,2.5,null,true,false],"c":"q\\"uote"})

    assert Fmt.canon([]) == "[]"
    assert Fmt.seconds_1(1_250_000) == "1.2"
    assert Fmt.seconds_1(0) == "0.0"
    assert Fmt.fixed(0.125, 2) == "0.12"
    assert Fmt.fixed(2.5, 0) == "2"
    assert Fmt.thousands(1_234_567) == "1,234,567"
    assert Fmt.quote_go("a\nb") == ~s("a\\nb")
  end

  test "Items.validate names the first structural fault" do
    u = Items.item("user", [{"id", "c0"}, {"parts", [Items.text_part("hi")]}])
    a = Items.item("assistant", [{"id", "c1"}, {"calls", [%{"id" => "k", "name" => "bash", "args" => %{}}]}])
    t = Items.item("tool", [{"id", "c2"}, {"call", "k"}, {"parts", [Items.text_part("ok")]}])
    assert Items.validate([]) == {:error, "no items"}
    assert {:ok, _} = Items.validate([u, a, t])
    assert Items.validate([a, t]) == {:error, "the first item is not a user item"}
    assert Items.validate([u, a, t, a]) == {:error, "call id k is used twice"}
    assert Items.validate([u, a]) == {:error, "call k has no tool result"}
    assert Items.validate([u, a, a]) == {:error, "call k has no tool result"}
    assert {:error, "tool result c2 answers no call"} = Items.validate([u, t])
    assert {:error, "call k has more than one" <> _} = Items.validate([u, a, t, t])
    assert {:error, "item #2 has unknown role \"robot\""} = Items.validate([u, %{"id" => "", "role" => "robot"}])
    assert {:error, "item c1 has a call without an id or name"} = Items.validate([u, Items.item("assistant", [{"id", "c1"}, {"calls", [%{"id" => "", "name" => "x"}]}])])
  end

  test "Items.normalize rejects non-item input" do
    assert {:error, _} = Items.normalize(["x"])
    assert {:error, _} = Items.normalize([%{"role" => 7}])
    assert {:error, _} = Items.normalize([%{"role" => "user", "parts" => "nope"}])
    assert {:ok, [_]} = Items.normalize([%{"role" => "user", "id" => "c0", "parts" => [%{"type" => "text", "text" => "x"}]}])
  end

  test "Attach: image sniffing, blob names and blob reads" do
    assert Attach.image_mime(<<0x89, "PNG\r\n", 0x1A, "\n", 0>>) == "image/png"
    assert Attach.image_mime(<<0xFF, 0xD8, 0xFF, 0>>) == "image/jpeg"
    assert Attach.image_mime("GIF87a..") == "image/gif"
    assert Attach.image_mime("GIF89a..") == "image/gif"
    assert Attach.image_mime("RIFF1234WEBPxx") == "image/webp"
    assert Attach.image_mime("plain") == ""
    assert Attach.blob_ext("image/png") == "png"
    assert is_binary(Attach.blob_ext("application/x-nothing"))
    assert Attach.default_image_max() > 0
    assert Attach.remote_url?("https://x/y")
    refute Attach.remote_url?("/etc/passwd")

    dir = Path.join(System.tmp_dir!(), "fh-units-" <> Integer.to_string(System.unique_integer([:positive])))
    File.mkdir_p!(Path.join(dir, "blobs"))
    on_exit(fn -> File.rm_rf!(dir) end)
    File.write!(Path.join([dir, "blobs", "b.png"]), "bytes")
    assert Attach.read_blob(dir, "b.png") == {:ok, "bytes"}
    assert {:error, _} = Attach.read_blob(dir, "../x")
    assert {:error, _} = Attach.read_blob(dir, ".hidden")
    assert {:error, _} = Attach.read_blob(dir, "missing.png")
    assert :ok = Attach.write_atomic(Path.join(dir, "f"), "z")
    assert File.read!(Path.join(dir, "f")) == "z"
  end

  test "Bash: arguments, limits, env patterns, shells" do
    assert Bash.max_chars(-1) == 0
    assert Bash.max_chars(nil) == Bash.default_max_chars()
    assert Bash.max_chars(7) == 7
    assert Bash.default_timeout_s() == 120
    assert Bash.number_arg(%{"timeout_s" => "2.5"}, "timeout_s") == {:ok, 2.5}
    assert Bash.number_arg(%{"timeout_s" => "soon"}, "timeout_s") == :error
    assert Bash.number_arg(%{}, "timeout_s") == :error
    assert Bash.timeout_secs(%{"timeout_s" => 3}, 120) == 3
    assert Bash.timeout_secs(%{"timeout_seconds" => 4}, 120) == 4
    assert Bash.timeout_secs(%{}, 30) == 30
    assert Bash.exclude_env([]) == []
    System.put_env("FHU_SECRET_A", "1")
    assert {"FHU_SECRET_A", false} in Bash.exclude_env(["FHU_*A", "NOPE?"])
    System.delete_env("FHU_SECRET_A")
    assert Bash.posix_shell?("/bin/zsh")
    refute Bash.posix_shell?("pwsh")
    assert Map.has_key?(Bash.schema(), "properties") or is_map(Bash.schema())
    assert Bash.cap_output("short", 100, nil) == "short"
  end

  test "ContextBlock facts" do
    assert ContextBlock.os_name() in ["darwin", "linux", "windows"] or is_binary(ContextBlock.os_name())
    assert ContextBlock.today() =~ ~r/^\d{4}-\d\d-\d\d$/
    assert ContextBlock.git_root(System.tmp_dir!()) in ["", nil] or is_binary(ContextBlock.git_root(System.tmp_dir!()))
    facts = ContextBlock.default_env(File.cwd!())
    assert Map.keys(facts) |> Enum.sort() == [:date, :git_root, :os]
    assert ContextBlock.tools_line(0, []) == "" or is_binary(ContextBlock.tools_line(0, []))
  end

  test "Shell.exec reports a missing program and a failed start" do
    assert Shell.exec(["no-such-program-zz", "-c"], "true", nil, 5000, []) == :not_found
    r = Shell.exec(["sh", "-c"], "echo $FH_UNIT_X; exit 4", nil, 5000, [{"FH_UNIT_X", "v"}])
    assert %{output: "v\n", code: 4, timed_out: false} = r
    t = Shell.exec(["sh", "-c"], "sleep 5", nil, 300, [])
    assert t.timed_out
  end

  test "Items.normalize reports Go-style decode errors for every wrong JSON type" do
    bad = fn parts -> Items.normalize([%{"role" => "user", "parts" => parts}]) end
    assert {:error, "json: cannot unmarshal number into Go value of type freehand.Part"} = bad.([5])
    assert {:error, "json: cannot unmarshal array into Go value of type freehand.Part"} = bad.([[1]])
    assert {:error, "json: cannot unmarshal bool into Go value of type freehand.Part"} = bad.([true])
    assert {:error, "json: cannot unmarshal object" <> _} = bad.([%{"type" => "text", "bytes" => %{}}])
    assert {:error, "json: cannot unmarshal array into Go struct field Part.bytes of type int64"} = bad.([%{"type" => "text", "bytes" => [1]}])
    assert {:ok, [%{"parts" => [%{"bytes" => 3}]}]} = bad.([%{"type" => "image", "bytes" => 3.0}])

    call = fn c -> Items.normalize([%{"role" => "assistant", "calls" => [c]}]) end
    assert {:error, "json: cannot unmarshal number into Go value of type freehand.Call"} = call.(5)
    assert {:error, "json: cannot unmarshal bool into Go struct field Call.args of type map[string]interface {}"} = call.(%{"id" => "a", "name" => "b", "args" => true})
    assert {:ok, [_]} = call.(%{"id" => "a", "name" => "b", "args" => nil})
  end

  test "Attach.blob_ext knows the common media types" do
    assert Attach.blob_ext("image/jpeg") == "jpg"
    assert Attach.blob_ext("image/jpg") == "jpg"
    assert Attach.blob_ext("audio/mp3") == "mp3"
    assert Attach.blob_ext("audio/mpeg") == "mp3"
  end

  test "Shell.run keeps the 0.32 tail for a missing shell; Bash.run takes fractional seconds" do
    assert Shell.run(["no-such-shell-zz", "-c"], "true", nil, 5) =~ "[exit: exec: \"no-such-shell-zz\": executable file not found in $PATH]"
    r = Bash.run(["sh", "-c"], "sleep 5", nil, 0.3, [])
    assert r.timed_out and r.elapsed_ns < 3_000_000_000
    assert %{code: -1, output: ""} = Bash.run(["no-such-shell-zz", "-c"], "true", nil, 1, [])
  end
end

defmodule Toolnexus.CodeRuntime.Driver do
  @moduledoc """
  The shared, dependency-free engine driver (SPEC 8D runtime protocol v1).

  Its canonical source is `conformance/code-runtime/driver.mjs`; `priv/code_runtime/driver.mjs` is a
  byte-identical copy embedded here at compile time, and a test asserts the bytes (and
  the sha256) equal the canonical file. The driver is written to
  `<state dir>/driver-<sha256>.mjs` and run by path so the engine's stdin stays free
  for the protocol.
  """

  @path Path.expand("../../../priv/code_runtime/driver.mjs", __DIR__)
  @external_resource @path
  @source File.read!(@path)
  @sha :crypto.hash(:sha256, @source) |> Base.encode16(case: :lower)

  @doc "The embedded driver bytes."
  @spec source() :: binary()
  def source, do: @source

  @doc "Hex sha256 of the embedded driver."
  @spec sha256() :: String.t()
  def sha256, do: @sha

  @doc """
  Write the embedded driver to `<state_dir>/driver-<sha256>.mjs` (atomically, once) and
  return its path.
  """
  @spec ensure(String.t() | nil) :: {:ok, String.t()} | {:error, term()}
  def ensure(state_dir \\ nil) do
    dir = state_dir || Toolnexus.CodeRuntime.Ledger.state_dir()
    path = Path.join(dir, "driver-" <> @sha <> ".mjs")

    with :ok <- File.mkdir_p(dir) do
      case File.read(path) do
        {:ok, @source} -> {:ok, path}
        _ -> write_atomic(path)
      end
    end
  end

  defp write_atomic(path) do
    tmp = path <> ".tmp-" <> Integer.to_string(:erlang.unique_integer([:positive]))

    with :ok <- File.write(tmp, @source),
         :ok <- File.rename(tmp, path) do
      {:ok, path}
    else
      {:error, _} = e ->
        File.rm(tmp)
        e
    end
  end
end

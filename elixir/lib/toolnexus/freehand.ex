defmodule Toolnexus.Freehand do
  @moduledoc """
  The stand-alone freehand client of 0.32, kept for one release as a thin wrapper over the
  `Toolnexus.Harness.Freehand` adapter.

  **Deprecated:** use `Toolnexus.Harness.Freehand.attach/2` (or `Toolnexus.Client.with_harness/2`),
  which runs over the host's own client and toolkit. This wrapper builds the adapter with
  `prune_every_turns: 1` (the old prune took effect on the next call) and `keep_history_tool: true`
  (the old client offered `history`), layers it on a client made from the `:client` options and runs
  prompts against an empty toolkit.

  ## Options

    * `:client` - keyword list passed to `Toolnexus.Client.create/1`
    * every option of `Toolnexus.Harness.Freehand` (`:shell`, `:dir`, `:acknowledge_trusted`, ...)
  """

  alias Toolnexus.{Client, Harness, Toolkit}
  alias Toolnexus.Harness.Freehand, as: Adapter

  defstruct [:client, :toolkit]

  @type t :: %__MODULE__{client: Client.t(), toolkit: Toolkit.t()}

  @doc "The system prompt the adapter installs for this wrapper (with the history tool's sentence)."
  def prompt, do: Adapter.system_prompt_with_history()

  @doc "Like `create/1`, raising on error."
  def create!(opts \\ []) do
    case create(opts) do
      {:ok, c} -> c
      {:error, e} -> raise e
    end
  end

  @doc "Build the wrapper. Returns `{:ok, t}`, or `{:error, %ShellMissingError{}}` when the shell is absent."
  @spec create(keyword()) :: {:ok, t()} | {:error, Exception.t()}
  def create(opts \\ []) do
    {client_opts, rest} = Keyword.pop(opts, :client, [])
    # acknowledging trusted mode also acknowledges that bridged calls run ungated unless hooks are given
    rest = if rest[:acknowledge_trusted] == true and not Keyword.has_key?(rest, :hooks), do: Keyword.put(rest, :hooks, %{}), else: rest
    adapter_opts = Keyword.merge(rest, prune_every_turns: 1, keep_history_tool: true)

    with {:ok, h} <- Adapter.new(adapter_opts) do
      client = client_opts |> Client.create() |> Client.with_harness(h)
      {:ok, %__MODULE__{client: client, toolkit: Harness.to_toolkit(nil)}}
    end
  end

  @doc "Run a prompt. Extra `opts` go to `Toolnexus.Client.run/4`."
  def run(%__MODULE__{client: c, toolkit: tk}, prompt, opts \\ []), do: Client.run(c, prompt, tk, opts)

  @doc "Release the harness (removes the temporary state directory)."
  def close(%__MODULE__{client: c}), do: Client.close(c)

  @doc false
  def reset_warning, do: Adapter.reset_warning()
end

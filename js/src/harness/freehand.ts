/**
 * FreehandClient: the old stand-alone freehand client, DEPRECATED. It is now a thin wrapper over the harness adapter
 * (SPEC §8D.1) on an empty toolkit, like golang/harness/freehand/legacy.go. Use `createClient(opts).withHarness(freehand(...))`,
 * which runs over the host's own client and toolkit. Import from "toolnexus/harness/freehand"; the package root does
 * not re-export it.
 */
import { createClient, type Client, type ClientOptions, type RunResult } from "../client.js"
import { createToolkit, type Toolkit } from "../toolkit.js"
import { FreehandAdapter, type FreehandAdapterOptions } from "./freehand-adapter.js"

// SPEC §8D.1: the Harness adapter (layers on the host's client via `client.withHarness`).
export * from "./freehand-adapter.js"

export interface FreehandOptions extends FreehandAdapterOptions {
  client: ClientOptions
}

/** @deprecated Use `createClient(opts).withHarness(freehand(...))`. */
export class FreehandClient {
  private constructor(private readonly c: Client, private readonly tk: Toolkit) {}

  /** Builds the old stand-alone client over the adapter, on an empty toolkit. */
  static async create(o: FreehandOptions): Promise<FreehandClient> {
    const { client, ...rest } = o
    const ho: FreehandAdapterOptions = { ...rest, pruneEveryTurns: 1 /* the old prune took effect on the next call */, keepHistoryTool: true /* the old client offered history */ }
    const a = new FreehandAdapter(ho)
    const tk = await createToolkit({ builtins: false })
    return new FreehandClient(createClient(client).withHarness(a), tk)
  }

  run(prompt: string, signal?: AbortSignal): Promise<RunResult> {
    return this.c.run(prompt, { toolkit: this.tk, ...(signal ? { signal } : {}) })
  }

  /** Releases the harness and the front toolkit. */
  async close(): Promise<void> {
    await this.c.close()
    await this.tk.close()
  }
}

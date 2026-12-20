package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.LlmClient.RunResult;
import io.github.muthuishere.toolnexus.Toolkit;

import java.util.List;

/**
 * The old stand-alone freehand client.
 *
 * <p>Deprecated: layer {@link FreehandHarness} on the host's own client with
 * {@link LlmClient#withHarness} (or {@link FreehandHarness#attach}); that runs over the host's client and toolkit.
 * Kept for one release as a thin wrapper over the adapter: the default (one-tool) surface with the history tool, on an
 * empty toolkit, with history drops applied on the next call.
 */
@Deprecated
public final class FreehandClient implements AutoCloseable {
    /** The 0.32 prompt. Unused since the rework: the adapter's pinned prompt is sent. */
    @Deprecated
    public static final String PROMPT = FreehandHarness.PROMPT;

    /** Style options. */
    public static final class Options {
        /** Options of the underlying client. systemPrompt is set by this style. */
        public LlmClient.Options client = new LlmClient.Options();
        /** Interpreter argv prefix, default {@code ["bash", "-lc"]}. */
        public List<String> shell = List.of("bash", "-lc");
        /** Working directory for commands (null = current). */
        public String dir;
        /** Silences the one-time trusted-mode warning. */
        public boolean acknowledgeTrusted;

        public Options client(LlmClient.Options v) { this.client = v; return this; }
        public Options shell(List<String> v) { this.shell = v; return this; }
        public Options dir(String v) { this.dir = v; return this; }
        public Options acknowledgeTrusted(boolean v) { this.acknowledgeTrusted = v; return this; }
    }

    /** Test seam: re-arm the once-per-process warning. */
    static void resetWarnedForTest() { FreehandHarness.setWarnOutputForTest(System.err); }

    private final LlmClient client;
    private final Toolkit toolkit;

    private FreehandClient(LlmClient client, Toolkit toolkit) {
        this.client = client;
        this.toolkit = toolkit;
    }

    /** Builds the client over the adapter, on an empty toolkit. */
    public static FreehandClient create(Options o) {
        FreehandHarness.Options ho = new FreehandHarness.Options()
                .shell(o.shell == null || o.shell.isEmpty() ? List.of("bash", "-lc") : o.shell)
                .dir(o.dir)
                .acknowledgeTrusted(o.acknowledgeTrusted)
                .pruneEveryTurns(1)        // the old prune took effect on the next call
                .keepHistoryTool(true);    // the old client offered history
        FreehandHarness h = new FreehandHarness(ho);
        Toolkit tk = Toolkit.create(new Toolkit.Options().builtins(false));
        return new FreehandClient(LlmClient.create(o.client).withHarness(h), tk);
    }

    /** Runs one prompt against the wrapper's toolkit. */
    public RunResult run(String prompt) {
        return client.run(prompt, toolkit);
    }

    /** The underlying toolkit (empty: the host tools of the one-tool surface are added by the harness per run). */
    public Toolkit toolkit() { return toolkit; }

    /** Releases the harness (the tn-tool bridge and the private state). */
    @Override
    public void close() { client.close(); }
}

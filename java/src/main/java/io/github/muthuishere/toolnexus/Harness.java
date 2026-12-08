package io.github.muthuishere.toolnexus;

/**
 * The seam between the tool-calling loop and a "harness style" (a small prompt plus a particular
 * tool surface such as freehand's bash). A style composes with the host: it adds to the host's
 * toolkit, appends to the host's system prompt and chains after the host's hooks. It never replaces
 * any of them. A client with no harness is byte-identical to one built before this seam existed.
 */
public interface Harness {
    /** The version of this interface. A harness built for another value is refused at registration. */
    int API = 1;

    /**
     * The toolkit the loop runs for this turn: {@code base} plus the harness's tools (and any
     * replaced or hidden ones). {@code base} may be null. Called once per run, so it must be cheap
     * and must not mutate {@code base}.
     */
    Toolkit tools(Toolkit base);

    /** Receives the host's system prompt (never null; maybe empty) and returns the one to use. */
    String prompt(String base);

    /** Hooks chained after the host's (see {@link Harnesses#chainHooks}). May be null. */
    LlmClient.Hooks hooks();

    /** Options the harness wants on the client; may be null. The client merges them: a host's explicit budgets always win. */
    ClientOverrides clientOverrides();

    /** Releases what the harness holds. MUST be idempotent. */
    void close();
}

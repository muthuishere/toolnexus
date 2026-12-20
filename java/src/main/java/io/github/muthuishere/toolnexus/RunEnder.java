package io.github.muthuishere.toolnexus;

/**
 * SPEC 8D.1, optional: the client calls {@code endRun} synchronously when a run (or stream) returns, before
 * control goes back to the caller, so a harness that keyed state to the run frees it at once.
 */
public interface RunEnder {
    void endRun(RunInfo run);
}

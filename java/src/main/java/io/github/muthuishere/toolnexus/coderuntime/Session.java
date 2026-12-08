package io.github.muthuishere.toolnexus.coderuntime;

import java.time.Duration;
import java.util.List;

/**
 * One persistent script scope backed by one engine child. Methods throw {@link SessionLostException}
 * when the child died or was killed by the watchdog (the scope is gone; open a new session), and
 * {@link java.util.concurrent.CancellationException} when the calling thread was interrupted while waiting.
 */
public interface Session extends AutoCloseable {
    String id();

    /** Executes {@code src}. Cancelling the caller (interrupt or {@link RunOptions#cancel}) cancels the run, not the session. */
    RunResult run(String src, RunOptions o);

    /** Reports syntax errors and unknown operation names; runs nothing. */
    List<Diagnostic> check(String src);

    /** The events since the last poll and, when done, the outcome of a detached run, waiting up to {@code wait} for it. */
    RunResult poll(String handle, Duration wait);

    /** Like {@link #poll(String, Duration)} but also stops waiting when {@code cancel} flips. */
    RunResult poll(String handle, Duration wait, java.util.concurrent.atomic.AtomicBoolean cancel);

    /** Stops a run by handle; the session keeps its scope. */
    boolean cancel(String handle);

    List<Var> vars();

    /** Clears the session scope (running runs are cancelled). */
    void reset();

    /** Replaces the operation set; the scope is kept. */
    void setOperations(List<Operation> ops);

    /** Ends the session and its child. Idempotent. */
    @Override
    void close();
}

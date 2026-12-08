package io.github.muthuishere.toolnexus;

import java.util.function.Consumer;

/**
 * What a {@link Harness} may ask of the client. They never overwrite a host's budget
 * ({@code maxTurns}, {@code timeoutMs}, retries) and never replace a host callback.
 */
public final class ClientOverrides {
    /** Clears {@link LlmClient.Options#compactOnOverflow} (the style manages its own context). */
    public boolean disableCompaction;
    /** Turns {@link LlmClient.Options#stopRecovery} off. */
    public boolean disableStopRecovery;
    /** A suggested turn cap, used ONLY when the host left {@code maxTurns} unset. */
    public int maxTurns;
    /** Chained after the host's {@code onMetric} (host first). */
    public Consumer<LlmClient.MetricEvent> onMetric;

    public ClientOverrides disableCompaction(boolean v) { this.disableCompaction = v; return this; }
    public ClientOverrides disableStopRecovery(boolean v) { this.disableStopRecovery = v; return this; }
    public ClientOverrides maxTurns(int v) { this.maxTurns = v; return this; }
    public ClientOverrides onMetric(Consumer<LlmClient.MetricEvent> v) { this.onMetric = v; return this; }
}

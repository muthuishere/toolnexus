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
    /**
     * Offered a request the provider refused with a status that is not a context overflow (e.g. 400 or
     * 422), at most once per turn, before the error ends the run. A non-null override with
     * {@code messages} or {@code send} set retries the call once with it; null lets the error stand.
     * Layered harnesses are asked in order; the first non-null answer wins.
     */
    public java.util.function.Function<LlmClient.RejectedEvent, LlmClient.LLMOverride> onRejected;

    public ClientOverrides disableCompaction(boolean v) { this.disableCompaction = v; return this; }
    public ClientOverrides disableStopRecovery(boolean v) { this.disableStopRecovery = v; return this; }
    public ClientOverrides maxTurns(int v) { this.maxTurns = v; return this; }
    public ClientOverrides onMetric(Consumer<LlmClient.MetricEvent> v) { this.onMetric = v; return this; }
    public ClientOverrides onRejected(java.util.function.Function<LlmClient.RejectedEvent, LlmClient.LLMOverride> v) { this.onRejected = v; return this; }
}

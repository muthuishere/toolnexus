package io.github.muthuishere.toolnexus.coderuntime;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Tunes one run. */
public final class RunOptions {
    /** Exposed to the script as the global {@code input}. */
    public Object input;
    /** The run's time limit (null = {@link Config#defaultTimeout}). The clock pauses while a waiting call is outstanding. */
    public Duration timeout;
    /**
     * Makes {@code run} return a handle after {@link #detachAfter} (zero = immediately) when the
     * run is still going; collect it with {@link Session#poll}. A detached run is no longer bound to
     * the caller: it ends on completion, cancel, close, or its time limit.
     */
    public boolean detach;
    public Duration detachAfter = Duration.ZERO;
    /** Caps this run: {@code max_calls}, {@code max_events}. */
    public Map<String, Integer> limits;
    /** Echoed in {@link CallInfo#tag()} for every call this run makes. */
    public String tag;
    /**
     * Cooperative turn cancellation (a {@code ToolContext} flag). {@code run} also treats an
     * interrupt of the calling thread as cancellation; either stops this run (not the session).
     */
    public AtomicBoolean cancel;

    public RunOptions input(Object v) { this.input = v; return this; }
    public RunOptions timeout(Duration v) { this.timeout = v; return this; }
    public RunOptions detach(boolean v) { this.detach = v; return this; }
    public RunOptions detachAfter(Duration v) { this.detachAfter = v; return this; }
    public RunOptions limits(Map<String, Integer> v) { this.limits = v; return this; }
    public RunOptions tag(String v) { this.tag = v; return this; }
    public RunOptions cancel(AtomicBoolean v) { this.cancel = v; return this; }
}

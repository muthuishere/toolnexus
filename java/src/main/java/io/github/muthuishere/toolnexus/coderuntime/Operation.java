package io.github.muthuishere.toolnexus.coderuntime;

import java.util.Map;

/**
 * One host capability scripts can call as {@code ops.<name>(args)}. A dotted name ({@code a.b})
 * is reachable as {@code ops.a.b(args)}. {@code waiting} marks an operation that blocks on a human
 * or other slow external party: while a call to it is outstanding the run's time limit is paused
 * (host watchdog and engine alike).
 */
public record Operation(String name, String description, Map<String, Object> schema, boolean waiting,
                        Handler handler) {

    /** Runs one call. A thrown exception becomes a catchable error inside the script. */
    @FunctionalInterface
    public interface Handler {
        Object call(CallInfo call, Map<String, Object> args) throws Exception;
    }

    public Operation(String name, Handler handler) {
        this(name, "", null, false, handler);
    }

    public static Operation waiting(String name, Handler handler) {
        return new Operation(name, "", null, true, handler);
    }
}

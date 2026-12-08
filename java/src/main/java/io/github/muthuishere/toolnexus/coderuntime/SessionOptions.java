package io.github.muthuishere.toolnexus.coderuntime;

import java.util.Map;
import java.util.function.BiConsumer;

/** Tunes {@link CodeRuntime#open}. */
public final class SessionOptions {
    /** Names the session (default: generated). It is the ledger key. */
    public String id = "";
    /** Session-wide defaults ({@code max_calls}, {@code max_events}). */
    public Map<String, Integer> limits;
    /** Receives each {@code print()} line as it happens: (run id, text). */
    public BiConsumer<String, String> onLog;

    public SessionOptions id(String v) { this.id = v; return this; }
    public SessionOptions limits(Map<String, Integer> v) { this.limits = v; return this; }
    public SessionOptions onLog(BiConsumer<String, String> v) { this.onLog = v; return this; }
}

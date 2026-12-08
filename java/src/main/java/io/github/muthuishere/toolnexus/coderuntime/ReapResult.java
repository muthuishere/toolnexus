package io.github.muthuishere.toolnexus.coderuntime;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What {@link ProcessLedger#reapStale} did (or would do) with one entry. {@code action} is one of
 * killed, would-kill, removed, would-remove (child gone, pid reused or start time unverifiable: nothing killed).
 */
public record ReapResult(ProcInfo proc, String action, String reason) {
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>(proc.toMap());
        m.put("action", action);
        m.put("reason", reason);
        return m;
    }
}

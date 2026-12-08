package io.github.muthuishere.toolnexus.coderuntime;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One ledger file: a runtime child this host started. It is written before the child runs its first
 * script and removed when the child is closed, so a file that outlives its host marks a child that
 * may need reaping. JSON field names match the other ports.
 */
public record Entry(long pid, String startedAt, String procStart, long hostPid, String hostStartedAt,
                    String runtime, String runtimeVersion, String sessionId, String lastSeenAt) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pid", pid);
        m.put("startedAt", startedAt);
        m.put("procStart", procStart);
        m.put("hostPid", hostPid);
        m.put("hostStartedAt", hostStartedAt);
        m.put("runtime", runtime);
        m.put("runtimeVersion", runtimeVersion);
        m.put("sessionId", sessionId);
        m.put("lastSeenAt", lastSeenAt);
        return m;
    }

    static Entry fromMap(Map<String, Object> m) {
        return new Entry(num(m.get("pid")), str(m.get("startedAt")), str(m.get("procStart")), num(m.get("hostPid")),
                str(m.get("hostStartedAt")), str(m.get("runtime")), str(m.get("runtimeVersion")),
                str(m.get("sessionId")), str(m.get("lastSeenAt")));
    }

    Entry withLastSeen(String t) {
        return new Entry(pid, startedAt, procStart, hostPid, hostStartedAt, runtime, runtimeVersion, sessionId, t);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : "";
    }
}

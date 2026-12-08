package io.github.muthuishere.toolnexus.coderuntime;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** A ledger entry plus what is true of it right now. */
public record ProcInfo(Entry entry, Path path, boolean current, boolean hostAlive, boolean childAlive, boolean pidReused) {
    /** The JSON shape ({@code toolnexus procs list --json} in the Go port): the entry's fields plus the live state. */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>(entry.toMap());
        m.put("current", current);
        m.put("hostAlive", hostAlive);
        m.put("childAlive", childAlive);
        m.put("pidReused", pidReused);
        return m;
    }
}

package io.github.muthuishere.toolnexus.coderuntime;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Process facts the ledger needs: liveness, start time, signals. */
final class OsProc {
    private OsProc() {}

    private static final DateTimeFormatter PS_LSTART = DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter RFC3339 = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    /** Formats an instant as UTC RFC 3339 with second resolution. */
    static String rfc3339(java.time.Instant t) {
        return RFC3339.format(t.atOffset(ZoneOffset.UTC));
    }

    static String now() {
        return rfc3339(java.time.Instant.now());
    }

    /**
     * The OS start time of {@code pid}, normalised to RFC 3339 UTC, from {@code ps -o lstart=}
     * (LC_ALL=C; second resolution; the same call is used to record and to verify, so the two always
     * compare like for like, and the entries Go and Java write are comparable). Where ps is absent
     * the JVM's own start instant (truncated to the second) is used. Throws when the process is gone.
     */
    static String procStartTime(long pid) throws java.io.IOException {
        String raw = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("ps", "-o", "lstart=", "-p", Long.toString(pid)).redirectErrorStream(false);
            Map<String, String> env = pb.environment();
            env.put("LC_ALL", "C");
            env.put("LANG", "C");
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            p.getOutputStream().close();
            raw = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                raw = null;
            } else if (p.exitValue() != 0) {
                raw = "";
            }
        } catch (java.io.IOException e) {
            raw = null; // no ps on this machine
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException("interrupted");
        }
        if (raw == null) {
            Optional<java.time.Instant> st = ProcessHandle.of(pid).flatMap(h -> h.info().startInstant());
            if (st.isEmpty()) throw new java.io.IOException("no such process");
            return rfc3339(st.get().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        }
        String s = String.join(" ", raw.trim().split("\\s+"));
        if (s.isEmpty()) throw new java.io.IOException("no such process");
        try {
            LocalDateTime t = LocalDateTime.parse(s, PS_LSTART);
            return rfc3339(t.atZone(ZoneId.systemDefault()).toInstant());
        } catch (java.time.format.DateTimeParseException e) {
            return s;
        }
    }

    static boolean pidAlive(long pid) {
        if (pid <= 0) return false;
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    static void terminate(long pid) {
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroy);
    }

    static void forceKill(long pid) {
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }

    private static volatile String hostStart;

    /** This process's OS start time in the same format as an entry's procStart ("" when unknown). */
    static String hostStartedAt() {
        String h = hostStart;
        if (h == null) {
            try {
                h = procStartTime(ProcessHandle.current().pid());
            } catch (java.io.IOException e) {
                h = "";
            }
            hostStart = h;
        }
        return h;
    }
}

package io.github.muthuishere.toolnexus.coderuntime;

import io.github.muthuishere.toolnexus.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The process ledger (SPEC 8D.2): one JSON file per engine child in {@code <stateDir>/procs}, so a
 * child whose host died can be found and reaped without ever killing a reused pid.
 */
public final class ProcessLedger {
    private ProcessLedger() {}

    static Path entryPath(String stateDir, String sessionId) {
        return StateDir.procsDir(stateDir).resolve(sanitize(sessionId) + ".json");
    }

    static String sanitize(String s) {
        StringBuilder b = new StringBuilder();
        for (char r : s.toCharArray()) {
            boolean ok = r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_' || r == '.';
            b.append(ok ? r : '_');
        }
        return b.toString();
    }

    /** Writes an entry atomically (temp file in the same directory, then rename). */
    public static void write(String stateDir, Entry e) throws IOException {
        Files.createDirectories(StateDir.procsDir(stateDir));
        Driver.atomicWrite(entryPath(stateDir, e.sessionId()), Json.pretty(e.toMap()).getBytes(StandardCharsets.UTF_8));
    }

    static void remove(String stateDir, String sessionId) {
        try {
            Files.deleteIfExists(entryPath(stateDir, sessionId));
        } catch (IOException ignored) {
            // best effort
        }
    }

    static Entry read(Path path) throws IOException {
        Entry e = Entry.fromMap(Json.toMap(Files.readString(path)));
        if (e.pid() <= 0) throw new IOException("entry has no pid");
        return e;
    }

    static ProcInfo info(Path path, Entry e) {
        boolean current = e.hostPid() == ProcessHandle.current().pid()
                && (e.hostStartedAt().isEmpty() || OsProc.hostStartedAt().isEmpty() || e.hostStartedAt().equals(OsProc.hostStartedAt()));
        boolean hostAlive = hostAlive(e);
        boolean childAlive = false;
        boolean reused = false;
        if (OsProc.pidAlive(e.pid())) {
            childAlive = true;
            // The child counts as ours only when its live start time matches; an unreadable start
            // time cannot be verified, so it is never killed.
            try {
                String cur = OsProc.procStartTime(e.pid());
                if (e.procStart().isEmpty() || !cur.equals(e.procStart())) {
                    childAlive = false;
                    reused = true;
                }
            } catch (IOException ex) {
                childAlive = false;
            }
        }
        return new ProcInfo(e, path, current, hostAlive, childAlive, reused);
    }

    private static boolean hostAlive(Entry e) {
        if (!OsProc.pidAlive(e.hostPid())) return false;
        if (e.hostStartedAt().isEmpty()) return true;
        try {
            return OsProc.procStartTime(e.hostPid()).equals(e.hostStartedAt());
        } catch (IOException ex) {
            return true;
        }
    }

    /** Reads the ledger under {@code stateDir} ("" = {@link StateDir#resolve()}), oldest first. */
    public static List<ProcInfo> list(String stateDir) {
        Path dir = StateDir.procsDir(stateDir);
        List<ProcInfo> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isDirectory(p) || !p.getFileName().toString().endsWith(".json")) continue;
                try {
                    out.add(info(p, read(p)));
                } catch (IOException | RuntimeException ignored) {
                    // unreadable entry: skipped
                }
            }
        } catch (IOException e) {
            throw new CodeRuntimeException("coderuntime: reading " + dir + ": " + e.getMessage(), e);
        }
        out.sort(Comparator.comparing((ProcInfo p) -> p.entry().startedAt()));
        return out;
    }

    /**
     * Kills children whose host is dead, or whose entry has not been refreshed for longer than
     * {@code olderThan} (zero = only dead hosts). It never touches this host's own children. A child
     * is killed only when the live process's start time equals the recorded {@code procStart}; on
     * mismatch (pid reuse) or when the process is gone, the entry is just removed. Kill is SIGTERM,
     * then SIGKILL after a 2 s grace.
     */
    public static List<ReapResult> reapStale(String stateDir, Duration olderThan, boolean dryRun) {
        return reap(stateDir, olderThan, dryRun, Duration.ofSeconds(2));
    }

    static List<ReapResult> reap(String stateDir, Duration olderThan, boolean dryRun, Duration grace) {
        List<ReapResult> out = new ArrayList<>();
        boolean bounded = olderThan != null && !olderThan.isZero() && !olderThan.isNegative();
        for (ProcInfo p : list(stateDir)) {
            if (p.current()) continue;
            boolean stale = false;
            String reason = "";
            if (!p.hostAlive()) {
                stale = true;
                reason = "host is dead";
            } else if (bounded) {
                boolean old;
                try {
                    old = Duration.between(Instant.parse(p.entry().lastSeenAt()), Instant.now()).compareTo(olderThan) > 0;
                } catch (RuntimeException e) {
                    old = true;
                }
                if (old) {
                    stale = true;
                    reason = "not seen for over " + olderThan;
                }
            }
            if (!stale) continue;
            boolean kill = false;
            if (p.pidReused()) {
                reason = reason + "; pid now belongs to another process (start time differs), nothing killed";
            } else if (!p.childAlive()) {
                reason = reason + "; child already gone or not verifiable";
            } else {
                kill = true;
            }
            String action;
            if (kill && dryRun) action = "would-kill";
            else if (kill) {
                action = "killed";
                killGracefully(p.entry().pid(), grace);
            } else if (dryRun) action = "would-remove";
            else action = "removed";
            if (!dryRun) {
                try {
                    Files.deleteIfExists(p.path());
                } catch (IOException ignored) {
                    // best effort
                }
            }
            out.add(new ReapResult(p, action, reason));
        }
        return out;
    }

    static void killGracefully(long pid, Duration grace) {
        OsProc.terminate(pid);
        long deadline = System.nanoTime() + grace.toNanos();
        while (System.nanoTime() < deadline) {
            if (!OsProc.pidAlive(pid)) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        OsProc.forceKill(pid);
    }

    /** The sweep run at client creation: dead hosts only, errors ignored. */
    public static void sweepQuiet(String stateDir) {
        try {
            reapStale(stateDir, Duration.ZERO, false);
        } catch (RuntimeException ignored) {
            // quiet by design
        }
    }
}

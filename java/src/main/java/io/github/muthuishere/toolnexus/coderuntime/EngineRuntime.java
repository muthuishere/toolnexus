package io.github.muthuishere.toolnexus.coderuntime;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** A node or bun engine: opens one child process per session over runtime protocol v1. */
final class EngineRuntime implements CodeRuntime {
    final CodeRuntimes.Engine engine;
    final Config cfg;
    private final Set<EngineSession> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicLong counter = new AtomicLong();
    private volatile boolean shut;

    EngineRuntime(CodeRuntimes.Engine engine, Config cfg) {
        this.engine = engine;
        this.cfg = cfg;
    }

    @Override
    public String name() { return engine.name(); }

    @Override
    public String version() { return engine.version(); }

    @Override
    public void close() {
        shut = true;
        for (EngineSession s : new ArrayList<>(sessions)) s.close();
    }

    void forget(EngineSession s) { sessions.remove(s); }

    /**
     * Spawns one engine child for the session, completes the protocol handshake (version, create,
     * session.open) and records the child in the process ledger before any script runs.
     */
    @Override
    public Session open(List<Operation> ops, SessionOptions o) {
        if (shut) throw new CodeRuntimeException("coderuntime: runtime is closed");
        if (o == null) o = new SessionOptions();
        long n = counter.incrementAndGet();
        String id = o.id == null || o.id.isEmpty()
                ? "s" + ProcessHandle.current().pid() + "-" + System.currentTimeMillis() + "-" + n : o.id;
        String driver = cfg.driverPath;
        if (driver == null || driver.isEmpty()) {
            try {
                Path p = Driver.ensure(cfg.stateDir);
                driver = p.toString();
            } catch (IOException e) {
                throw new CodeRuntimeException("coderuntime: writing driver: " + e.getMessage(), e);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(engine.path(), driver, "--toolnexus-proc=" + id);
        pb.environment().put("TOOLNEXUS_PROC", id);
        Instant started = Instant.now();
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new CodeRuntimeException("coderuntime: starting " + engine.name() + ": " + e.getMessage(), e);
        }
        EngineSession s = new EngineSession(this, id, proc, o, ops == null ? List.of() : ops);
        s.start();
        try {
            s.handshake();
        } catch (RuntimeException e) {
            s.kill();
            s.awaitExit();
            throw e;
        }
        String pstart;
        try {
            pstart = OsProc.procStartTime(proc.pid());
        } catch (IOException e) {
            pstart = "";
        }
        Entry entry = new Entry(proc.pid(), OsProc.rfc3339(started.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)), pstart,
                ProcessHandle.current().pid(), OsProc.hostStartedAt(), engine.name(), engine.version(), id,
                OsProc.rfc3339(started.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
        try {
            ProcessLedger.write(cfg.stateDir, entry);
        } catch (IOException e) {
            s.kill();
            s.awaitExit();
            throw new CodeRuntimeException("coderuntime: writing ledger entry: " + e.getMessage(), e);
        }
        s.setEntry(entry);
        sessions.add(s);
        s.startHeartbeat();
        return s;
    }

    static String describe(Duration d) {
        long ms = d.toMillis();
        return ms % 1000 == 0 ? (ms / 1000) + "s" : ms + "ms";
    }

    static Map<String, Object> of(Object... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}

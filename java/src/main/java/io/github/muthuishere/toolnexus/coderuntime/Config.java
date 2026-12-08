package io.github.muthuishere.toolnexus.coderuntime;

import java.time.Duration;

/** Tunes runtime creation and sessions. The default values are usable as they are. */
public final class Config {
    /** Holds the driver copy and the process ledger ("" = {@link StateDir#resolve()}). */
    public String stateDir = "";
    /** A run's limit when {@link RunOptions#timeout} is null (default 120 s). */
    public Duration defaultTimeout = Duration.ofSeconds(120);
    /** How long past a run's limit the host waits before probing the child and killing it if silent (default 3 s). */
    public Duration watchdogGrace = Duration.ofSeconds(3);
    /** Bounds control requests (check, cancel, vars, ...); no reply means the child is wedged (default 10 s). */
    public Duration replyTimeout = Duration.ofSeconds(10);
    /** How often the ledger entry's lastSeenAt is refreshed (default 30 s). */
    public Duration heartbeat = Duration.ofSeconds(30);
    /** Overrides the engine binary (a name or path) for a "node" or "bun" runtime; version checks still apply. */
    public String command = "";
    /** The PATH to search (null = the process's PATH). Injectable for tests. */
    public String path;
    /** Finds a binary (null = search {@link #path}). Returns null when absent. Injectable for tests. */
    public LookPath lookPath;
    /** Runs a binary and returns its combined output (null = really run it). Injectable for tests. */
    public Exec exec;
    /** Runs this driver file instead of the embedded one (tests). */
    public String driverPath = "";

    @FunctionalInterface
    public interface LookPath {
        String find(String name);
    }

    @FunctionalInterface
    public interface Exec {
        String run(String path, String... args) throws Exception;
    }

    public Config stateDir(String v) { this.stateDir = v; return this; }
    public Config defaultTimeout(Duration v) { this.defaultTimeout = v; return this; }
    public Config watchdogGrace(Duration v) { this.watchdogGrace = v; return this; }
    public Config replyTimeout(Duration v) { this.replyTimeout = v; return this; }
    public Config heartbeat(Duration v) { this.heartbeat = v; return this; }
    public Config command(String v) { this.command = v; return this; }
    public Config path(String v) { this.path = v; return this; }
    public Config lookPath(LookPath v) { this.lookPath = v; return this; }
    public Config exec(Exec v) { this.exec = v; return this; }
    public Config driverPath(String v) { this.driverPath = v; return this; }

    LookPath effectiveLookPath() {
        if (lookPath != null) return lookPath;
        String p = path;
        return name -> Which.find(name, p);
    }

    Exec effectiveExec() {
        if (exec != null) return exec;
        return (bin, args) -> {
            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(bin);
            cmd.addAll(java.util.List.of(args));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new java.io.IOException("timed out");
            }
            if (p.exitValue() != 0) {
                throw new java.io.IOException("exit status " + p.exitValue());
            }
            return new String(out, java.nio.charset.StandardCharsets.UTF_8);
        };
    }
}

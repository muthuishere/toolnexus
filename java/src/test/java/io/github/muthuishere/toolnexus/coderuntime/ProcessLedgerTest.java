package io.github.muthuishere.toolnexus.coderuntime;

import io.github.muthuishere.toolnexus.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The process ledger and ReapStale (SPEC 8D.2): pid-reuse safe, never the current host. */
class ProcessLedgerTest {
    private final List<Long> toKill = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (long pid : toKill) OsProc.forceKill(pid);
    }

    static boolean unix() {
        return Which.find("sh") != null && Which.find("ps") != null;
    }

    /** A sleep reparented to init, like a child whose host died. */
    private long orphanSleep() throws Exception {
        assumeTrue(unix(), "needs sh and ps");
        Process p = new ProcessBuilder("sh", "-c", "sleep 300 >/dev/null 2>&1 & echo $!").start();
        long pid = Long.parseLong(new String(p.getInputStream().readAllBytes()).trim());
        p.waitFor();
        toKill.add(pid);
        return pid;
    }

    private static long deadPid() throws Exception {
        Process p = new ProcessBuilder("true").start();
        long pid = p.pid();
        p.waitFor();
        return pid;
    }

    private static boolean waitDead(long pid, long ms) throws InterruptedException {
        for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; Thread.sleep(20)) {
            if (!OsProc.pidAlive(pid)) return true;
        }
        return !OsProc.pidAlive(pid);
    }

    private static String dir() throws Exception {
        return Files.createTempDirectory("tn-ledger").toString();
    }

    private static void seed(String dir, long pid, String procStart, long hostPid, String hostStartedAt, String session, String lastSeen) throws Exception {
        String now = OsProc.now();
        ProcessLedger.write(dir, new Entry(pid, now, procStart, hostPid, hostStartedAt, "node", "1.0.0",
                session == null ? "seed-" + pid : session, lastSeen == null ? now : lastSeen));
    }

    @Test
    void reapKillsAnOrphanAfterItsHostDied() throws Exception {
        String dir = dir();
        long pid = orphanSleep();
        String ps = OsProc.procStartTime(pid);
        seed(dir, pid, ps, deadPid(), "2020-01-01T00:00:00Z", null, null);
        List<ReapResult> res = ProcessLedger.reap(dir, Duration.ZERO, true, Duration.ofMillis(300));
        assertEquals(1, res.size());
        assertEquals("would-kill", res.get(0).action());
        assertTrue(OsProc.pidAlive(pid), "dry run killed the child");
        assertEquals(1, ProcessLedger.list(dir).size(), "dry run removed the entry");
        res = ProcessLedger.reap(dir, Duration.ZERO, false, Duration.ofMillis(300));
        assertEquals("killed", res.get(0).action());
        assertTrue(waitDead(pid, 3000), "orphan survived reapStale");
        assertTrue(ProcessLedger.list(dir).isEmpty(), "entry not deleted");
    }

    @Test
    void reapEscalatesToSigkill() throws Exception {
        assumeTrue(unix(), "needs sh");
        String dir = dir();
        Process p = new ProcessBuilder("sh", "-c", "(trap '' TERM; while :; do sleep 1; done) >/dev/null 2>&1 & echo $!").start();
        long pid = Long.parseLong(new String(p.getInputStream().readAllBytes()).trim());
        p.waitFor();
        toKill.add(pid);
        seed(dir, pid, OsProc.procStartTime(pid), deadPid(), "", null, null);
        ProcessLedger.reap(dir, Duration.ZERO, false, Duration.ofMillis(400));
        assertTrue(waitDead(pid, 3000), "a SIGTERM-ignoring child was not killed after the grace");
    }

    @Test
    void reapKillsNothingOnPidReuse() throws Exception {
        String dir = dir();
        long pid = orphanSleep(); // a live, unrelated process now owns the recorded pid
        seed(dir, pid, "2001-01-01T00:00:00Z", deadPid(), "", null, null);
        List<ReapResult> res = ProcessLedger.reap(dir, Duration.ZERO, false, Duration.ofMillis(200));
        assertEquals(1, res.size());
        assertEquals("removed", res.get(0).action());
        assertTrue(res.get(0).proc().pidReused());
        Thread.sleep(300);
        assertTrue(OsProc.pidAlive(pid), "killed a process whose start time did not match");
        assertTrue(ProcessLedger.list(dir).isEmpty(), "stale entry kept");
    }

    @Test
    void reapNeverTouchesTheCurrentHostOrLiveFreshHosts() throws Exception {
        String dir = dir();
        long mine = orphanSleep();
        seed(dir, mine, OsProc.procStartTime(mine), ProcessHandle.current().pid(), OsProc.hostStartedAt(), "mine",
                OsProc.rfc3339(Instant.now().minusSeconds(5 * 3600)));
        long other = orphanSleep();
        String ops = OsProc.procStartTime(other);
        long parent = ProcessHandle.current().parent().orElseThrow().pid();
        String pps = OsProc.procStartTime(parent);
        seed(dir, other, ops, parent, pps, "live-fresh", null);
        assertEquals(0, ProcessLedger.reap(dir, Duration.ZERO, false, Duration.ofMillis(200)).size());
        assertTrue(OsProc.pidAlive(mine) && OsProc.pidAlive(other));
        assertEquals(0, ProcessLedger.reap(dir, Duration.ofHours(1), false, Duration.ofMillis(200)).size(), "a fresh entry is not older than 1h");
        // a live host that stopped refreshing: reaped with olderThan, still never the current host
        seed(dir, other, ops, parent, pps, "live-stale", OsProc.rfc3339(Instant.now().minusSeconds(3 * 3600)));
        List<ReapResult> res = ProcessLedger.reap(dir, Duration.ofHours(1), false, Duration.ofMillis(200));
        assertEquals(1, res.size());
        assertEquals("live-stale", res.get(0).proc().entry().sessionId());
        assertEquals("killed", res.get(0).action());
        assertTrue(waitDead(other, 3000));
        assertTrue(OsProc.pidAlive(mine), "the current host's child must survive");
    }

    @Test
    void hostPidReuseMeansTheHostIsDead() throws Exception {
        // the host pid is alive (it is us) but its recorded start time is not ours: that host is dead, its child is reaped
        String dir = dir();
        long pid = orphanSleep();
        seed(dir, pid, OsProc.procStartTime(pid), ProcessHandle.current().pid(), "1999-01-01T00:00:00Z", null, null);
        List<ReapResult> res = ProcessLedger.reap(dir, Duration.ZERO, false, Duration.ofMillis(200));
        assertEquals(1, res.size());
        assertEquals("killed", res.get(0).action());
    }

    @Test
    void quietSweepAtCreation() throws Exception {
        String dir = dir();
        long pid = orphanSleep();
        seed(dir, pid, OsProc.procStartTime(pid), deadPid(), "", null, null);
        ProcessLedger.sweepQuiet(dir);
        assertTrue(waitDead(pid, 3000), "quiet sweep left an orphan");
    }

    @Test
    void entryFileHasTheSharedFieldNames() throws Exception {
        String dir = dir();
        seed(dir, 12345, "2025-01-01T00:00:00Z", 999, "2025-01-01T00:00:00Z", "names", "2025-01-02T00:00:00Z");
        Map<String, Object> m = Json.toMap(Files.readString(Path.of(dir, "procs", "names.json")));
        assertEquals(List.of("pid", "startedAt", "procStart", "hostPid", "hostStartedAt", "runtime", "runtimeVersion", "sessionId", "lastSeenAt"),
                new ArrayList<>(m.keySet()));
        assertEquals("names", m.get("sessionId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void aKilledHostsChildExitsAndItsEntryIsReaped(String engine) throws Exception {
        assumeTrue(Which.find(engine) != null, engine + " not installed");
        assumeTrue(unix(), "needs ps");
        String dir = dir();
        String java = ProcessHandle.current().info().command().orElse("java");
        Process host = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "io.github.muthuishere.toolnexus.coderuntime.FakeHost", dir, engine).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String line = new BufferedReader(new InputStreamReader(host.getInputStream())).readLine();
        long pid;
        try {
            pid = Long.parseLong(line.trim());
        } catch (RuntimeException e) {
            host.destroyForcibly();
            throw new AssertionError("fake host said " + line);
        }
        toKill.add(pid);
        host.destroyForcibly(); // SIGKILL: no clean close
        host.waitFor();
        // primary defence: the driver exits when its stdin closes
        assertTrue(waitDead(pid, 5000), "child outlived its SIGKILLed host");
        // backstop: the entry is still there, marked stale, and the sweep drops it
        List<ProcInfo> l = ProcessLedger.list(dir);
        assertEquals(1, l.size());
        assertFalse(l.get(0).hostAlive());
        assertFalse(l.get(0).childAlive());
        List<ReapResult> res = ProcessLedger.reapStale(dir, Duration.ZERO, false);
        assertEquals(1, res.size());
        assertEquals("removed", res.get(0).action());
    }

    @Test
    void procsCliListAndReap() throws Exception {
        String dir = dir();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        java.util.function.Function<String[], Integer> run = args -> {
            o.reset();
            e.reset();
            List<String> a = new ArrayList<>(List.of(args));
            a.add("--state-dir");
            a.add(dir);
            return ProcsCli.run(a.toArray(new String[0]), new PrintStream(o), new PrintStream(e));
        };
        assertEquals(0, run.apply(new String[] {"list"}));
        assertTrue(o.toString().contains("no tracked processes"));
        assertEquals(2, ProcsCli.run(new String[0], new PrintStream(o), new PrintStream(e)), "no verb is usage");
        long pid = orphanSleep();
        seed(dir, pid, OsProc.procStartTime(pid), deadPid(), "2020-01-01T00:00:00Z", "cli-test", null);
        assertEquals(0, run.apply(new String[] {"list"}));
        assertTrue(o.toString().contains("cli-test") && o.toString().contains("dead"), o.toString());
        assertEquals(0, run.apply(new String[] {"reap", "--older-than", "1h", "--dry-run"}));
        assertTrue(o.toString().contains("would-kill"), o.toString());
        assertTrue(OsProc.pidAlive(pid), "dry-run killed the process");
        assertEquals(0, run.apply(new String[] {"reap", "--json"}));
        assertTrue(o.toString().contains("\"action\" : \"killed\"") || o.toString().contains("\"action\": \"killed\""), o.toString());
        assertTrue(waitDead(pid, 3000), "orphan survived 'procs reap'");
        assertEquals(0, run.apply(new String[] {"list"}));
        assertTrue(o.toString().contains("no tracked"));
        assertEquals(2, run.apply(new String[] {"bogus"}));
        assertEquals(java.time.Duration.ofMinutes(90), ProcsCli.parseDuration("1h30m"));
    }
}

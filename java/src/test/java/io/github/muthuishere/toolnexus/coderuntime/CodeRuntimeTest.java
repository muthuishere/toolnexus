package io.github.muthuishere.toolnexus.coderuntime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The Java host against real node/bun children (skipped per engine when it is not installed). */
class CodeRuntimeTest {
    private final List<CodeRuntime> toClose = Collections.synchronizedList(new ArrayList<>());

    private static boolean have(String engine) {
        return Which.find(engine) != null;
    }

    private CodeRuntime rt(String engine, Config cfg) {
        assumeTrue(have(engine), engine + " not installed");
        try {
            CodeRuntime r = CodeRuntimes.create(engine, cfg);
            toClose.add(r);
            return r;
        } catch (RuntimeUnavailableException e) {
            assumeTrue(e.reason().equals("missing"), "engine unusable here: " + e.getMessage());
            throw e;
        }
    }

    private static Config cfg() throws IOException {
        return new Config().stateDir(Files.createTempDirectory("tn-state").toString());
    }

    @org.junit.jupiter.api.AfterEach
    void closeAll() {
        for (CodeRuntime r : toClose) r.close();
    }

    /** read/echo/slow/ask(waiting)/fail, recording every call. */
    static List<Operation> stdOps(List<CallInfo> calls) {
        return List.of(
                new Operation("echo", (c, a) -> { calls.add(c); return a; }),
                new Operation("read", (c, a) -> { calls.add(c); return "content:" + a.get("path"); }),
                new Operation("slow", (c, a) -> {
                    calls.add(c);
                    Thread.sleep(1200);
                    return "late";
                }),
                Operation.waiting("ask", (c, a) -> {
                    calls.add(c);
                    Thread.sleep(700);
                    return "answer";
                }),
                new Operation("fail", (c, a) -> { calls.add(c); throw new IllegalStateException("boom"); }));
    }

    private static Number num(Object o) {
        return assertInstanceOf(Number.class, o);
    }

    // ---- creation-time checks (no engine needed) -------------------------------------------

    @Test
    void runtimeUnavailableIsTypedAtCreation() {
        Config missing = new Config().lookPath(n -> null);
        RuntimeUnavailableException ru = assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("bun", missing));
        assertEquals("bun", ru.runtime());
        assertEquals("missing", ru.reason());
        assertTrue(ru.getMessage().contains("not found"));

        Config old = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "v16.20.0\n");
        ru = assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("node", old));
        assertEquals("too-old", ru.reason());
        assertEquals("16.20.0", ru.version());
        assertEquals(CodeRuntimes.MIN_VERSIONS.get("node"), ru.min());
        assertTrue(ru.getMessage().contains("below the minimum"));

        Config broken = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> { throw new IOException("segfault"); });
        assertEquals("broken", assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("node", broken)).reason());
        Config noVersion = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "garbage");
        assertEquals("broken", assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("node", noVersion)).reason());

        // the floors: node 18, bun 1.3.14
        Config bun1313 = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "1.3.13\n");
        assertEquals("too-old", assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("bun", bun1313)).reason());
        Config node17 = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "v17.9.1\n");
        assertEquals("too-old", assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("node", node17)).reason());
        Config bunOk = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "1.3.14\n");
        try (CodeRuntime r = CodeRuntimes.create("bun", bunOk)) {
            assertEquals("bun", r.name());
        }
        Config node18 = new Config().lookPath(n -> "/x/" + n).exec((p, a) -> "v18.0.0\n");
        try (CodeRuntime r = CodeRuntimes.create("node", node18)) {
            assertEquals("18.0.0", r.version());
        }

        // auto falls through to bun when node is missing, and names both when neither works
        Config bunOnly = new Config().lookPath(n -> n.equals("bun") ? "/x/bun" : null).exec((p, a) -> "1.9.9\n");
        try (CodeRuntime r = CodeRuntimes.create("auto", bunOnly)) {
            assertEquals("bun", r.name());
            assertEquals("1.9.9", r.version());
        }
        RuntimeUnavailableException both = assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("auto", missing));
        assertTrue(both.getMessage().contains("node") && both.getMessage().contains("bun"), both.getMessage());
        CodeRuntimeException unknown = assertThrows(CodeRuntimeException.class, () -> CodeRuntimes.create("deno", new Config()));
        assertTrue(unknown.getMessage().contains("unknown runtime"));
        assertEquals("auto", assertThrows(RuntimeUnavailableException.class, () -> CodeRuntimes.create("", missing)).runtime());
    }

    @Test
    void versionParsing() {
        assertArrayEquals(new int[] {26, 7, 0}, CodeRuntimes.parseVersion("v26.7.0"));
        assertArrayEquals(new int[] {1, 4, 3}, CodeRuntimes.parseVersion("1.4.3"));
        assertArrayEquals(new int[] {1, 2, 0}, CodeRuntimes.parseVersion("bun 1.2 (abc)"));
        assertNull(CodeRuntimes.parseVersion("garbage"));
    }

    @Test
    void stateDirResolution() {
        assertEquals("/x/state", StateDir.resolve(k -> k.equals("TOOLNEXUS_STATE_DIR") ? "/x/state" : null, "Linux", "/home/u"));
        assertEquals(Path.of("/x/state", "procs"), StateDir.procsDir("/x/state"));
        assertEquals(Path.of("/xdg", "toolnexus").toString(), StateDir.resolve(k -> k.equals("XDG_STATE_HOME") ? "/xdg" : null, "Linux", "/home/u"));
        assertEquals(Path.of("/home/u", ".local", "state", "toolnexus").toString(), StateDir.resolve(k -> null, "Linux", "/home/u"));
        assertEquals(Path.of("/Users/u", "Library", "Application Support", "toolnexus").toString(), StateDir.resolve(k -> null, "Mac OS X", "/Users/u"));
        assertEquals(Path.of("C:\\L", "toolnexus").toString(), StateDir.resolve(k -> k.equals("LOCALAPPDATA") ? "C:\\L" : null, "Windows 11", "C:\\Users\\u"));
    }

    // ---- embedded driver ----------------------------------------------------------------------

    @Test
    void embeddedDriverIsByteIdenticalToTheCanonicalOne() throws Exception {
        Path canon = Path.of("..", "conformance", "code-runtime", "driver.mjs");
        assumeTrue(Files.exists(canon), "canonical driver not in this checkout");
        assertArrayEquals(Files.readAllBytes(canon), Driver.source(), "embedded driver differs from conformance/code-runtime/driver.mjs");
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(canon)));
        assertEquals(sha, Driver.sha256());
        Path dir = Files.createTempDirectory("tn-driver");
        Path written = Driver.ensure(dir.toString());
        assertEquals("driver-" + sha + ".mjs", written.getFileName().toString());
        assertArrayEquals(Driver.source(), Files.readAllBytes(written));
        assertEquals(written, Driver.ensure(dir.toString()), "ensure is idempotent");
    }

    /** Runs conformance/code-runtime/run.mjs (the 42 shared cases) against the driver the Java host extracts. */
    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void sharedConformanceCases(String engine) throws Exception {
        Path run = Path.of("..", "conformance", "code-runtime", "run.mjs");
        assumeTrue(Files.exists(run), "conformance runner not in this checkout");
        assumeTrue(have("node"), "the runner itself needs node");
        assumeTrue(have(engine), engine + " not installed");
        Path driver = Driver.ensure(Files.createTempDirectory("tn-conf").toString());
        long cases;
        try (var s = Files.list(Path.of("..", "conformance", "code-runtime", "cases"))) {
            cases = s.filter(p -> p.toString().endsWith(".json")).count();
        }
        Process p = new ProcessBuilder("node", run.toString(), engine, "--driver", driver.toString()).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(300, TimeUnit.SECONDS), "conformance run timed out");
        Matcher m = Pattern.compile("(\\d+) passed, (\\d+) failed").matcher(out);
        assertTrue(m.find(), out);
        System.out.println("CONFORMANCE " + engine + ": " + m.group(1) + "/" + cases + " passed");
        assertEquals(0, p.exitValue(), "conformance on " + engine + " failed:\n" + out);
        assertEquals(cases, Long.parseLong(m.group(1)), out);
        assertEquals("0", m.group(2));
    }

    // ---- the host against real engines --------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void ledgerLifecycleAndRun(String engine) throws Exception {
        Config c = cfg();
        CodeRuntime rt = rt(engine, c);
        List<CallInfo> calls = Collections.synchronizedList(new ArrayList<>());
        Session s = rt.open(stdOps(calls), new SessionOptions().id("sess-1"));
        List<ProcInfo> procs = ProcessLedger.list(c.stateDir);
        assertEquals(1, procs.size());
        Entry e = procs.get(0).entry();
        assertEquals("sess-1", e.sessionId());
        assertEquals(ProcessHandle.current().pid(), e.hostPid());
        assertEquals(engine, e.runtime());
        assertFalse(e.runtimeVersion().isEmpty());
        assertFalse(e.procStart().isEmpty());
        assertFalse(e.hostStartedAt().isEmpty());
        assertFalse(e.lastSeenAt().isEmpty());
        assertTrue(procs.get(0).childAlive() && procs.get(0).current());
        assertTrue(e.startedAt().endsWith("Z"), "startedAt not UTC RFC3339: " + e.startedAt());
        java.time.Instant.parse(e.startedAt());
        // the argv tag makes the child recognisable
        Process ps = new ProcessBuilder("ps", "-o", "command=", "-p", String.valueOf(e.pid())).start();
        assertTrue(new String(ps.getInputStream().readAllBytes()).contains("--toolnexus-proc=sess-1"));
        assertTrue(Files.exists(Path.of(c.stateDir, "driver-" + Driver.sha256() + ".mjs")), "driver not written by hash");

        RunResult r = s.run("const a = 1\nlet b = {x: 2}\nfunction f(n){ return n*2 }\n[a, b.x, f(3)]", new RunOptions());
        assertEquals("done", r.status, r.error);
        assertEquals("[1, 2, 6]", String.valueOf(r.value));
        r = s.run("const r = await ops.read({path:'/x'})\nprint('hi')\nr", new RunOptions());
        assertEquals("content:/x", r.value);
        assertEquals(List.of("hi"), r.events);
        CallInfo ci = calls.get(0);
        assertEquals("sess-1", ci.session());
        assertFalse(ci.run().isEmpty());
        assertEquals("read", ci.name());
        r = s.run("a + b.x + f(10)", new RunOptions());
        assertEquals(23, num(r.value).intValue(), "scope not persistent");
        r = s.run("let m = 'none'\ntry { await ops.fail({}) } catch (e) { m = 'caught ' + e.message }\nm", new RunOptions());
        assertEquals("caught boom", r.value);
        List<Diagnostic> ds = s.check("await ops.raed({path:'x'})");
        assertEquals(1, ds.size());
        assertEquals("read", ds.get(0).hint());
        assertEquals(1, ds.get(0).line());
        r = s.run("await ops.raed({})", new RunOptions());
        assertEquals("check", r.status);
        assertEquals(1, r.diagnostics.size());
        assertTrue(s.vars().size() >= 3);
        s.reset();
        r = s.run("typeof a", new RunOptions());
        assertNotEquals("number", r.value, "reset kept the scope");

        long pid = e.pid();
        long t0 = System.nanoTime();
        s.close();
        assertTrue(System.nanoTime() - t0 < 1_500_000_000L, "clean close should end the child on stdin EOF");
        assertTrue(ProcessLedger.list(c.stateDir).isEmpty(), "entry survived clean close");
        assertFalse(OsProc.pidAlive(pid), "child still alive after close");
        s.close(); // idempotent
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void detachPollAndCancelByHandle(String engine) throws Exception {
        CodeRuntime rt = rt(engine, cfg());
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions());
        s.run("const keep = 41", new RunOptions());
        RunResult r = s.run("print('start')\nconst v = await ops.slow({})\nprint('end')\nv",
                new RunOptions().detach(true).detachAfter(Duration.ofMillis(50)));
        assertTrue(r.detached && !r.handle.isEmpty(), "detach: " + r.status);
        RunResult p = s.poll(r.handle, Duration.ZERO);
        assertFalse(p.done);
        assertEquals("running", p.status);
        assertEquals(List.of("start"), p.events);
        p = s.poll(r.handle, Duration.ofSeconds(4));
        assertTrue(p.done);
        assertEquals("late", p.value);
        assertEquals("done", p.status);
        assertEquals(List.of("end"), p.events);
        // a fast run is not detached
        r = s.run("1+1", new RunOptions().detach(true).detachAfter(Duration.ofSeconds(1)));
        assertFalse(r.detached);
        assertEquals(2, num(r.value).intValue());
        // cancel one run by handle: stops it, the session and its scope survive
        r = s.run("try { await ops.slow({}) } catch (e) { print('caught') }\nprint('after')", new RunOptions().detach(true));
        Thread.sleep(150);
        assertTrue(s.cancel(r.handle));
        p = s.poll(r.handle, Duration.ofSeconds(1));
        assertEquals("cancelled", p.status);
        assertTrue(p.done);
        assertFalse(p.events.contains("caught") || p.events.contains("after"), "cancel is catchable/continued: " + p.events);
        assertEquals(42, num(s.run("keep + 1", new RunOptions()).value).intValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void turnCancelStopsTheRunNotTheSession(String engine) throws Exception {
        CodeRuntime rt = rt(engine, cfg());
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions());
        s.run("const keep = 1", new RunOptions());
        // 1. a cancel flag (the ToolContext token)
        AtomicBoolean flag = new AtomicBoolean();
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            flag.set(true);
        });
        long t0 = System.nanoTime();
        RunResult r = s.run("await ops.slow({})\n'unreachable'", new RunOptions().cancel(flag));
        assertEquals("cancelled", r.status);
        assertTrue(r.cancelledByCaller);
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "cancel took too long");
        assertEquals(1, num(s.run("keep", new RunOptions()).value).intValue(), "session lost after cancel");
        // 2. an interrupt of the calling thread (what the client loop does on CancelToken.cancel())
        Thread caller = Thread.currentThread();
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            caller.interrupt();
        });
        t0 = System.nanoTime();
        r = s.run("await ops.slow({})\n'unreachable'", new RunOptions());
        assertEquals("cancelled", r.status);
        assertTrue(r.cancelledByCaller);
        assertTrue(Thread.interrupted(), "the interrupt is restored for the caller to see");
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L);
        assertEquals(1, num(s.run("keep", new RunOptions()).value).intValue());
        // a cancelled poll throws CancellationException
        RunResult d = s.run("await ops.slow({})", new RunOptions().detach(true));
        AtomicBoolean pf = new AtomicBoolean(true);
        assertThrows(CancellationException.class, () -> s.poll(d.handle, Duration.ofSeconds(5), pf));
        s.cancel(d.handle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void timeoutKeepsSessionAndWaitingPausesClock(String engine) throws Exception {
        CodeRuntime rt = rt(engine, cfg());
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions());
        s.run("const keep = 5", new RunOptions());
        RunResult r = s.run("await ops.ask({})", new RunOptions().timeout(Duration.ofMillis(300)));
        assertEquals("done", r.status, "waiting op must pause the clock");
        assertEquals("answer", r.value);
        r = s.run("await ops.slow({})", new RunOptions().timeout(Duration.ofMillis(300)));
        assertEquals("timeout", r.status);
        assertEquals(5, num(s.run("keep", new RunOptions()).value).intValue(), "session did not survive timeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void hostWatchdogKillsASyncLoopAndTheSessionStaysLost(String engine) throws Exception {
        Config c = cfg().watchdogGrace(Duration.ofMillis(300)).replyTimeout(Duration.ofSeconds(1));
        CodeRuntime rt = rt(engine, c);
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions());
        long pid = ProcessLedger.list(c.stateDir).get(0).entry().pid();
        long t0 = System.nanoTime();
        SessionLostException lost = assertThrows(SessionLostException.class,
                () -> s.run("while(true){}", new RunOptions().timeout(Duration.ofMillis(300))));
        assertTrue(lost.timeout());
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L, "watchdog too slow");
        Thread.sleep(200);
        assertFalse(OsProc.pidAlive(pid), "wedged child still alive");
        assertTrue(ProcessLedger.list(c.stateDir).isEmpty(), "ledger entry left behind");
        assertThrows(SessionLostException.class, () -> s.run("1", new RunOptions()), "a lost session stays lost");
        s.close();
        Session s2 = rt.open(null, new SessionOptions());
        assertEquals(4, num(s2.run("2+2", new RunOptions()).value).intValue(), "a fresh session on the same runtime works");
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void watchdogPausesWhileWaiting(String engine) throws Exception {
        // limit 200ms + grace 100ms, but a waiting call takes 700ms: must NOT be killed
        CodeRuntime rt = rt(engine, cfg().watchdogGrace(Duration.ofMillis(100)));
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions());
        RunResult r = s.run("await ops.ask({})", new RunOptions().timeout(Duration.ofMillis(200)));
        assertEquals("answer", r.value, "watchdog ignored the paused clock: " + r.status);
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void setOperationsKeepsScopeAndLimitsStopRuns(String engine) throws Exception {
        CodeRuntime rt = rt(engine, cfg());
        Session s = rt.open(null, new SessionOptions());
        s.run("const n = 7", new RunOptions());
        s.setOperations(List.of(new Operation("now", (c, a) -> 3)));
        assertEquals(10, num(s.run("n + await ops.now({})", new RunOptions()).value).intValue());
        RunResult r = s.run("for (let i = 0; i < 5; i++) await ops.now({})", new RunOptions().limits(Map.of("max_calls", 2)));
        assertEquals("limit", r.status);
        assertEquals(7, num(s.run("n", new RunOptions()).value).intValue());
        // an operation's non-JSON result becomes a catchable error, not a wedged call
        s.setOperations(List.of(new Operation("bad", (c, a) -> new Object() { public final Object self = this; })));
        RunResult bad = s.run("let m='none'\ntry { await ops.bad({}) } catch (e) { m = 'caught' }\nm", new RunOptions());
        assertEquals("caught", bad.value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "bun"})
    void concurrentOperationsAndInputAndLogs(String engine) throws Exception {
        CodeRuntime rt = rt(engine, cfg());
        List<String> logs = Collections.synchronizedList(new ArrayList<>());
        Session s = rt.open(stdOps(new ArrayList<>()), new SessionOptions().onLog((run, text) -> logs.add(text)));
        RunResult r = s.run("print('go')\nconst xs = await Promise.all([ops.read({path:'a'}), ops.read({path:'b'})])\nxs.join(',') + ' ' + input.n",
                new RunOptions().input(Map.of("n", 9)));
        assertEquals("content:a,content:b 9", r.value);
        assertTrue(logs.contains("go"));
    }
}

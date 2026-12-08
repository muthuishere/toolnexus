package io.github.muthuishere.toolnexus.coderuntime;

import io.github.muthuishere.toolnexus.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/** One engine child speaking runtime protocol v1 (SPEC 8D): JSON lines on stdin/stdout. */
final class EngineSession implements Session {
    private static final class Pending {
        final long id;
        final CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();

        Pending(long id) { this.id = id; }
    }

    private static final class RunState {
        final String id;
        final Duration limit;
        final String tag;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicInteger waiting = new AtomicInteger();
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        volatile boolean detached;
        volatile boolean done;

        RunState(String id, Duration limit, String tag) {
            this.id = id;
            this.limit = limit;
            this.tag = tag;
        }

        /** Stops this run's in-flight operation handlers (flag + interrupt). */
        void cancel() {
            cancelled.set(true);
            for (Thread t : threads) t.interrupt();
        }
    }

    /** The last bytes of the engine's stderr, for error context. */
    private static final class TailBuf {
        private final int max;
        private byte[] b = new byte[0];

        TailBuf(int max) { this.max = max; }

        synchronized void write(byte[] p, int n) {
            byte[] nb = new byte[b.length + n];
            System.arraycopy(b, 0, nb, 0, b.length);
            System.arraycopy(p, 0, nb, b.length, n);
            b = nb.length > max ? java.util.Arrays.copyOfRange(nb, nb.length - max, nb.length) : nb;
        }

        synchronized String text() { return new String(b, StandardCharsets.UTF_8).trim(); }
    }

    private final EngineRuntime rt;
    private final Config cfg;
    private final String id;
    private final Process proc;
    private final OutputStream stdin;
    private final TailBuf tail = new TailBuf(4096);
    private final BiConsumer<String, String> onLog;
    private final Map<String, Integer> limits;

    private final Object wmu = new Object();
    private final Object mu = new Object();
    private final AtomicLong nextId = new AtomicLong();
    private final AtomicLong nextRun = new AtomicLong();
    private final Map<Long, Pending> waits = new ConcurrentHashMap<>();
    private final Map<String, RunState> runs = new ConcurrentHashMap<>();
    private volatile Map<String, Operation> ops = Map.of();
    private SessionLostException lost;
    private boolean closed;
    private volatile Entry entry;

    private final CountDownLatch exited = new CountDownLatch(1);
    private final CountDownLatch stop = new CountDownLatch(1);

    EngineSession(EngineRuntime rt, String id, Process proc, SessionOptions o, List<Operation> ops) {
        this.rt = rt;
        this.cfg = rt.cfg;
        this.id = id;
        this.proc = proc;
        this.stdin = proc.getOutputStream();
        this.onLog = o.onLog;
        this.limits = o.limits;
        setOps(ops);
    }

    @Override
    public String id() { return id; }

    void setEntry(Entry e) { this.entry = e; }

    void start() {
        daemon("coderuntime-read-" + id, this::readLoop);
        daemon("coderuntime-err-" + id, () -> {
            try (var in = proc.getErrorStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) tail.write(buf, n);
            } catch (IOException ignored) {
                // the child is gone
            }
        });
        daemon("coderuntime-wait-" + id, () -> {
            try {
                proc.waitFor();
            } catch (InterruptedException e) {
                return;
            }
            exited.countDown();
            lose("engine process exited", false);
            ProcessLedger.remove(cfg.stateDir, id);
        });
    }

    private static Thread daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void setOps(List<Operation> list) {
        Map<String, Operation> m = new LinkedHashMap<>();
        for (Operation o : list) m.put(o.name(), o);
        this.ops = m;
    }

    private static List<Map<String, Object>> opsWire(java.util.Collection<Operation> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Operation o : list) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("name", o.name());
            if (o.description() != null && !o.description().isEmpty()) w.put("description", o.description());
            if (o.schema() != null) w.put("schema", o.schema());
            if (o.waiting()) w.put("waiting", true);
            out.add(w);
        }
        return out;
    }

    void handshake() {
        Map<String, Object> r = request("version", null, null, null);
        Object res = r.get("result");
        if (!(res instanceof Map<?, ?> rm) || !(rm.get("protocol") instanceof Number pn) || pn.intValue() != CodeRuntimes.PROTOCOL_VERSION) {
            throw new CodeRuntimeException("coderuntime: engine driver speaks protocol " + res + ", host speaks " + CodeRuntimes.PROTOCOL_VERSION);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("operations", opsWire(ops.values()));
        if (limits != null) p.put("limits", limits);
        try {
            mustOK("create", p);
            mustOK("session.open", EngineRuntime.of("session", id));
        } catch (CodeRuntimeException e) {
            throw withTail(e);
        }
    }

    private CodeRuntimeException withTail(CodeRuntimeException e) {
        String t = tail.text();
        if (t.isEmpty()) return e;
        return e instanceof SessionLostException ? e : new CodeRuntimeException(e.getMessage() + " (engine stderr: " + t + ")", e);
    }

    // ---- transport -----------------------------------------------------------------

    private Pending send(String method, Map<String, Object> params) {
        Pending p;
        synchronized (mu) {
            if (lost != null) throw lost;
            if (closed) throw new CodeRuntimeException("coderuntime: session is closed");
            p = new Pending(nextId.incrementAndGet());
            waits.put(p.id, p);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("id", p.id);
        msg.put("method", method);
        if (params != null) msg.put("params", params);
        try {
            write(msg);
        } catch (RuntimeException e) {
            waits.remove(p.id);
            SessionLostException l = lost;
            throw l != null ? l : e;
        }
        return p;
    }

    private void write(Object msg) {
        byte[] b = (Json.stringifyStrict(msg) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (wmu) {
            try {
                stdin.write(b);
                stdin.flush();
            } catch (IOException e) {
                String t = tail.text();
                throw new CodeRuntimeException("coderuntime: writing to engine: " + e.getMessage() + (t.isEmpty() ? "" : " (engine stderr: " + t + ")"), e);
            }
        }
    }

    /** Waits for the reply; {@code timeout} null waits for ever (the watchdog handles a wedged child). */
    private Map<String, Object> awaitReply(Pending p, String method, Duration timeout, AtomicBoolean cancel) {
        return awaitReply(p, method, timeout, cancel, true);
    }

    /** {@code dropOnCancel=false} keeps the waiter registered when the caller is cancelled (a run still owes its final reply). */
    private Map<String, Object> awaitReply(Pending p, String method, Duration timeout, AtomicBoolean cancel, boolean dropOnCancel) {
        long deadline = timeout == null ? Long.MAX_VALUE : System.nanoTime() + timeout.toNanos();
        while (true) {
            long remain = timeout == null ? Long.MAX_VALUE : deadline - System.nanoTime();
            long slice = cancel != null || timeout == null ? Math.min(remain, 25_000_000L) : remain;
            try {
                return p.fut.get(Math.max(slice, 1L), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                if (cancel != null && cancel.get()) {
                    if (dropOnCancel) waits.remove(p.id);
                    throw new CancellationException("cancelled");
                }
                if (timeout != null && System.nanoTime() >= deadline) {
                    waits.remove(p.id);
                    throw lose("no reply to \"" + method + "\" within " + EngineRuntime.describe(timeout) + " (engine wedged)", true);
                }
            } catch (InterruptedException e) {
                if (dropOnCancel) waits.remove(p.id);
                Thread.currentThread().interrupt();
                throw new CancellationException("interrupted");
            } catch (ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof RuntimeException re) throw re;
                throw new CodeRuntimeException("coderuntime: " + method + ": " + c, c);
            }
        }
    }

    private Map<String, Object> request(String method, Map<String, Object> params, Duration replyTimeout, AtomicBoolean cancel) {
        Pending p = send(method, params);
        return awaitReply(p, method, replyTimeout != null ? replyTimeout : cfg.replyTimeout, cancel);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mustOK(String method, Map<String, Object> params) {
        Map<String, Object> m = request(method, params, null, null);
        if (!Boolean.TRUE.equals(m.get("ok"))) {
            throw new CodeRuntimeException("coderuntime: " + method + ": " + m.get("error"));
        }
        Object res = m.get("result");
        return res instanceof Map<?, ?> rm ? (Map<String, Object>) rm : new LinkedHashMap<>();
    }

    private void readLoop() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8), 65536)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                Map<String, Object> m;
                try {
                    m = Json.toMap(line);
                } catch (RuntimeException e) {
                    continue;
                }
                if (m != null) dispatch(m);
            }
        } catch (IOException ignored) {
            // the child is gone
        }
    }

    @SuppressWarnings("unchecked")
    private void dispatch(Map<String, Object> m) {
        if (m.get("call") instanceof Map<?, ?> c) {
            onCall((Map<String, Object>) c);
            return;
        }
        if (m.get("log") instanceof String txt) {
            if (onLog != null) onLog.accept(m.get("run") instanceof String r ? r : "", txt);
            return;
        }
        if (m.get("id") instanceof Number n) {
            Pending p = waits.remove(n.longValue());
            if (p != null) p.fut.complete(m);
        }
    }

    @SuppressWarnings("unchecked")
    private void onCall(Map<String, Object> c) {
        long callId = c.get("id") instanceof Number n ? n.longValue() : 0;
        String run = c.get("run") instanceof String r ? r : "";
        String name = c.get("name") instanceof String r ? r : "";
        Map<String, Object> args = c.get("args") instanceof Map<?, ?> a ? (Map<String, Object>) a : new LinkedHashMap<>();
        boolean waiting = Boolean.TRUE.equals(c.get("waiting"));
        RunState st = runs.get(run);
        Operation op = ops.get(name);
        if (st != null && st.done) st = null;
        if (op != null && op.waiting()) waiting = true;
        final boolean isWaiting = waiting;
        final RunState rs = st;
        if (rs != null && isWaiting) rs.waiting.incrementAndGet();
        java.util.function.BiConsumer<Object, Throwable> reply = (res, err) -> {
            if (rs != null && isWaiting) rs.waiting.decrementAndGet();
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("id", callId);
            if (err != null) {
                msg.put("ok", false);
                msg.put("error", err.getMessage() == null ? err.toString() : err.getMessage());
            } else {
                msg.put("ok", true);
                msg.put("result", res);
            }
            try {
                write(EngineRuntime.of("callResult", msg));
            } catch (RuntimeException | StackOverflowError e) {
                // an unserialisable result becomes a catchable error; a dead child needs nothing
                if (err == null && !(e instanceof CodeRuntimeException)) {
                    try {
                        msg.put("ok", false);
                        msg.remove("result");
                        msg.put("error", "operation \"" + name + "\" returned a value that is not JSON: " + e.getClass().getSimpleName());
                        write(EngineRuntime.of("callResult", msg));
                    } catch (RuntimeException ignored) {
                        // child gone
                    }
                }
            }
        };
        if (rs == null || op == null || op.handler() == null) {
            Thread.ofVirtual().start(() -> reply.accept(null,
                    new CodeRuntimeException("operation \"" + name + "\" unavailable (run \"" + run + "\" finished or unknown)")));
            return;
        }
        CallInfo info = new CallInfo(callId, run, id, name, rs.tag, rs.cancelled);
        Runnable body = () -> {
            try {
                Object res = op.handler().call(info, args);
                reply.accept(res, null);
            } catch (Throwable e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                reply.accept(null, e);
            } finally {
                rs.threads.remove(Thread.currentThread());
            }
        };
        Thread th = Thread.ofVirtual().unstarted(body);
        rs.threads.add(th);
        th.start();
    }

    // ---- loss and shutdown -----------------------------------------------------------

    /** Marks the session lost, kills the child and fails everything in flight; the first reason wins. */
    private RuntimeException lose(String reason, boolean timeout) {
        SessionLostException e;
        List<Pending> pend;
        List<RunState> rl;
        synchronized (mu) {
            if (lost == null && !closed) lost = new SessionLostException(id, reason, timeout);
            e = lost;
            pend = new ArrayList<>(waits.values());
            waits.clear();
            rl = new ArrayList<>(runs.values());
        }
        if (e != null) kill();
        RuntimeException failure = e != null ? e : new CodeRuntimeException("coderuntime: session is closed");
        for (Pending p : pend) p.fut.completeExceptionally(failure);
        for (RunState r : rl) r.cancel();
        stop.countDown();
        return failure;
    }

    void kill() {
        proc.destroyForcibly();
    }

    void awaitExit() {
        try {
            exited.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void startHeartbeat() {
        daemon("coderuntime-hb-" + id, () -> {
            while (true) {
                try {
                    if (stop.await(cfg.heartbeat.toMillis(), TimeUnit.MILLISECONDS)) return;
                } catch (InterruptedException e) {
                    return;
                }
                if (exited.getCount() == 0) return;
                Entry e = entry;
                if (e == null) return;
                try {
                    if (!Files.exists(ProcessLedger.entryPath(cfg.stateDir, e.sessionId()))) return;
                    ProcessLedger.write(cfg.stateDir, e.withLastSeen(OsProc.now()));
                } catch (IOException | RuntimeException ex) {
                    return;
                }
            }
        });
    }

    /** Ends the child cleanly: stdin EOF (the driver exits on it), a short wait, then kill; the ledger entry is removed. Idempotent. */
    @Override
    public void close() {
        List<Pending> pend;
        List<RunState> rl;
        synchronized (mu) {
            if (closed) {
                awaitExit();
                return;
            }
            closed = true;
            pend = new ArrayList<>(waits.values());
            waits.clear();
            rl = new ArrayList<>(runs.values());
        }
        for (Pending p : pend) p.fut.completeExceptionally(new CodeRuntimeException("coderuntime: session is closed"));
        for (RunState r : rl) r.cancel();
        stop.countDown();
        synchronized (wmu) {
            try {
                stdin.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
        try {
            if (!exited.await(2, TimeUnit.SECONDS)) {
                kill();
                exited.await();
            }
        } catch (InterruptedException e) {
            kill();
            Thread.currentThread().interrupt();
        }
        ProcessLedger.remove(cfg.stateDir, id);
        rt.forget(this);
    }

    // ---- runs --------------------------------------------------------------------

    private RunState newRun(RunOptions o) {
        Duration limit = o.timeout != null && !o.timeout.isZero() && !o.timeout.isNegative() ? o.timeout : cfg.defaultTimeout;
        String rid = Long.toString(nextRun.incrementAndGet());
        RunState st = new RunState(rid, limit, o.tag);
        runs.put(rid, st);
        return st;
    }

    private void finishRun(RunState st) {
        st.done = true;
        st.cancel();
    }

    @Override
    public RunResult run(String src, RunOptions o) {
        if (o == null) o = new RunOptions();
        RunState st = newRun(o);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session", id);
        params.put("run", st.id);
        params.put("src", src);
        params.put("timeout_ms", st.limit.toMillis());
        if (o.input != null) params.put("input", o.input);
        if (o.limits != null && !o.limits.isEmpty()) params.put("limits", o.limits);
        if (o.detach) params.put("detach_ms", o.detachAfter == null ? 0 : o.detachAfter.toMillis());
        Pending p;
        try {
            p = send("run", params);
        } catch (RuntimeException e) {
            finishRun(st);
            throw e;
        }
        daemon("coderuntime-watch-" + id + "-" + st.id, () -> watch(st));
        boolean cancelled = false;
        Map<String, Object> m;
        try {
            try {
                m = awaitReply(p, "run", null, o.cancel, false);
            } catch (CancellationException ce) {
                // The turn was cancelled: stop this run (not the session), then collect its final reply.
                cancelled = true;
                boolean wasInterrupted = Thread.interrupted();
                try {
                    try {
                        request("cancel", EngineRuntime.of("run", st.id), Duration.ofSeconds(3), null);
                    } catch (RuntimeException ignored) {
                        // the final reply below decides
                    }
                    m = awaitReply(p, "run", Duration.ofSeconds(3), null, false);
                } finally {
                    if (wasInterrupted) Thread.currentThread().interrupt();
                }
            }
        } catch (RuntimeException e) {
            finishRun(st);
            throw e;
        }
        RunResult res = parseRun(m);
        res.handle = st.id;
        if (res.detached) {
            st.detached = true;
            return res;
        }
        finishRun(st);
        res.cancelledByCaller = cancelled;
        return res;
    }

    static RunResult parseRun(Map<String, Object> m) {
        RunResult r = new RunResult();
        if (Boolean.TRUE.equals(m.get("detached"))) {
            r.detached = true;
            r.status = "running";
            return r;
        }
        r.status = str(m.get("status"));
        r.error = str(m.get("error"));
        r.limit = str(m.get("limit"));
        r.events = strList(m.get("events"));
        if (m.get("diagnostics") instanceof List<?> ds) {
            r.status = "check";
            r.diagnostics = diags(ds);
        }
        if (Boolean.TRUE.equals(m.get("ok"))) {
            r.status = "done";
            r.done = true;
            r.value = m.get("result");
            return r;
        }
        if (r.status.isEmpty()) r.status = "error";
        r.done = true;
        return r;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : "";
    }

    private static List<String> strList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object x : l) if (x instanceof String s) out.add(s);
        }
        return out;
    }

    private static List<Diagnostic> diags(List<?> ds) {
        List<Diagnostic> out = new ArrayList<>();
        for (Object d : ds) {
            if (!(d instanceof Map<?, ?> dm)) continue;
            int line = dm.get("line") instanceof Number n ? n.intValue() : 0;
            int col = dm.get("col") instanceof Number n ? n.intValue() : 0;
            out.add(new Diagnostic(line, col, str(dm.get("message")), str(dm.get("hint"))));
        }
        return out;
    }

    /**
     * The host-side watchdog for one run. A synchronous infinite loop cannot be interrupted inside
     * the engine and silences the driver entirely, so the host enforces the limit too: limit plus a
     * grace period (the engine's own timer fires first on a healthy child), the clock paused while a
     * waiting call is outstanding. On expiry it probes the run with a poll: no reply means the child
     * is wedged, so it is killed and the session marked lost; a reply means the engine is alive and
     * its own timer is authoritative.
     */
    @SuppressWarnings("unchecked")
    private void watch(RunState st) {
        long limitNs = st.limit.toNanos();
        long deadline = limitNs + cfg.watchdogGrace.toNanos();
        long elapsed = 0;
        long last = System.nanoTime();
        while (true) {
            try {
                if (stop.await(25, TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException e) {
                return;
            }
            if (exited.getCount() == 0) return;
            long now = System.nanoTime();
            if (st.done) return;
            if (st.waiting.get() <= 0) elapsed += now - last;
            last = now;
            if (elapsed < deadline) continue;
            Map<String, Object> m;
            try {
                m = request("poll", EngineRuntime.of("handle", st.id), Duration.ofSeconds(2), null);
            } catch (RuntimeException e) {
                return; // the session was lost (killed) or is closed
            }
            if (m.get("result") instanceof Map<?, ?> res) {
                if (Boolean.TRUE.equals(res.get("done"))) return;
            } else if (!Boolean.TRUE.equals(m.get("ok"))) {
                return; // the engine no longer knows the run
            }
            elapsed = limitNs; // alive and not finished: give the engine another grace
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Diagnostic> check(String src) {
        Map<String, Object> res = mustOK("check", EngineRuntime.of("src", src));
        return res.get("diagnostics") instanceof List<?> ds ? diags(ds) : new ArrayList<>();
    }

    @Override
    public RunResult poll(String handle, Duration wait) {
        return poll(handle, wait, null);
    }

    @Override
    public RunResult poll(String handle, Duration wait, AtomicBoolean cancel) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("handle", handle);
        long w = wait == null ? 0 : wait.toMillis();
        if (w > 0) p.put("wait_ms", w);
        Map<String, Object> m = request("poll", p, Duration.ofMillis(w).plus(cfg.replyTimeout), cancel);
        if (!Boolean.TRUE.equals(m.get("ok"))) {
            throw new CodeRuntimeException("coderuntime: poll " + handle + ": " + m.get("error"));
        }
        Map<?, ?> v = m.get("result") instanceof Map<?, ?> vm ? vm : Map.of();
        RunResult r = new RunResult();
        r.handle = handle;
        r.status = str(v.get("status"));
        r.done = Boolean.TRUE.equals(v.get("done"));
        r.error = str(v.get("error"));
        r.value = v.get("value");
        r.events = strList(v.get("events"));
        if (r.done) {
            RunState st = runs.get(handle);
            if (st != null) finishRun(st);
        }
        return r;
    }

    @Override
    public boolean cancel(String handle) {
        RunState st = runs.get(handle);
        Map<String, Object> res;
        try {
            res = mustOK("cancel", EngineRuntime.of("run", handle));
        } finally {
            if (st != null) st.cancel();
        }
        return Boolean.TRUE.equals(res.get("cancelled"));
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Var> vars() {
        Map<String, Object> res = mustOK("session.vars", EngineRuntime.of("session", id));
        List<Var> out = new ArrayList<>();
        if (res.get("vars") instanceof List<?> arr) {
            for (Object a : arr) {
                if (a instanceof Map<?, ?> m) out.add(new Var(str(m.get("name")), (Map<String, Object>) m));
            }
        }
        out.sort(java.util.Comparator.comparing(Var::name));
        return out;
    }

    @Override
    public void reset() {
        mustOK("session.reset", EngineRuntime.of("session", id));
    }

    @Override
    public void setOperations(List<Operation> list) {
        setOps(list);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("operations", opsWire(ops.values()));
        if (limits != null) p.put("limits", limits);
        mustOK("create", p);
    }
}
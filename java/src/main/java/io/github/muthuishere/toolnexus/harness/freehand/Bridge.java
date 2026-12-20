package io.github.muthuishere.toolnexus.harness.freehand;

import io.github.muthuishere.toolnexus.ContentPart;
import io.github.muthuishere.toolnexus.LlmClient;
import io.github.muthuishere.toolnexus.RunInfo;
import io.github.muthuishere.toolnexus.Tool;
import io.github.muthuishere.toolnexus.ToolContext;
import io.github.muthuishere.toolnexus.ToolResult;
import io.github.muthuishere.toolnexus.Toolkit;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * The host end of {@code tn-tool}: a private directory holding the script and the request FIFO, and a reader thread
 * that serves requests until {@link #close()}. The script is POSIX sh and needs only mkfifo, cat, rm and base64
 * (SPEC 8D freehand "Bridge transport and gating"). Linux and macOS.
 */
final class Bridge {
    /** The byte-exact tn-tool script (conformance/freehand/tn_tool.json, op script). */
    static final String SCRIPT = loadScript();

    static final String USAGE_LINE = "tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]";
    private static final String CLOSED_REPLY = "tn-tool: bridge closed\n";
    private static final long DRAIN_WINDOW_MS = 150;
    private static final long CLOSE_GRACE_MS = 2000;
    private static final String SENTINEL = "\u0001close";

    private static String loadScript() {
        try (var in = Bridge.class.getResourceAsStream("tn-tool.sh")) {
            if (in == null) throw new IllegalStateException("tn-tool.sh resource missing");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The bridged tools of one run. */
    static final class ToolSet {
        final Toolkit base;
        final Map<String, Tool> byKey = new LinkedHashMap<>();
        final List<String> names = new ArrayList<>(); // code-point order

        ToolSet(Toolkit base, List<Tool> tools) {
            this.base = base;
            for (Tool t : tools) {
                if (byKey.containsKey(t.name())) continue;
                byKey.put(t.name(), t);
                names.add(t.name());
            }
            names.sort(GoJson::compareCodePoints);
        }
    }

    /** What one bash command may reach: the toolset of the run that owns it, its call id (the parent of every bridged call it makes). */
    static final class BridgeRun {
        final ToolSet set;
        final String parent;
        final Function<List<ContentPart>, List<String>> save;
        final RunInfo run;
        final AtomicBoolean done = new AtomicBoolean();
        /** Cancel flags of the bridged calls in flight: set when the bash command ends or the bridge closes. */
        final java.util.Set<AtomicBoolean> cancels = ConcurrentHashMap.newKeySet();

        void cancelAll() {
            for (AtomicBoolean c : cancels) c.set(true);
        }

        BridgeRun(ToolSet set, String parent, Function<List<ContentPart>, List<String>> save, RunInfo run) {
            this.set = set;
            this.parent = parent;
            this.save = save;
            this.run = run;
        }
    }

    /** A registered bash command: its run token, and {@link #leave()} when it has finished. */
    static final class Entry {
        private final String token;
        private final Runnable leave;

        Entry(String token, Runnable leave) {
            this.token = token;
            this.leave = leave;
        }

        String token() { return token; }

        void leave() { leave.run(); }
    }

    /** The reply status line and output of one request. */
    record Reply(BridgeRun run, String status, String out) {}

    private final Path dir;
    private final RandomAccessFile req;
    private final AtomicLong seq;
    private final Function<BridgeRun, LlmClient.Hooks> hooks;
    private final Map<String, BridgeRun> runs = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger inflight = new AtomicInteger();
    private volatile long closedAtMs;
    private final Thread reader;
    private static final SecureRandom RNG = new SecureRandom();

    /** Test seam: a bridge with no pipe, for the host side of one request. */
    Bridge(Path dir, AtomicLong seq, Function<BridgeRun, LlmClient.Hooks> hooks) {
        this.dir = dir;
        this.req = null;
        this.seq = seq;
        this.hooks = hooks;
        this.reader = null;
    }

    private Bridge(Path dir, RandomAccessFile req, AtomicLong seq, Function<BridgeRun, LlmClient.Hooks> hooks) {
        this.dir = dir;
        this.req = req;
        this.seq = seq;
        this.hooks = hooks;
        this.reader = new Thread(this::read, "freehand-bridge-reader");
        this.reader.setDaemon(true);
    }

    static Bridge start(AtomicLong seq, Function<BridgeRun, LlmClient.Hooks> hooks) throws IOException {
        Path tmp = Files.createTempDirectory("toolnexus-freehand-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path dir = tmp.toAbsolutePath().normalize();
        try {
            Path script = dir.resolve("tn-tool");
            Files.write(script, SCRIPT.getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
            Path fifo = dir.resolve("req");
            Process p = new ProcessBuilder("mkfifo", "-m", "600", fifo.toString()).redirectErrorStream(true).start();
            byte[] out = p.getInputStream().readAllBytes();
            try {
                if (p.waitFor() != 0) throw new IOException("mkfifo: " + new String(out, StandardCharsets.UTF_8).trim());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("mkfifo interrupted");
            }
            // read-write: the open never blocks and the reader never sees EOF between writers
            RandomAccessFile raf = new RandomAccessFile(fifo.toFile(), "rw");
            Bridge b = new Bridge(dir, raf, seq, hooks);
            b.reader.start();
            return b;
        } catch (IOException | RuntimeException e) {
            deleteTree(dir);
            throw e instanceof IOException io ? io : new IOException(e);
        }
    }

    String dir() { return dir.toString(); }

    /** Registers one bash command and returns its token; {@code leave} must be called when it has finished. */
    Entry enter(ToolSet set, String parent, Function<List<ContentPart>, List<String>> save, RunInfo run) {
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        String token = RunState.hex(raw);
        BridgeRun r = new BridgeRun(set, parent, save, run);
        runs.put(token, r);
        return new Entry(token, () -> {
            r.done.set(true);
            r.cancelAll();
            runs.remove(token);
        });
    }

    /** Registers a run under a fixed token (the fixture driver). */
    void register(String token, BridgeRun r) { runs.put(token, r); }

    boolean isClosed() { return closed.get(); }

    void markClosed() { closed.set(true); }

    // ---- reading requests ---------------------------------------------------------------------

    private void read() {
        RunInfo.runWith(null, () -> { }); // never inherit a run: this thread outlives the run that started it
        RunInfo.runWith(null, this::readLoop);
    }

    private void readLoop() {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            while (true) {
                int n = req.read(buf);
                if (n < 0) return;
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        String s = line.toString(StandardCharsets.UTF_8);
                        line.reset();
                        if (SENTINEL.equals(s)) return;
                        inflight.incrementAndGet();
                        Thread t = new Thread(() -> {
                            try {
                                handle(s);
                            } finally {
                                inflight.decrementAndGet();
                            }
                        }, "freehand-bridge-call");
                        t.setDaemon(true);
                        t.start();
                    } else {
                        line.write(buf[i]);
                    }
                }
            }
        } catch (IOException ignored) {
            // closed under us
        }
    }

    /** Stops the bridge: in-flight calls are cancelled, a tn-tool that has not opened req yet fails at once, the directory is removed. Call once. */
    void close() {
        closedAtMs = System.currentTimeMillis();
        closed.set(true);
        for (BridgeRun r : runs.values()) r.cancelAll(); // in-flight calls are cancelled
        Path reqPath = dir.resolve("req");
        Path tomb = dir.resolve("req.closed");
        try {
            Files.createSymbolicLink(tomb, Path.of("tn-tool/closed"));
            Files.move(tomb, reqPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(reqPath);
            } catch (IOException ignored) {
                // best effort
            }
        }
        if (req != null) {
            try {
                Thread.sleep(DRAIN_WINDOW_MS); // lines already written are read and answered "bridge closed"
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                req.write((SENTINEL + "\n").getBytes(StandardCharsets.UTF_8)); // wakes the reader
            } catch (IOException ignored) {
                // closed already
            }
            try {
                reader.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                req.close();
            } catch (IOException ignored) {
                // gone
            }
        }
        long until = System.currentTimeMillis() + 5000;
        while (inflight.get() > 0 && System.currentTimeMillis() < until) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (int i = 0; i < 3; i++) { // a dying tn-tool may still be removing its reply FIFO
            if (deleteTree(dir)) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    static boolean deleteTree(Path root) {
        try {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true;
            try (var walk = Files.walk(root)) {
                for (Path p : (Iterable<Path>) walk.sorted(java.util.Comparator.reverseOrder())::iterator) {
                    Files.deleteIfExists(p);
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private boolean inDir(String p, String prefix) {
        Path path = Path.of(p).normalize();
        return path.getParent() != null && path.getParent().equals(dir) && path.getFileName().toString().startsWith(prefix);
    }

    private void handle(String line) {
        int tab = line.indexOf('\t');
        if (tab < 0) return;
        String replyPath = line.substring(0, tab), payload = line.substring(tab + 1);
        if (!inDir(replyPath, "r.")) return; // no reply path we may write to
        byte[] body = null;
        String err = null;
        if (payload.startsWith("@")) {
            String qp = payload.substring(1);
            Path q = Path.of(qp);
            try {
                if (!inDir(qp, "q.") || !Files.readAttributes(q, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
                    err = "bad request file";
                } else {
                    body = Files.readAllBytes(q);
                    Files.deleteIfExists(q);
                }
            } catch (IOException e) {
                err = "bad request file";
            }
        } else {
            try {
                body = Base64.getDecoder().decode(payload);
            } catch (IllegalArgumentException e) {
                err = "bad base64";
            }
        }
        Reply reply = new Reply(null, "exit 2", "tn-tool: bad request\n");
        if (err == null) reply = dispatch(body);
        writeReply(reply.run(), replyPath, (reply.status() + "\n" + reply.out()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Opens tn-tool's reply FIFO for writing (that blocks until the script has opened its end) on a helper thread and
     * writes the reply. A killed tn-tool never opens it, so the wait ends when the bash command has finished, a few
     * seconds after Close, or (a request naming no live command) after five seconds; a blocked open is released by
     * opening the read end ourselves. The path is removed afterwards.
     */
    private void writeReply(BridgeRun run, String path, byte[] data) {
        Path p = Path.of(path);
        try {
            BasicFileAttributes at = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!at.isOther()) return; // not a named pipe
        } catch (IOException e) {
            return;
        }
        AtomicBoolean finished = new AtomicBoolean();
        Thread w = new Thread(() -> {
            try (FileOutputStream out = new FileOutputStream(path)) {
                out.write(data);
            } catch (IOException ignored) {
                // the reader went away
            } finally {
                finished.set(true);
            }
        }, "freehand-bridge-reply");
        w.setDaemon(true);
        w.start();
        long start = System.currentTimeMillis();
        try {
            while (!finished.get()) {
                w.join(20);
                if (finished.get()) break;
                long now = System.currentTimeMillis();
                boolean abandon = run != null ? run.done.get() : now - start > 5000;
                if (closed.get() && now - closedAtMs > CLOSE_GRACE_MS) abandon = true;
                if (abandon) {
                    release(path);
                    w.join(500);
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            release(path);
        } finally {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // gone
            }
        }
    }

    /** Releases a writer blocked in open(): opens the read end ourselves, then closes it. */
    private static void release(String path) {
        Thread t = new Thread(() -> {
            try (var in = new java.io.FileInputStream(path)) {
                in.available();
            } catch (IOException ignored) {
                // nothing was waiting
            }
        }, "freehand-bridge-release");
        t.setDaemon(true);
        t.start();
        try {
            t.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- dispatch -----------------------------------------------------------------------------

    /** Runs one request and returns the reply status line and output. */
    @SuppressWarnings("unchecked")
    Reply dispatch(byte[] bodyBytes) {
        // The script puts "args" last and its value raw (the model's text); split it off so a malformed value is
        // reported as such and not as a bad request.
        String s = new String(bodyBytes, StandardCharsets.UTF_8);
        String rawArgs = "";
        boolean hasArgs = false;
        int i = s.indexOf(",\"args\":");
        if (i >= 0 && s.endsWith("}")) {
            rawArgs = s.substring(i + 8, s.length() - 1);
            s = s.substring(0, i) + "}";
            hasArgs = true;
        }
        String op, name, run;
        try {
            Object o = GoJson.parse(s);
            if (!(o instanceof Map<?, ?> m)) return new Reply(null, "exit 2", USAGE_LINE + "\n");
            op = str(m, "op");
            name = str(m, "name");
            run = str(m, "run");
        } catch (RuntimeException e) {
            return new Reply(null, "exit 2", USAGE_LINE + "\n");
        }
        if (closed.get()) return new Reply(null, "err", CLOSED_REPLY);
        BridgeRun br = runs.get(run);
        if (br == null) return new Reply(null, "exit 2", "tn-tool: no tool bridge in this shell\n");
        ToolSet set = br.set;
        switch (op) {
            case "list": {
                StringBuilder sb = new StringBuilder();
                for (String n : set.names) {
                    if (!n.startsWith(name)) continue;
                    sb.append(n).append(" - ").append(listDesc(set.byKey.get(n).description())).append('\n');
                }
                return new Reply(br, "ok", sb.toString());
            }
            case "help": {
                Tool t = set.byKey.get(name);
                if (t == null) return unknown(br, name);
                Map<String, Object> schema = t.inputSchema();
                return new Reply(br, "ok", t.name() + "\n" + t.description() + "\n"
                        + (schema == null ? "{}" : GoJson.compact(schema, true, false)) + "\n");
            }
            case "call": {
                Tool t = set.byKey.get(name);
                if (t == null) return unknown(br, name);
                Map<String, Object> args = new LinkedHashMap<>();
                if (hasArgs) {
                    Object v;
                    try {
                        v = GoJson.parse(rawArgs);
                    } catch (RuntimeException e) {
                        String d = e.getMessage() == null ? "invalid" : e.getMessage().split("\n")[0].replace(')', ']');
                        return new Reply(br, "exit 2", "tn-tool: invalid JSON arguments: " + d + "\n");
                    }
                    if (!(v instanceof Map<?, ?> m)) return new Reply(br, "exit 2", "tn-tool: invalid JSON arguments: not a JSON object\n");
                    args = (Map<String, Object>) m;
                }
                ToolResult res;
                try {
                    res = call(br, t, args);
                } catch (HookError he) {
                    return new Reply(br, "exit 1", "tn-tool: hook error: " + he.getMessage() + "\n");
                } catch (PendingException pe) {
                    return new Reply(br, "exit 1", "tn-tool: " + t.name() + " needs host input and cannot run from bash\n");
                }
                if (closed.get()) return new Reply(br, "err", CLOSED_REPLY);
                String out = withPartLines(res.output(), br, res.parts());
                return new Reply(br, res.isError() ? "err" : "ok", out);
            }
            default:
                return new Reply(br, "exit 2", USAGE_LINE + "\n");
        }
    }

    private static String str(Map<?, ?> m, String k) {
        Object v = m.get(k);
        if (v == null) return "";
        if (!(v instanceof String s)) throw new IllegalArgumentException(k);
        return s;
    }

    private static Reply unknown(BridgeRun br, String name) {
        return new Reply(br, "exit 2", "tn-tool: unknown tool " + name + "\n");
    }

    private static final class HookError extends RuntimeException {
        HookError(String m) {
            super(m, null, false, false);
        }
    }

    private static final class PendingException extends RuntimeException {
        PendingException() {
            super("pending", null, false, false);
        }
    }

    /**
     * Runs one bridged call the way the client loop runs a model tool call: beforeTool (the host's permission gate: it
     * may deny, answer or rewrite args), execute (callId = the bridged id), afterTool. Its id is &lt;parent&gt;.&lt;n&gt; and
     * parentId is the bash call id. It is cancelled with the bash command and by Close. A hook error is non-fatal; a
     * suspension skips afterTool. No tool metric is emitted.
     */
    private ToolResult call(BridgeRun run, Tool t, Map<String, Object> args) {
        AtomicBoolean cancel = new AtomicBoolean();
        run.cancels.add(cancel);
        if (closed.get() || run.done.get()) cancel.set(true);
        try {
            return callCancellable(run, t, args, cancel);
        } finally {
            run.cancels.remove(cancel);
        }
    }

    private ToolResult callCancellable(BridgeRun run, Tool t, Map<String, Object> args, AtomicBoolean cancel) {
        String id = run.parent + "." + seq.incrementAndGet();
        LlmClient.Hooks h = hooks.apply(run);
        if (h != null && h.beforeTool != null) {
            LlmClient.ToolOverride ov;
            try {
                ov = h.beforeTool.apply(new LlmClient.BeforeToolEvent(t.name(), args, id, 0, t.hints(), run.parent));
            } catch (RuntimeException e) {
                throw new HookError(String.valueOf(e.getMessage()));
            }
            if (ov != null) {
                if (ov.result() != null) return ov.result(); // denied or answered by the gate; the tool does not run
                if (ov.args() != null) args = ov.args();
            }
        }
        Tool cur = run.set.base == null ? null : run.set.base.get(t.name());
        if (cur == null) return ToolResult.error("Unknown tool: " + t.name());
        if (args == null) args = new LinkedHashMap<>();
        ToolResult res;
        try {
            res = cur.execute(args, new ToolContext(null, cancel, null, id));
        } catch (RuntimeException e) {
            res = ToolResult.error("tool " + t.name() + " panicked: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
        }
        if (ToolResult.pendingOf(res) != null) throw new PendingException();
        if (h != null && h.afterTool != null) {
            LlmClient.ToolOverride ov;
            try {
                ov = h.afterTool.apply(new LlmClient.AfterToolEvent(t.name(), args, res, id, 0, run.parent));
            } catch (RuntimeException e) {
                throw new HookError(String.valueOf(e.getMessage()));
            }
            if (ov != null && ov.result() != null) res = ov.result();
        }
        return res;
    }

    /** The first description line, trimmed, capped at 120 code points with "…" appended only when cut. */
    static String listDesc(String d) {
        String first = d == null ? "" : d;
        int nl = first.indexOf('\n');
        if (nl >= 0) first = first.substring(0, nl);
        first = goTrim(first);
        if (first.codePointCount(0, first.length()) > 120) return first.substring(0, first.offsetByCodePoints(0, 120)) + "…";
        return first;
    }

    /** Go's strings.TrimSpace (Unicode white space). */
    private static String goTrim(String s) {
        int a = 0, b = s.length();
        while (a < b && isSpace(s.codePointAt(a))) a += Character.charCount(s.codePointAt(a));
        while (b > a && isSpace(s.codePointBefore(b))) b -= Character.charCount(s.codePointBefore(b));
        return s.substring(a, b);
    }

    private static boolean isSpace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85 || c == 0xA0;
    }

    /** Appends one announcement line per saved non-text part after a bridged tool's text output. */
    private static String withPartLines(String out, BridgeRun run, List<ContentPart> parts) {
        if (parts == null || parts.isEmpty() || run == null || run.save == null) return out;
        List<String> lines = run.save.apply(parts);
        if (lines.isEmpty()) return out;
        if (!out.isEmpty() && !out.endsWith("\n")) out += "\n";
        return out + String.join("\n", lines) + "\n";
    }
}

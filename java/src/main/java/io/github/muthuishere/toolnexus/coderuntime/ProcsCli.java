package io.github.muthuishere.toolnexus.coderuntime;

import io.github.muthuishere.toolnexus.Json;

import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code procs list|reap}: the process-ledger entry point (Java has no toolnexus CLI, so this is a
 * small main over {@link ProcessLedger}; the library API is the primary surface).
 *
 * <pre>
 * java -cp toolnexus.jar io.github.muthuishere.toolnexus.coderuntime.ProcsCli list [--json] [--state-dir DIR]
 * java -cp toolnexus.jar io.github.muthuishere.toolnexus.coderuntime.ProcsCli reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]
 * </pre>
 */
public final class ProcsCli {
    private ProcsCli() {}

    static final String USAGE = "toolnexus procs - the code-runtime process ledger (node/bun children started by codemode hosts)\n\n"
            + "Usage:\n"
            + "  procs list [--json] [--state-dir DIR]\n"
            + "  procs reap [--older-than 1h] [--dry-run] [--json] [--state-dir DIR]\n\n"
            + "reap kills children whose host is dead (and, with --older-than, children whose host\n"
            + "has not refreshed its entry for that long). It never touches a live host's fresh\n"
            + "children, and it kills a process only when its start time matches the ledger, so a\n"
            + "reused pid is left alone.\n";

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Runs the command and returns the exit code (0 ok, 1 failure, 2 usage). */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || args[0].startsWith("-")) {
            err.print(USAGE);
            return 2;
        }
        String verb = args[0];
        boolean asJson = false;
        boolean dry = false;
        String stateDir = "";
        Duration older = Duration.ZERO;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--json" -> asJson = true;
                case "--dry-run" -> dry = true;
                case "--state-dir" -> {
                    if (++i >= args.length) return usage(err);
                    stateDir = args[i];
                }
                case "--older-than" -> {
                    if (++i >= args.length) return usage(err);
                    try {
                        older = parseDuration(args[i]);
                    } catch (RuntimeException e) {
                        err.println("invalid --older-than \"" + args[i] + "\"");
                        return 2;
                    }
                }
                default -> {
                    return usage(err);
                }
            }
        }
        switch (verb) {
            case "list" -> {
                List<ProcInfo> procs = ProcessLedger.list(stateDir);
                if (asJson) return printJson(out, procs.stream().map(ProcInfo::toMap).toList());
                if (procs.isEmpty()) {
                    out.println("no tracked processes");
                    return 0;
                }
                out.printf("%-8s %-6s %-9s %-8s %-9s %s%n", "PID", "RUNTIME", "HOST", "CHILD", "AGE", "SESSION");
                for (ProcInfo p : procs) {
                    out.printf("%-8d %-6s %-9s %-8s %-9s %s%n", p.entry().pid(), p.entry().runtime(),
                            state(p.hostAlive(), p.current(), "host"), state(p.childAlive(), false, "child"),
                            age(p.entry().startedAt()), p.entry().sessionId());
                }
                return 0;
            }
            case "reap" -> {
                List<ReapResult> res = ProcessLedger.reapStale(stateDir, older, dry);
                if (asJson) return printJson(out, res.stream().map(ReapResult::toMap).toList());
                if (res.isEmpty()) {
                    out.println("nothing to reap");
                    return 0;
                }
                for (ReapResult r : res) {
                    out.printf("%-12s pid %-7d %-5s %s (%s)%n", r.action(), r.proc().entry().pid(), r.proc().entry().runtime(),
                            r.proc().entry().sessionId(), r.reason());
                }
                return 0;
            }
            default -> {
                err.println("unknown procs verb \"" + verb + "\"\n\n" + USAGE);
                return 2;
            }
        }
    }

    private static int usage(PrintStream err) {
        err.print(USAGE);
        return 2;
    }

    private static int printJson(PrintStream out, List<Map<String, Object>> v) {
        out.println(Json.pretty(new ArrayList<>(v)));
        return 0;
    }

    private static String state(boolean alive, boolean current, String what) {
        if (current) return "this host";
        if (alive) return "alive";
        return "host".equals(what) ? "dead" : "gone";
    }

    private static String age(String startedAt) {
        try {
            return Duration.between(Instant.parse(startedAt), Instant.now()).withNanos(0).toString().substring(2).toLowerCase();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /** 90s, 5m, 1h, 2h30m (Go duration style, without fractions). */
    static Duration parseDuration(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)([smh])").matcher(s);
        long ms = 0;
        int end = 0;
        while (m.find()) {
            if (m.start() != end) throw new IllegalArgumentException(s);
            long n = Long.parseLong(m.group(1));
            ms += switch (m.group(2)) {
                case "h" -> n * 3_600_000L;
                case "m" -> n * 60_000L;
                default -> n * 1000L;
            };
            end = m.end();
        }
        if (end == 0 || end != s.length()) throw new IllegalArgumentException(s);
        return Duration.ofMillis(ms);
    }
}

package io.github.muthuishere.toolnexus.coderuntime;

import java.nio.file.Path;
import java.util.function.Function;

/** The toolnexus state directory (driver copy, process ledger). */
public final class StateDir {
    private StateDir() {}

    /**
     * {@code TOOLNEXUS_STATE_DIR}, else {@code XDG_STATE_HOME/toolnexus}, else
     * {@code ~/Library/Application Support/toolnexus} (macOS), {@code %LOCALAPPDATA%\toolnexus}
     * (Windows), {@code ~/.local/state/toolnexus}.
     */
    public static String resolve() {
        return resolve(System::getenv, System.getProperty("os.name", ""), System.getProperty("user.home", ""));
    }

    public static String resolve(Function<String, String> env, String os, String home) {
        String d = env.apply("TOOLNEXUS_STATE_DIR");
        if (d != null && !d.isEmpty()) return d;
        String lower = os == null ? "" : os.toLowerCase();
        boolean windows = lower.contains("win");
        boolean mac = lower.contains("mac") || lower.contains("darwin");
        if (windows) {
            String la = env.apply("LOCALAPPDATA");
            if (la != null && !la.isEmpty()) return Path.of(la, "toolnexus").toString();
        } else {
            String x = env.apply("XDG_STATE_HOME");
            if (x != null && !x.isEmpty()) return Path.of(x, "toolnexus").toString();
        }
        if (home == null || home.isEmpty()) return Path.of(System.getProperty("java.io.tmpdir"), "toolnexus").toString();
        if (mac) return Path.of(home, "Library", "Application Support", "toolnexus").toString();
        if (windows) return Path.of(home, "AppData", "Local", "toolnexus").toString();
        return Path.of(home, ".local", "state", "toolnexus").toString();
    }

    /** Where the process ledger keeps one JSON file per engine child. */
    public static Path procsDir(String stateDir) {
        String s = stateDir == null || stateDir.isEmpty() ? resolve() : stateDir;
        return Path.of(s, "procs");
    }
}

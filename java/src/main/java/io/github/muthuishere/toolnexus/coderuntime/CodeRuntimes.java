package io.github.muthuishere.toolnexus.coderuntime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves engines ("node", "bun", "auto") and holds the registry of runtimes. Creation fails at
 * once with a {@link RuntimeUnavailableException} when the engine is missing or too old.
 */
public final class CodeRuntimes {
    private CodeRuntimes() {}

    /** The protocol version this package speaks. */
    public static final int PROTOCOL_VERSION = 1;

    /**
     * The oldest engines the driver is supported on. node: the driver header requires &gt;=18. bun:
     * 1.3.14 is the oldest version run against the 42 conformance cases.
     */
    public static final Map<String, String> MIN_VERSIONS = Map.of("node", "18.0.0", "bun", "1.3.14");

    private static final Map<String, Function<Config, CodeRuntime>> REG = new ConcurrentHashMap<>();

    static {
        for (String n : new String[] {"node", "bun"}) {
            register(n, cfg -> new EngineRuntime(resolve(n, cfg), cfg));
        }
        register("auto", cfg -> {
            List<String> errs = new ArrayList<>();
            for (String n : new String[] {"node", "bun"}) {
                try {
                    return new EngineRuntime(resolve(n, cfg), cfg);
                } catch (RuntimeUnavailableException e) {
                    errs.add(e.getMessage());
                }
            }
            throw new RuntimeUnavailableException("auto", "missing", "", "", "no usable engine: " + String.join("; ", errs), null);
        });
    }

    /** Adds a runtime under {@code name} (replacing an earlier one). */
    public static void register(String name, Function<Config, CodeRuntime> factory) {
        REG.put(name, factory);
    }

    public static List<String> names() {
        return new ArrayList<>(new TreeMap<>(REG).keySet());
    }

    /** Resolves the runtime registered under {@code name} ("node", "bun", "auto"; "" is auto). */
    public static CodeRuntime create(String name, Config cfg) {
        if (name == null || name.isEmpty()) name = "auto";
        Function<Config, CodeRuntime> f = REG.get(name);
        if (f == null) {
            throw new CodeRuntimeException("coderuntime: unknown runtime \"" + name + "\" (registered: " + String.join(", ", names()) + ")");
        }
        return f.apply(cfg == null ? new Config() : cfg);
    }

    /** A resolved engine binary. */
    record Engine(String name, String path, String version) {}

    private static final Pattern SEMVER = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");

    /** major.minor.patch from "v26.7.0", "1.4.3" or "bun 1.4.3 (x)"; null when there is none. */
    static int[] parseVersion(String s) {
        Matcher m = SEMVER.matcher(s == null ? "" : s);
        if (!m.find()) return null;
        int[] v = new int[3];
        for (int i = 0; i < 3; i++) {
            if (m.group(i + 1) != null) v[i] = Integer.parseInt(m.group(i + 1));
        }
        return v;
    }

    static boolean versionLess(int[] a, int[] b) {
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) return a[i] < b[i];
        }
        return false;
    }

    static Engine resolve(String name, Config cfg) {
        String bin = cfg.command != null && !cfg.command.isEmpty() ? cfg.command : name;
        String path = cfg.effectiveLookPath().find(bin);
        if (path == null) {
            throw new RuntimeUnavailableException(name, "missing", "", "", "executable \"" + bin + "\" not found in PATH", null);
        }
        String text;
        try {
            text = cfg.effectiveExec().run(path, "--version").trim();
        } catch (Exception e) {
            throw new RuntimeUnavailableException(name, "broken", "", "", bin + " --version: " + e.getMessage(), e);
        }
        int[] v = parseVersion(text);
        if (v == null) {
            throw new RuntimeUnavailableException(name, "broken", "", "", bin + " --version printed \"" + text + "\"", null);
        }
        String min = MIN_VERSIONS.get(name);
        if (min != null && versionLess(v, parseVersion(min))) {
            throw new RuntimeUnavailableException(name, "too-old", v[0] + "." + v[1] + "." + v[2], min, "", null);
        }
        return new Engine(name, path, v[0] + "." + v[1] + "." + v[2]);
    }
}

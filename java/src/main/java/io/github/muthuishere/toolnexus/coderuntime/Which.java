package io.github.muthuishere.toolnexus.coderuntime;

import java.io.File;

/** Binary lookup on PATH. */
public final class Which {
    private Which() {}

    /** The absolute path of {@code name} on {@code pathEnv} (null = the process's PATH), or null when absent. */
    public static String find(String name, String pathEnv) {
        if (name == null || name.isEmpty()) return null;
        if (name.contains("/") || name.contains(File.separator)) {
            File f = new File(name);
            return f.isFile() && f.canExecute() ? f.getAbsolutePath() : null;
        }
        String p = pathEnv != null ? pathEnv : System.getenv("PATH");
        if (p == null) return null;
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String dir : p.split(File.pathSeparator)) {
            if (dir.isEmpty()) continue;
            File f = new File(dir, name);
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            if (windows) {
                File e = new File(dir, name + ".exe");
                if (e.isFile()) return e.getAbsolutePath();
            }
        }
        return null;
    }

    public static String find(String name) {
        return find(name, null);
    }
}

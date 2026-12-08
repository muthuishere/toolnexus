package io.github.muthuishere.toolnexus.coderuntime;

import java.util.ArrayList;
import java.util.List;

/**
 * The outcome of a run or a poll. {@code status} is one of running, done, error, cancelled, timeout,
 * limit or check (pre-flight diagnostics, nothing ran).
 */
public final class RunResult {
    public String status = "";
    public boolean done;
    public boolean detached;
    public String handle = "";
    public Object value;
    public String error = "";
    public List<String> events = new ArrayList<>();
    public List<Diagnostic> diagnostics = new ArrayList<>();
    public String limit = "";
    /** True when the caller cancelled (interrupt or {@link RunOptions#cancel}) and the run was stopped for that. */
    public boolean cancelledByCaller;
}

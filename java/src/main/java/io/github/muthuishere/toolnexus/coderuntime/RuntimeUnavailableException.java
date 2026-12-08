package io.github.muthuishere.toolnexus.coderuntime;

/** An engine is not usable. Thrown at creation, before any script runs. */
public final class RuntimeUnavailableException extends CodeRuntimeException {
    private final String runtime;
    private final String reason;
    private final String version;
    private final String min;

    /** @param reason "missing", "too-old" or "broken" */
    public RuntimeUnavailableException(String runtime, String reason, String version, String min, String detail, Throwable cause) {
        super(message(runtime, reason, version, min, detail), cause);
        this.runtime = runtime;
        this.reason = reason;
        this.version = version;
        this.min = min;
    }

    private static String message(String runtime, String reason, String version, String min, String detail) {
        switch (reason) {
            case "too-old":
                return "coderuntime: runtime \"" + runtime + "\" version " + version + " is below the minimum " + min;
            case "missing":
                return "coderuntime: runtime \"" + runtime + "\" not found on PATH: " + detail;
            default:
                return "coderuntime: runtime \"" + runtime + "\" unusable: " + detail;
        }
    }

    public String runtime() { return runtime; }

    /** "missing", "too-old" or "broken". */
    public String reason() { return reason; }

    public String version() { return version; }

    public String min() { return min; }
}

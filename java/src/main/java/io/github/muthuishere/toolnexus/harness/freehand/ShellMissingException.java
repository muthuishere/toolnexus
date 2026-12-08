package io.github.muthuishere.toolnexus.harness.freehand;

/** The configured shell is not installed. Thrown at creation, not on the model's first call. */
public final class ShellMissingException extends RuntimeException {
    private final String shell;

    public ShellMissingException(String shell) {
        super("toolnexus/freehand: shell \"" + shell + "\" not found on PATH");
        this.shell = shell;
    }

    public String shell() { return shell; }
}

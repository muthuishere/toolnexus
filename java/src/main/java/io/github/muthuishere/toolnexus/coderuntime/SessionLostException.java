package io.github.muthuishere.toolnexus.coderuntime;

/**
 * The engine child died or was killed by the host watchdog; the session's scope is gone and the
 * session must be reopened.
 */
public final class SessionLostException extends CodeRuntimeException {
    private final String session;
    private final String reason;
    private final boolean timeout;

    public SessionLostException(String session, String reason, boolean timeout) {
        super("coderuntime: session " + session + " lost: " + reason);
        this.session = session;
        this.reason = reason;
        this.timeout = timeout;
    }

    public String session() { return session; }

    public String reason() { return reason; }

    /** True when the host watchdog killed an unresponsive child. */
    public boolean timeout() { return timeout; }
}

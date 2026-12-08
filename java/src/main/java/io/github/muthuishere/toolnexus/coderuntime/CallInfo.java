package io.github.muthuishere.toolnexus.coderuntime;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Attributes one operation call to the run and session that made it. {@code tag} is whatever the
 * caller put in {@link RunOptions#tag} (the codemode adapter uses it for the REPL call id).
 * {@code cancelled} flips when the run is stopped or finished; the calling thread is interrupted too.
 */
public record CallInfo(long id, String run, String session, String name, String tag, AtomicBoolean cancelled) {}

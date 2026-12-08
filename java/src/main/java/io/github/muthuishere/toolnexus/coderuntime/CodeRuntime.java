package io.github.muthuishere.toolnexus.coderuntime;

import java.util.List;

/** A resolved engine ready to open sessions. */
public interface CodeRuntime extends AutoCloseable {
    String name();

    String version();

    Session open(List<Operation> ops, SessionOptions o);

    /** Ends every session this runtime opened. Idempotent. */
    @Override
    void close();
}

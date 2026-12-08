package io.github.muthuishere.toolnexus;

import java.util.List;

/** A harness name is not registered. Thrown at client creation, naming the missing harness. */
public final class UnknownHarnessException extends RuntimeException {
    private final String harnessName;
    private final List<String> registered;

    public UnknownHarnessException(String name, List<String> registered) {
        super("toolnexus: unknown harness \"" + name + "\" (registered: " + registered + ")");
        this.harnessName = name;
        this.registered = registered;
    }

    public String harnessName() { return harnessName; }

    public List<String> registered() { return registered; }
}

package io.github.muthuishere.toolnexus;

/** A harness is built for another {@link Harness#API}. */
public final class HarnessApiException extends RuntimeException {
    public HarnessApiException(String name, int got, int want) {
        super("toolnexus: harness \"" + name + "\" targets harnessApi " + got + ", this build is " + want);
    }
}

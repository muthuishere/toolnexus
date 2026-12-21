package io.github.muthuishere.toolnexus;

/**
 * SPEC 8D.1, optional: a {@link Harness} that also implements this gets the run's {@link RunInfo} when the
 * loop builds the run's toolkit, in place of {@link Harness#tools}.
 */
public interface RunTools {
    Toolkit toolsForRun(RunInfo run, Toolkit base);
}

package io.github.monadrome.parallelinscope;

import org.jetbrains.lincheck.LincheckSettings;
import org.jetbrains.lincheck.LincheckSettings.MemoryModel;
import org.jetbrains.lincheck.LincheckSettings.TestingStrategy.ModelChecking;

/**
 * Each call returns fresh {@link LincheckSettings} so using the fluent setters in one test
 * cannot change another test's settings.
 */
final class LincheckModels {

    /**
     * Five invocations missed a lost update that 10,000 reproduced. Before lowering the count,
     * reintroduce the bug and verify that the smaller count still exposes it.
     */
    static final int INVOCATIONS = 10_000;

    private LincheckModels() {}

    /**
     * Model checking under sequential consistency: every execution is an interleaving of the
     * threads' operations, and plain fields behave as if they were {@code volatile}.
     */
    static LincheckSettings sequentialConsistency() {
        return new LincheckSettings().strategy(new ModelChecking());
    }

    /**
     * Model checking under the relaxed Java Memory Model: a read may also return a write that no
     * happens-before edge orders before it, so a missing {@code volatile} or a weaker access mode
     * changes the explored outcomes.
     *
     * <p>The relaxed model runs on Lincheck's event-structure search, which never times out a
     * timed park. Code that leaves a park only through its timeout, such as a {@code parkNanos}
     * polling loop that no thread unparks, hangs under it; use {@link #sequentialConsistency()}
     * for such code.
     */
    static LincheckSettings relaxedJava() {
        return new LincheckSettings().strategy(new ModelChecking().memoryModel(MemoryModel.RelaxedJava));
    }
}

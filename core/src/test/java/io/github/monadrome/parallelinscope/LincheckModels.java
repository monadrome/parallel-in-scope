package io.github.monadrome.parallelinscope;

import org.jetbrains.lincheck.LincheckSettings;
import org.jetbrains.lincheck.LincheckSettings.MemoryModel;
import org.jetbrains.lincheck.LincheckSettings.TestingStrategy.ModelChecking;

/**
 * Lincheck settings shared by the {@code *LincheckTest} classes, built with the fluent setters of
 * {@link LincheckSettings} (see {@code verification/lincheck.md}).
 *
 * <p>Each call returns a fresh settings object, so a test that adjusts its copy does not affect
 * another test.
 */
final class LincheckModels {

    /**
     * Invocations per Lincheck test. An early probe with 5 invocations missed a lost update that
     * 10,000 reproduced; lower it only after proving the smaller count still finds the race under a
     * deliberate break (see {@code verification/lincheck.md}).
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

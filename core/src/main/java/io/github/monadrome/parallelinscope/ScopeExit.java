package io.github.monadrome.parallelinscope;

import java.time.Duration;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The synchronous end of one started scope. Its coordinator supplies the logical
 * decision, observation barriers and snapshot. Only the caller waits and freezes.
 *
 * @param <D> input to freezing once logical results are ready
 * @param <R> frozen result
 */
final class ScopeExit<D, R> {
    @FunctionalInterface
    interface Observations {
        /**
         * Wait uninterruptibly for every required observation and restore any interrupt.
         * Return true if all were published, or false if one exhausted the budget
         * shared with execution exit. Never restart the clock for a later observation.
         */
        boolean await(long budgetNanos, long startNanos);
    }

    @FunctionalInterface
    interface Freeze<D, R> {
        /** Sample only available observations. A later exit cannot undo a cleanup timeout. */
        R snapshot(D decision, boolean cleanupTimedOut);
    }

    private final String name;
    private final @Nullable CancellationToken token;
    private final @Nullable Duration closeGrace;
    private final ExecutionExitTracker executions;
    private final BindingLifetime bindings;
    private final Supplier<D> outcome;
    private final Observations observations;
    private final Freeze<D, R> freeze;

    ScopeExit(
            String name,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            ExecutionExitTracker executions,
            BindingLifetime bindings,
            Supplier<D> outcome,
            Observations observations,
            Freeze<D, R> freeze) {
        this.name = name;
        this.token = token;
        this.closeGrace = closeGrace;
        this.executions = executions;
        this.bindings = bindings;
        this.outcome = outcome;
        this.observations = observations;
        this.freeze = freeze;
    }

    /** Internal runs without an owning runtime have no diagnostic channel. */
    R finish(@Nullable ScopeTiming timing) {
        return finish(null, timing);
    }

    /**
     * Wait for the decision, then allow one cleanup budget before freezing the result.
     * Both waits restore interrupts without cancelling work. Assembly contributes
     * only to the total caller time. Revoke bindings on every exit, including
     * failure, before requesting a best-effort warning for a cleanup timeout.
     */
    R finish(@Nullable ParRuntime runtime, @Nullable ScopeTiming timing) {
        Cleanup cleanup = null;
        try {
            D decision = outcome.get();
            cleanup = awaitCleanup(executions, token, closeGrace, observations, timing);
            return ScopeTiming.frozen(timing, freeze.snapshot(decision, cleanup.timedOut()));
        } finally {
            bindings.close();
            if (cleanup != null && cleanup.timedOut() && runtime != null) {
                runtime.warnCleanupTimeout(name, cleanup.exited, cleanup.published);
            }
        }
    }

    /** The last admission failed while returning this run. No caller can consume a result. */
    void finishUndelivered(ParRuntime runtime) {
        finishUndelivered(runtime, name, executions, token, closeGrace, bindings, observations);
    }

    /** Also covers a partial handoff where no complete run could be returned. */
    static void finishUndelivered(
            ParRuntime runtime,
            String name,
            ExecutionExitTracker executions,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            BindingLifetime bindings,
            Observations observations) {
        Cleanup cleanup;
        try {
            cleanup = awaitCleanup(executions, token, closeGrace, observations, null);
        } finally {
            // Even submitting a warning can run application thread-local inheritance code.
            bindings.close();
        }
        if (cleanup.timedOut()) {
            runtime.warnIncompleteCleanup(
                    name, cleanup.exited, cleanup.published, executions.unexitedExecutionSummary());
        }
    }

    /** Visit every signal even after timeout. The whole sequence shares the caller's original budget. */
    static boolean awaitObservations(Iterable<? extends Task<?>> tasks, long budget, long start, String signalName) {
        boolean complete = true;
        for (Task<?> task : tasks) {
            complete &=
                    ExecutionExitTracker.awaitSettledUninterruptibly(task.observationView(), budget, start, signalName);
        }
        return complete;
    }

    private static Cleanup awaitCleanup(
            ExecutionExitTracker executions,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            Observations observations,
            @Nullable ScopeTiming timing) {
        long start = System.nanoTime();
        long budget = ExecutionExitTracker.closeGraceBudgetNanos(closeGrace, token);
        boolean exited = ExecutionExitTracker.awaitSettledUninterruptibly(
                executions.executionExit(), budget, start, "execution-exit signal");
        boolean published = observations.await(budget, start);
        if (timing != null) {
            timing.cleanupFinished(start);
        }
        return new Cleanup(exited, published);
    }

    /** These are the two wait results. Final observations may arrive later during assembly. */
    private static final class Cleanup {
        final boolean exited;
        final boolean published;

        Cleanup(boolean exited, boolean published) {
            this.exited = exited;
            this.published = published;
        }

        boolean timedOut() {
            return !exited || !published;
        }
    }
}

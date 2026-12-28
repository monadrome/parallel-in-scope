package io.github.monadrome.parallelinscope;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Attempt;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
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

    private final String name;
    private final @Nullable CancellationToken token;
    private final @Nullable Duration closeGrace;
    private final ExecutionExitTracker executions;
    private final BindingLifetime bindings;
    private final Supplier<D> awaitDecision;
    private final Observations observations;

    /** After the bounded waits, sample only published observations. Never wait again or cancel work. */
    private final Function<D, R> freeze;

    ScopeExit(
            String name,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            ExecutionExitTracker executions,
            BindingLifetime bindings,
            Supplier<D> awaitDecision,
            Observations observations,
            Function<D, R> freeze) {
        this.name = name;
        this.token = token;
        this.closeGrace = closeGrace;
        this.executions = executions;
        this.bindings = bindings;
        this.awaitDecision = awaitDecision;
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
        return finish(runtime, timing, new ParRuntime.Admission());
    }

    R finish(@Nullable ParRuntime runtime, @Nullable ScopeTiming timing, ParRuntime.Admission admission) {
        Attempt attempt = admission.attempt;
        if (attempt != null) {
            attempt.stage = ScopeLifecycleMetrics.Stage.DECISION;
        }
        D decision;
        try {
            decision = awaitDecision.get();
        } catch (Throwable failure) {
            // Only a broken decision signal can throw here. Task failures are ordinary decisions.
            admission.recover(failure, () -> abort(runtime, admission));
            throw failure;
        }
        Cleanup cleanup = null;
        try {
            if (attempt != null) {
                attempt.stage = ScopeLifecycleMetrics.Stage.CLEANUP;
            }
            cleanup = awaitExitAndObservations(executions, token, closeGrace, observations, timing);
            if (attempt != null) {
                attempt.normal = ScopeLifecycleMetrics.WaitOutcome.of(cleanup.exited, cleanup.published);
                attempt.stage = ScopeLifecycleMetrics.Stage.FREEZE;
            }
            return ScopeTiming.frozen(timing, freeze.apply(decision));
        } finally {
            bindings.close();
            if (cleanup != null && cleanup.timedOut() && runtime != null) {
                runtime.warnCleanupTimeout(name, cleanup.exited, cleanup.published);
            }
        }
    }

    /** Retire a started run that cannot deliver a decision to the caller. */
    void abort(@Nullable ParRuntime runtime) {
        abort(runtime, new ParRuntime.Admission());
    }

    void abort(@Nullable ParRuntime runtime, ParRuntime.Admission admission) {
        abort(runtime, name, executions, token, closeGrace, bindings, observations, admission);
    }

    /** Also covers a partial handoff where no complete run could be returned. */
    static void abort(
            @Nullable ParRuntime runtime,
            String name,
            ExecutionExitTracker executions,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            BindingLifetime bindings,
            Observations observations,
            ParRuntime.Admission admission) {
        Attempt attempt = admission.attempt;
        if (attempt != null) {
            attempt.recovering = true;
        }
        Cleanup cleanup;
        try {
            cleanup = awaitExitAndObservations(executions, token, closeGrace, observations, null);
            if (attempt != null) {
                attempt.recovery = ScopeLifecycleMetrics.WaitOutcome.of(cleanup.exited, cleanup.published);
            }
        } catch (Throwable failure) {
            if (attempt != null) {
                attempt.recoveryFailed = true;
            }
            throw failure;
        } finally {
            // The caller must revoke before a diagnostic can expose this failed handoff.
            bindings.close();
        }
        if (cleanup.timedOut() && runtime != null) {
            runtime.warnIncompleteCleanup(
                    name, cleanup.exited, cleanup.published, executions.unexitedExecutionSummary());
        }
    }

    /** Visit every signal even after timeout. The whole sequence shares the caller's original budget. */
    static boolean awaitObservations(Iterable<? extends Task<?>> tasks, long budget, long start, String signalName) {
        boolean complete = true;
        for (Task<?> task : tasks) {
            complete &= ExecutionExitTracker.awaitSettledUninterruptibly(
                    task.completionFuture(), budget, start, signalName);
        }
        return complete;
    }

    /** Keep any final timing already published at this position, with the result pinned at settlement. */
    static <V> @Nullable TaskExitObservation<V> published(
            ListenableFuture<? extends TaskExitObservation<?>> observation,
            ImmediateResult<V> result,
            String failureMessage) {
        if (!observation.isDone()) {
            return null;
        }
        try {
            return TaskExitObservation.withResult(Verify.verifyNotNull(Futures.getDone(observation)), result);
        } catch (ExecutionException impossible) {
            throw new AssertionError(failureMessage, impossible);
        }
    }

    private static Cleanup awaitExitAndObservations(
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

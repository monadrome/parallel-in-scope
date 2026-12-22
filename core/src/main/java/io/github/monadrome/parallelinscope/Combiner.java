package io.github.monadrome.parallelinscope;

import org.jspecify.annotations.Nullable;

/**
 * Terminal computation of one group run, executed at most once after every plain member has
 * succeeded.
 *
 * <p>Batch combines receive their value list. Group combines receive a {@link GroupValues} snapshot
 * and read member values through their declaration {@link TaskKey} objects. The input exposes
 * values, not task handles for cancellation or orchestration.
 *
 * <p>The combine shares the group's deadline, cooperative cancellation, execution context, TTL
 * replay, and final observation. Its TTL context is captured when the group is admitted. It is
 * submitted to its declared {@link Par}. If the executor throws during handoff, the library
 * records {@link FailureCause.Kind#SUBMISSION_REJECTED} only if the failure claims the pending
 * submission before execution or cancellation does. In a batch, a handoff failure visible when
 * the settlement listener classifies the result takes precedence over cancellation. A later
 * failure record cannot change that result.
 *
 * <p>For a recognized {@link java.util.concurrent.ThreadPoolExecutor}, the combine body cannot
 * run on the submitting thread during handoff. If the pool tries to run it there, as a saturated
 * {@code CallerRunsPolicy} pool can, the inline guard reports {@code SUBMISSION_REJECTED} if
 * it settles the future first. An earlier cancellation keeps its attributed reason.
 * Direct executors retain their inline behavior.
 * Custom executors and handlers may reroute work, so registration does not
 * guarantee ownership of the physical thread that executes the combiner.
 *
 * <p>The execution may capture this run's request and must compute from the member values and those
 * captures. The framework schedules it after the last successful member; the caller need not
 * orchestrate it. The synchronous {@code runAll} waits for its terminal result and attempts bounded
 * cleanup before returning.
 *
 * <p>The declaration key binds the result type at compile time; raw types and unchecked casts are
 * the caller's responsibility. Checked failures are recorded as {@link FailureCause.Kind#USER_CODE_FAILURE}
 * with the original throwable, like a member's failure.
 *
 * @param <V> the input type, such as a batch value list or a group's {@link GroupValues}
 * @param <R> the assembled result type
 */
@FunctionalInterface
public interface Combiner<V, R> {

    /**
     * Computes the terminal value from the successful member values.
     *
     * @param values the non-null aggregate input supplied by the batch or group contract
     * @return the assembled terminal result, possibly null
     * @throws Exception any business failure, recorded as {@link FailureCause.Kind#USER_CODE_FAILURE}
     */
    @Nullable
    R apply(V values) throws Exception;
}

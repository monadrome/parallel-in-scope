package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.CheckReturnValue;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A mapping awaiting a terminal operation on the declaring thread. Starting execution consumes
 * this stage even if admission fails. Every element uses the same application bindings, including
 * later submissions through the parallelism window.
 *
 * @param <R> element result type
 */
@CheckReturnValue
public interface MappedBatch<R> {
    /**
     * Snapshots the inputs, runs the batch and waits synchronously for its frozen, input-ordered
     * results. A null or empty input returns an empty result without submitting any task or
     * registering a cancellation signal. A nested batch inherits cancellation and cannot extend
     * its enclosing deadline. A direct executor or CallerRunsPolicy can run mappers on the caller.
     *
     * <p>Waiting preserves the caller's interrupt flag and does not cancel the batch on interruption.
     * Cleanup is bounded by the configured grace or remaining deadline. Check
     * {@link TaskBatchResult#executionExitConfirmed()} before releasing resources used by tasks.
     *
     * @return one outcome per input position, or an empty result for no inputs
     * @throws NullPointerException if an input element is null
     * @throws IllegalArgumentException if inheriting a timeout without an enclosing task
     * @throws IllegalStateException if stale, called on another thread or the runtime is closed
     */
    TaskBatchResult<R> runAll();

    /**
     * Declares a single terminal task, advancing this stage without starting work. If the
     * arguments are rejected, this stage remains usable. The combiner receives all successful
     * values in input order, including any nulls. See {@link Combiner} for executor handoff
     * and failure behavior.
     *
     * @param <C> the terminal value type
     * @param combinePar the entry in this runtime that executes the combine
     * @param combiner the operation applied to all values in input order, including nulls
     * @return the single-use stage that runs both the mappers and the combine
     * @throws NullPointerException if combinePar or combiner is null
     * @throws IllegalArgumentException if combinePar belongs to another runtime
     * @throws IllegalStateException if stale or called on another thread
     */
    <C> CombinedBatch<R, C> combine(Par combinePar, Combiner<List<@Nullable R>, C> combiner);

    /**
     * Consumes this stage and races for the first k successful input positions in acceptance
     * order. Equal values and successful nulls count separately. Once k wins are accepted or
     * success becomes impossible, the batch cancels the remaining work and waits for frozen
     * results and bounded cleanup. The parallelism limit counts candidates, not winners.
     *
     * <p>The winning positions stay frozen. Unfinished work is interrupted with
     * {@link CancellationReason.Kind#QUORUM_REACHED} after a win. A miss that makes success
     * impossible decides failure or cancellation. A deadline, cancellation signal or enclosing
     * scope can also stop the race. Waiting preserves interruption as in {@link #runAll()}.
     * Inspect {@link BatchRaceResult#executionExitConfirmed()} before releasing shared resources.
     *
     * <p>A nonpositive k or an explicit {@link JoinPolicy#AWAIT_ALL} is rejected without
     * consuming the stage. Input size is checked only after consumption.
     *
     * @param k the required number of successes, from one through the number of input positions
     * @return the race decision, accepted positions and all candidate outcomes
     * @throws NullPointerException if an input element is null
     * @throws IllegalArgumentException if k is outside the input range, the batch is empty,
     *     the policy is AWAIT_ALL or an inherited timeout has no enclosing task
     * @throws IllegalStateException if stale, called on another thread or the runtime is closed
     */
    BatchRaceResult<R> raceK(int k);
}

package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.CheckReturnValue;

/**
 * The final stage of a single-use batch with a terminal combine.
 *
 * @param <R> element result type
 * @param <C> combine result type
 */
@CheckReturnValue
public interface CombinedBatch<R, C> {
    /**
     * Consumes this stage, prepares all mappers and the combine together and waits for frozen
     * results as in {@link MappedBatch#runAll()}. Only a nonempty batch with all elements
     * successful executes the combine. Every task shares the batch deadline, cancellation
     * and application inputs. TTL is captured on the admitting thread. Any non-success skips
     * the combine. With {@link JoinPolicy#AWAIT_ALL}, the remaining elements can still finish.
     * An executor rejection is recorded as {@link FailureCause.Kind#SUBMISSION_REJECTED}.
     * A direct executor can run the combine inline. See {@link Combiner} for the pool guard.
     *
     * @return the input-ordered element outcomes and the terminal combine outcome
     * @throws NullPointerException if an input element is null
     * @throws IllegalArgumentException if the batch is empty or inherits a timeout without an
     *     enclosing task
     * @throws IllegalStateException if stale, called on another thread or the runtime is closed
     */
    BatchCombinedResult<R, C> runAll();
}

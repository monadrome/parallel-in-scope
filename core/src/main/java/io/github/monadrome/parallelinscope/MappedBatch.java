package io.github.monadrome.parallelinscope;

import com.google.errorprone.annotations.CheckReturnValue;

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
     * its enclosing deadline. A direct executor can run mappers on the caller.
     *
     * <p>Waiting preserves the caller's interrupt flag and does not cancel the batch on interruption.
     * Cleanup is bounded by the configured grace or remaining deadline. Check
     * {@link TaskBatchResult#executionExitConfirmed()} before releasing resources used by tasks.
     *
     * @throws NullPointerException if an input element is null
     * @throws IllegalArgumentException if inheriting a timeout without an enclosing task
     * @throws IllegalStateException if stale, called on another thread or the runtime is closed
     */
    TaskBatchResult<R> runAll();
}

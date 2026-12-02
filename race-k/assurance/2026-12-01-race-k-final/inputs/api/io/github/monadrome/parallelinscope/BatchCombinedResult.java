package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import com.google.common.base.Verify;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Frozen terminal data of one {@link Par#mapAndCombine} run: the element batch result plus the
 * terminal combine's own outcome.
 *
 * <p>The terminal combine shares the batch's deadline and cancellation lifecycle: it runs exactly
 * once, only after every element succeeded, and it is cancelled without running when any element
 * failed, was cancelled, or the deadline expired first; under {@link JoinPolicy#AWAIT_ALL} it is
 * cancelled once every element has settled. Its termination is attributed like an
 * element's: {@code FAILED} with a {@code USER_CODE_FAILURE} cause for a business failure of the
 * combiner (the original throwable is preserved) or {@code SUBMISSION_REJECTED} when the combine's
 * own executor rejected it, and {@code CANCELLED} with the matching {@code CancellationReason}
 * (deadline, fail-fast, caller, or parent scope) for the framework paths.
 *
 * <p>The element results keep their full fidelity in {@link #batchResult()}; both the elements and
 * the combine are covered by {@link #executionExitConfirmed()} and {@link #unexitedExecutions()}.
 *
 * @param <E> the element result type
 * @param <C> the terminal combine result type
 */
public final class BatchCombinedResult<E, C> {

    /**
     * The frozen element batch: per-element results, observations, and outcome counts, in input
     * order. A successful element may carry a null value; the list the combiner received
     * preserves those nulls.
     *
     * @return the element batch result
     */
    public TaskBatchResult<E> batchResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal combine's frozen outcome.
     *
     * @return the terminal result
     */
    public ImmediateResult<C> terminalResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the shared three-state termination for elements and the terminal combine.
     */
    public ScopeTermination termination() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal combine's final observation snapshot, or {@code null} when the bounded cleanup
     * wait elapsed before the combine's execution-exit observation was published — the same honesty rule
     * as missing element observations.
     *
     * @return the terminal observation, or {@code null} when unavailable
     */
    @Nullable
    public TaskExitObservation<C> terminal() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The terminal combine's value after passing through {@link #orThrow()}, so an element's
     * failure is reported as itself rather than as the combine's fail-fast cancellation.
     *
     * @return the terminal value, possibly {@code null} on a null combine result
     * @throws CompletionException wrapping the selected failure when it is checked
     * @throws CancellationException when the run did not succeed and no task recorded a failure
     */
    @Nullable
    public C terminalValueOrThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns this result when every element and the combine succeeded; otherwise throws the
     * selected failure. Elements are checked first, exactly as {@link TaskBatchResult#orThrow()};
     * then the combine's own recorded failure ({@code USER_CODE_FAILURE} or {@code
     * SUBMISSION_REJECTED}) is rethrown as-is when unchecked and wrapped in {@link
     * CompletionException} when checked. A combine that ended otherwise throws its {@link
     * CancellationException}.
     *
     * @return this result
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when a selected element or the combine ended cancelled
     */
    @CanIgnoreReturnValue
    public BatchCombinedResult<E, C> orThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Whether every task execution — all elements and the terminal combine — exited within the cleanup
     * budget. See {@link TaskBatchResult#executionExitConfirmed()}.
     *
     * @return {@code true} if every execution exited or was atomically prevented from starting
     */
    public boolean executionExitConfirmed() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The executions still running when the cleanup budget elapsed; see {@link
     * TaskBatchResult#unexitedExecutions()}.
     *
     * @return unfinished execution counts by task name
     */
    public Map<String, Integer> unexitedExecutions() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

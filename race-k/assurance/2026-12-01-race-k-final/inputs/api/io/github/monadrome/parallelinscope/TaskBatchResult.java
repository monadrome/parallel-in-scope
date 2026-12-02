package io.github.monadrome.parallelinscope;

import com.google.common.base.Joiner;
import com.google.common.base.Throwables;
import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Frozen results of a synchronous parallel batch. No accessor waits or cancels work.
 *
 * <p>Aggregate reads follow the same rule as {@link TaskGroupResult}: {@link #orThrow()} is the
 * failure gate, and {@link #valuesOrThrow()} passes through it. The selected failure is the first
 * element in input order whose termination is a failure; it is
 * rethrown as-is when unchecked and wrapped in {@link CompletionException} when checked. A batch
 * that did not succeed without recording such a failure throws {@link CancellationException}.
 *
 * <p>Under {@link JoinPolicy#FAIL_FAST} a failed batch typically holds the failure, the elements
 * that succeeded before it, and siblings cancelled with {@link
 * CancellationReason.Kind#ABORTED_BY_FAIL_FAST}. Under {@link JoinPolicy#AWAIT_ALL} every element
 * holds its own outcome; only a deadline, a {@code cancelOn} source, or an enclosing scope cancels
 * elements.
 *
 * <p>Terminal results do not prove resource release: cancellation can settle before an execution exits.
 * Check executionExitConfirmed before releasing resources shared by this batch's direct executions.
 * Nested calls must separately confirm their own execution exit; confirmation is not transitive.
 * Task-local resources belong in the execution's try-with-resources. This snapshot never discovers or
 * closes user objects.
 */
public final class TaskBatchResult<T> {

    /**
     * Terminal values or failures in input order.
     */
    public List<ImmediateResult<T>> results() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the shared three-state logical termination of this batch scope.
     */
    public ScopeTermination termination() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Final observations in input order; null means execution exit or observation publication was not
     * confirmed before returning. Missing entries remain missing in this frozen snapshot.
     */
    public List<@Nullable TaskExitObservation<T>> completions() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Whether every direct execution exited or was atomically prevented from starting at return.
     */
    public boolean executionExitConfirmed() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Executions whose exit was not confirmed at return, counted by task name.
     */
    public Map<String, Integer> unexitedExecutions() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads every value after passing through {@link #orThrow()}. Success values may be null.
     *
     * @return the values in input order
     * @throws CompletionException wrapping the selected failure when it is checked
     * @throws CancellationException when the batch did not succeed and no element recorded a failure
     */
    public List<@Nullable T> valuesOrThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns this result when every element succeeded; otherwise throws the selected failure. The
     * first failed element in input order is selected
     * and rethrown as-is when unchecked, wrapped in {@link CompletionException} when checked. When
     * no element recorded such a failure, the first non-successful element's cancellation is thrown
     * as a {@link CancellationException}.
     *
     * @return this result
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when no element recorded a failure
     */
    @CanIgnoreReturnValue
    public TaskBatchResult<T> orThrow() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Counts task-level termination branches without conflating cancellation causes.
     */
    public Map<TaskTermination.Kind, Integer> terminationKindCounts() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * The first element in input order whose termination is a failure. Empty when no element
     * recorded a failure, including a batch that ended by deadline or cancellation alone. Locate
     * the element with {@code results().indexOf(...)}.
     *
     * @return the first failed element's result, or empty
     */
    public Optional<ImmediateResult<T>> failedTaskResult() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * A one-line summary for logs: the {@link #terminationKindCounts()} and the first recorded
     * failure's message, as in {@code SUCCESS:2,FAILED:1 | firstException=boom}. The format is
     * diagnostic, not a parsing contract.
     */
    public String reportString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

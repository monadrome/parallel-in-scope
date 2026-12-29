package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Joiner;
import com.google.common.base.Throwables;
import com.google.common.base.Verify;
import com.google.common.collect.EnumMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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
 * <p>{@link #orThrow()} and {@link #valuesOrThrow()} check the frozen elements. They rethrow the
 * first failure in input order as-is when unchecked and wrap a checked failure in
 * {@link CompletionException}. If any element was cancelled and none failed, they throw
 * {@link CancellationException}.
 *
 * <p>When the caller cancels during a terminal combine, {@link #termination()} can record
 * cancellation even though every element succeeded. The element values remain readable.
 * {@link BatchCombinedResult#orThrow()} also checks the combine itself.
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
 *
 * @param <T> the mapped value type for each input position
 */
public final class TaskBatchResult<T> {
    private final String batchName;
    private final ImmutableList<ImmediateResult<T>> results;
    private final List<@Nullable TaskExitObservation<T>> completions;
    private final ImmutableMap<String, Integer> unexitedExecutions;
    private final ScopeTermination termination;

    /** Constructs a batch from settled elements without a scope token. */
    TaskBatchResult(
            String batchName,
            List<ImmediateResult<T>> results,
            List<@Nullable TaskExitObservation<T>> completions,
            Map<String, Integer> unexitedExecutions) {
        this(
                checkNotNull(batchName, "batchName cannot be null"),
                results,
                completions,
                unexitedExecutions,
                TaskBatch.deriveScopeTermination(batchName, ImmutableList.copyOf(results), null));
    }

    TaskBatchResult(
            String batchName,
            List<ImmediateResult<T>> results,
            List<@Nullable TaskExitObservation<T>> completions,
            Map<String, Integer> unexitedExecutions,
            ScopeTermination scopeTermination) {
        this.batchName = batchName;
        this.results = ImmutableList.copyOf(results);
        this.completions = Collections.unmodifiableList(new ArrayList<>(completions));
        this.unexitedExecutions = ImmutableMap.copyOf(unexitedExecutions);
        this.termination = Verify.verifyNotNull(scopeTermination, "scope termination is derived before freezing");
    }

    /**
     * Reads each element in input order, regardless of completion order.
     *
     * @return the outcome of each input, including failures and cancellations
     */
    public ImmutableList<ImmediateResult<T>> results() {
        return results;
    }

    /**
     * Returns the shared three-state logical termination of this batch scope.
     *
     * @return the overall outcome after all element results settled
     */
    public ScopeTermination termination() {
        return termination;
    }

    /**
     * Final observations in input order; null means execution exit or observation publication was not
     * confirmed before returning. Missing entries remain missing in this frozen snapshot.
     *
     * @return one slot per input, with {@code null} for each unconfirmed observation
     */
    public List<@Nullable TaskExitObservation<T>> completions() {
        return completions;
    }

    /**
     * Whether every direct execution exited or was atomically prevented from starting at return.
     *
     * @return {@code true} if no direct execution had an unconfirmed exit at return
     */
    public boolean executionExitConfirmed() {
        return unexitedExecutions.isEmpty();
    }

    /**
     * Executions whose exit was not confirmed at return, counted by task name.
     *
     * @return a frozen count by task name, empty when all direct exits were confirmed
     */
    public ImmutableMap<String, Integer> unexitedExecutions() {
        return unexitedExecutions;
    }

    /**
     * Reads every value after passing through {@link #orThrow()}. Success values may be null.
     *
     * @return the values in input order
     * @throws CompletionException wrapping the selected failure when it is checked
     * @throws CancellationException when an element was cancelled and none failed
     */
    public List<@Nullable T> valuesOrThrow() {
        orThrow();
        List<@Nullable T> values = new ArrayList<>(results.size());
        for (ImmediateResult<T> result : results) {
            try {
                values.add(result.valueOrThrow());
            } catch (ExecutionException impossible) {
                throw new AssertionError("successful batch element cannot fail", impossible);
            }
        }
        return Collections.unmodifiableList(values);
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
     * @throws CancellationException when an element was cancelled and none failed
     */
    @CanIgnoreReturnValue
    public TaskBatchResult<T> orThrow() {
        if (termination.successful()) {
            return this;
        }
        ImmediateResult<T> firstCancelled = null;
        for (int index = 0; index < results.size(); index++) {
            ImmediateResult<T> result = results.get(index);
            if (result.successful()) {
                continue;
            }
            if (isRecordedFailure(result)) {
                throw selectedFailure(
                        Verify.verifyNotNull(result.throwable()),
                        "batch '" + batchName + "' failed at element " + index);
            }
            if (firstCancelled == null) {
                firstCancelled = result;
            }
        }
        if (firstCancelled != null) {
            throw asCancellation(firstCancelled, "batch '" + batchName + "' element ended with ");
        }
        return this;
    }

    /**
     * Counts task-level termination branches without conflating cancellation causes.
     *
     * @return the number of elements in each observed state, empty for an empty batch
     */
    public ImmutableMap<TaskTermination.Kind, Integer> terminationKindCounts() {
        return countTerminations(termination.successful(), results);
    }

    /**
     * Counts tasks by termination kind, returning an empty map for no tasks. Set
     * {@code allSuccessful} to true only when every supplied task is known to have succeeded.
     * Batch and group success give that guarantee. Reaching a race quorum does not.
     */
    static ImmutableMap<TaskTermination.Kind, Integer> countTerminations(
            boolean allSuccessful, Collection<? extends ImmediateResult<?>> tasks) {
        if (allSuccessful) {
            return tasks.isEmpty() ? ImmutableMap.of() : ImmutableMap.of(TaskTermination.Kind.SUCCESS, tasks.size());
        }
        EnumMultiset<TaskTermination.Kind> counts = EnumMultiset.create(TaskTermination.Kind.class);
        for (ImmediateResult<?> result : tasks) {
            counts.add(result.termination().kind());
        }
        ImmutableMap.Builder<TaskTermination.Kind, Integer> totals = ImmutableMap.builder();
        counts.forEachEntry(totals::put);
        return totals.build();
    }

    /**
     * The first element in input order whose termination is a failure. Empty when no element
     * recorded a failure, including a batch that ended by deadline or cancellation alone. Locate
     * the element with {@code results().indexOf(...)}.
     *
     * @return the first failed element's result, or empty
     */
    public Optional<ImmediateResult<T>> failedTaskResult() {
        if (termination.successful()) {
            return Optional.empty();
        }
        for (ImmediateResult<T> result : results) {
            if (isRecordedFailure(result)) {
                return Optional.of(result);
            }
        }
        return Optional.empty();
    }

    /**
     * A one-line summary for logs: the {@link #terminationKindCounts()} and the first recorded
     * failure's message, as in {@code SUCCESS:2,FAILED:1 | firstException=boom}. Line breaks become spaces.
     * If reading the message throws, the report uses the exception class name. The format
     * is diagnostic, not a parsing contract.
     *
     * @return the outcome counts and, when available, the first failure detail
     */
    public String reportString() {
        StringBuilder text =
                new StringBuilder(Joiner.on(',').withKeyValueSeparator(':').join(terminationKindCounts()));
        failedTaskResult()
                .map(ImmediateResult::throwable)
                .ifPresent(failure -> text.append(" | firstException=").append(reportMessage(failure)));
        return text.toString();
    }

    /** Keeps the diagnostic on one line even when the failure cannot supply a message. */
    static String reportMessage(Throwable failure) {
        return ResultObjects.readFailureDetail(
                () -> String.valueOf(failure.getMessage()).replaceAll("\\R", " "),
                failure.getClass().getName());
    }

    String batchName() {
        return batchName;
    }

    static boolean isRecordedFailure(ImmediateResult<?> result) {
        return result.termination().kind() == TaskTermination.Kind.FAILED;
    }

    /** The exception an aggregate read throws for a selected failure; an Error is thrown directly. */
    static RuntimeException selectedFailure(Throwable failure, String message) {
        Throwables.throwIfInstanceOf(failure, Error.class);
        return failure instanceof RuntimeException
                ? (RuntimeException) failure
                : new CompletionException(message, failure);
    }

    static CancellationException asCancellation(ImmediateResult<?> result, String messagePrefix) {
        Throwable cause = result.throwable();
        if (cause instanceof CancellationException) {
            return (CancellationException) cause;
        }
        CancellationReason reason =
                Verify.verifyNotNull(result.cancellationReason(), "a cancelled result carries no cancellation reason");
        LeanCancellationException cancelled = new LeanCancellationException(messagePrefix + reason.kind());
        cancelled.initCause(cause);
        return cancelled;
    }
}

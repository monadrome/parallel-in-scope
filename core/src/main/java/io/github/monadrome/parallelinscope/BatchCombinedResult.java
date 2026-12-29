package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Frozen terminal data of one {@link CombinedBatch#runAll} run: the element batch result plus the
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

    private final ScopeTermination termination;
    private final TaskBatchResult<E> elements;
    private final ImmediateResult<C> terminal;
    private final @Nullable TaskExitObservation<C> terminalObservation;

    private BatchCombinedResult(
            TaskBatchResult<E> elements,
            ImmediateResult<C> terminal,
            @Nullable TaskExitObservation<C> terminalObservation) {
        this.elements = checkNotNull(elements, "elements cannot be null");
        this.terminal = checkNotNull(terminal, "terminal cannot be null");
        this.terminalObservation = terminalObservation;
        this.termination = combinedTermination(elements, terminal);
    }

    static <E, C> BatchCombinedResult<E, C> of(
            TaskBatchResult<E> elements,
            ImmediateResult<C> terminal,
            @Nullable TaskExitObservation<C> terminalObservation) {
        return new BatchCombinedResult<>(elements, terminal, terminalObservation);
    }

    /**
     * The frozen element batch: per-element results, observations, and outcome counts, in input
     * order. A successful element may carry a null value; the list the combiner received
     * preserves those nulls.
     *
     * @return the element batch result
     */
    public TaskBatchResult<E> batchResult() {
        return elements;
    }

    /**
     * The terminal combine's frozen outcome.
     *
     * @return the terminal result
     */
    public ImmediateResult<C> terminalResult() {
        return terminal;
    }

    /**
     * Returns the frozen scope outcome, with recorded failures taking precedence over cancellation.
     *
     * @return the outcome of the elements and combine considered together
     */
    public ScopeTermination termination() {
        return termination;
    }

    private static ScopeTermination combinedTermination(TaskBatchResult<?> elements, ImmediateResult<?> terminal) {
        ScopeTermination batch = elements.termination();
        // Caller cancellation during the combine can leave every element successful.
        if (batch.kind() == ScopeTermination.Kind.FAILED) {
            return batch;
        }
        if (TaskBatchResult.isRecordedFailure(terminal)) {
            return ScopeTermination.failed(Verify.verifyNotNull(terminal.failureCause()), elements.batchName());
        }
        if (batch.successful() && !terminal.successful()) {
            return ScopeTermination.cancelled(Verify.verifyNotNull(terminal.cancellationReason()));
        }
        return batch;
    }

    /**
     * The terminal combine's final observation snapshot, or {@code null} when the bounded cleanup
     * wait elapsed before the combine's execution-exit observation was published — the same honesty rule
     * as missing element observations.
     *
     * @return the terminal observation, or {@code null} when unavailable
     */
    public @Nullable TaskExitObservation<C> terminal() {
        return terminalObservation;
    }

    /**
     * The terminal combine's value after passing through {@link #orThrow()}, so an element's
     * failure is reported as itself rather than as the combine's fail-fast cancellation.
     *
     * @return the terminal value, possibly {@code null} on a null combine result
     * @throws CompletionException wrapping the selected failure when it is checked
     * @throws CancellationException when an element or the combine was cancelled and no task failed
     */
    public @Nullable C terminalValueOrThrow() {
        orThrow();
        try {
            return terminal.valueOrThrow();
        } catch (ExecutionException impossible) {
            throw new AssertionError("successful terminal result cannot fail", impossible);
        }
    }

    /**
     * Returns this result when every element and the combine succeeded, even if the caller
     * cancelled the scope before those successes reached it. Check {@link #termination()} for
     * the scope outcome. The first recorded element failure in input order
     * takes precedence, followed by a recorded combine failure. Either takes precedence
     * over cancellation, including a request cancelled while the combine ran. Unchecked
     * failures are rethrown as-is.
     *
     * @return this result
     * @throws CompletionException wrapping the recorded failure when it is checked
     * @throws CancellationException when an element or the combine was cancelled and no task failed
     */
    @CanIgnoreReturnValue
    public BatchCombinedResult<E, C> orThrow() {
        if (termination.successful()) {
            return this;
        }
        String batchName = elements.batchName();
        if (termination.kind() == ScopeTermination.Kind.FAILED
                && elements.termination().kind() != ScopeTermination.Kind.FAILED) {
            throw TaskBatchResult.selectedFailure(
                    Verify.verifyNotNull(termination.failure()), "batch '" + batchName + "' failed in its combine");
        }
        elements.orThrow();
        if (terminal.successful()) {
            return this;
        }
        throw TaskBatchResult.asCancellation(terminal, "batch '" + batchName + "' combine ended with ");
    }

    /**
     * Whether every task execution — all elements and the terminal combine — exited within the cleanup
     * budget. See {@link TaskBatchResult#executionExitConfirmed()}.
     *
     * @return {@code true} if every execution exited or was atomically prevented from starting
     */
    public boolean executionExitConfirmed() {
        return elements.executionExitConfirmed();
    }

    /**
     * The executions still running when the cleanup budget elapsed; see {@link
     * TaskBatchResult#unexitedExecutions()}.
     *
     * @return unfinished execution counts by task name
     */
    public ImmutableMap<String, Integer> unexitedExecutions() {
        return elements.unexitedExecutions();
    }
}

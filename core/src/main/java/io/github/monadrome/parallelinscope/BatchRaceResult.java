package io.github.monadrome.parallelinscope;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Frozen results of one {@link MappedBatch#raceK} race. No accessor waits or cancels work.
 *
 * <p>{@link #termination()} is {@code SUCCESS} when the race commits its {@code k}th success
 * before cancellation. A final position accepted just before a competing cancellation can
 * remain in {@link #winnerIndices()} even when that cancellation wins. Candidates the winning
 * race cancels carry {@link CancellationReason.Kind#QUORUM_REACHED}. The race is {@code FAILED}
 * or {@code CANCELLED} with the
 * original failure cause or cancellation reason of the miss that left fewer than {@code k}
 * successes reachable, and {@code CANCELLED} with the source's attribution when the deadline, a
 * {@code cancelOn} source, or an enclosing scope stopped the race first.
 *
 * <p>{@link #results()} keeps every input's real termination in input order. A candidate that
 * settled before the cancellation reached it keeps its result, even another success, so filtering
 * the successes of {@link #results()} need not recover the winners; read {@link #winnerIndices()}
 * instead.
 *
 * <p>Terminal results do not prove resource release: an interrupted candidate that ignores
 * interruption can still be running. Check {@link #executionExitConfirmed()} before releasing
 * resources shared by this race's direct executions.
 *
 * @param <T> the candidate result type
 */
public final class BatchRaceResult<T> {

    private final TaskBatchResult<T> elements;
    private final ScopeTermination termination;
    private final ImmutableList<Integer> winnerIndices;

    BatchRaceResult(TaskBatchResult<T> elements, ScopeTermination termination, ImmutableList<Integer> winnerIndices) {
        this.elements = elements;
        this.termination = Verify.verifyNotNull(termination, "race termination is derived before freezing");
        this.winnerIndices = winnerIndices;
    }

    /**
     * Reads candidates in input order. Use {@link #winnerIndices()} for acceptance order.
     *
     * @return the outcome of each candidate, including cancelled losers
     */
    public ImmutableList<ImmediateResult<T>> results() {
        return elements.results();
    }

    /**
     * Returns the race's three-state logical termination.
     *
     * @return the race decision, which can be successful even when some candidates failed
     */
    public ScopeTermination termination() {
        return termination;
    }

    /**
     * Final observations in input order; null means execution exit or observation publication was not
     * confirmed before returning.
     *
     * @return one slot per input, with {@code null} for each unconfirmed observation
     */
    public List<@Nullable TaskExitObservation<T>> completions() {
        return elements.completions();
    }

    /**
     * Whether every direct execution exited or was atomically prevented from starting at return.
     *
     * @return {@code true} if no direct execution had an unconfirmed exit at return
     */
    public boolean executionExitConfirmed() {
        return elements.executionExitConfirmed();
    }

    /**
     * Executions whose exit was not confirmed at return, counted by task name.
     *
     * @return a frozen count by task name, empty when all direct exits were confirmed
     */
    public ImmutableMap<String, Integer> unexitedExecutions() {
        return elements.unexitedExecutions();
    }

    /**
     * The input positions the race accepted as successes, in acceptance order. A successful race
     * holds exactly {@code k} distinct positions; an unsuccessful race holds the successes it
     * accepted before it stopped, possibly none.
     *
     * @return the zero-based positions accepted before the decision, in acceptance order
     */
    public ImmutableList<Integer> winnerIndices() {
        return winnerIndices;
    }

    /**
     * Returns the winners' values in acceptance order when the race succeeded. Values may be null.
     *
     * @return exactly {@code k} values, aligned with {@link #winnerIndices()}
     * @throws RuntimeException the deciding failure as-is when it is unchecked
     * @throws CompletionException wrapping the deciding failure when it is checked
     * @throws CancellationException when the race ended by cancellation
     */
    public List<@Nullable T> winnerValuesOrThrow() {
        String batchName = elements.batchName();
        if (termination.kind() == ScopeTermination.Kind.FAILED) {
            throw TaskBatchResult.selectedFailure(
                    Verify.verifyNotNull(termination.failure()), "race '" + batchName + "' failed");
        }
        if (termination.kind() == ScopeTermination.Kind.CANCELLED) {
            throw new LeanCancellationException("race '" + batchName + "' ended with " + termination.diagnosticName());
        }
        List<ImmediateResult<T>> results = elements.results();
        List<@Nullable T> values = new ArrayList<>(winnerIndices.size());
        for (int index : winnerIndices) {
            try {
                values.add(results.get(index).valueOrThrow());
            } catch (ExecutionException impossible) {
                throw new AssertionError("accepted race winner cannot fail", impossible);
            }
        }
        return Collections.unmodifiableList(values);
    }
}

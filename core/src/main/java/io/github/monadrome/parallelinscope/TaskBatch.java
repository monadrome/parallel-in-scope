package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Joiner;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Immutable result wrapper for a batch of parallel tasks.
 *
 * <p>Bundles the list of individual {@link TaskFuture} results together with a {@code
 * submitCanceller} future used to cancel ongoing submission. Each element carries its own task
 * name, deadline, and cancellation attribution; the canceller is a control handle, not a task, and
 * stays a plain future.
 *
 * @param <T> the result type of individual tasks
 */
final class TaskBatch<T> implements AutoCloseable {

    private final ListenableFuture<?> submitCanceller;
    private final ImmutableList<TaskFuture<T>> results;
    private final ExecutionExitTracker executionExit;
    private final @Nullable CancellationToken token;
    private final @Nullable Duration closeGrace;
    private final BindingLifetime bindingLifetime;
    /** Publication barrier for synchronous exits, without an aggregated observation value. */
    private final ListenableFuture<?> observationsReady;

    /** Shared full-list view, initialized only for internal observation requests. */
    private final Supplier<ListenableFuture<List<TaskExitObservation<T>>>> completionView;

    private TaskBatch(
            ListenableFuture<?> submitCanceller,
            List<? extends TaskFuture<T>> results,
            ExecutionExitTracker executionExit,
            @Nullable CancellationToken token,
            @Nullable Duration closeGrace,
            BindingLifetime bindingLifetime) {
        this.bindingLifetime = bindingLifetime;
        this.submitCanceller = submitCanceller != null ? submitCanceller : Futures.immediateVoidFuture();
        this.results = ImmutableList.copyOf(results);
        this.executionExit = checkNotNull(executionExit, "executionExit cannot be null");
        this.token = token;
        this.closeGrace = closeGrace;
        ImmutableList.Builder<ListenableFuture<TaskExitObservation<T>>> observations =
                ImmutableList.builderWithExpectedSize(this.results.size());
        for (TaskFuture<T> element : this.results) {
            observations.add(((Task<T>) element).observationView());
        }
        ImmutableList<ListenableFuture<TaskExitObservation<T>>> inputs = observations.build();
        this.observationsReady = Futures.whenAllSucceed(inputs).call(() -> null, MoreExecutors.directExecutor());
        this.completionView = Suppliers.memoize(() -> aggregateObservations(inputs));
    }

    /**
     * Publishes the input-ordered observations after every element's final observation is
     * available. A failed aggregate is an implementation defect and fails the sink rather than
     * leaving it pending.
     */
    private static <T> ListenableFuture<List<TaskExitObservation<T>>> aggregateObservations(
            List<ListenableFuture<TaskExitObservation<T>>> observations) {
        SettableFuture<List<TaskExitObservation<T>>> sink = SettableFuture.create();
        Futures.addCallback(
                Futures.allAsList(observations),
                new FutureCallback<List<TaskExitObservation<T>>>() {
                    @Override
                    public void onSuccess(@Nullable List<TaskExitObservation<T>> completions) {
                        sink.set(ImmutableList.copyOf(Verify.verifyNotNull(completions)));
                    }

                    @Override
                    public void onFailure(Throwable failure) {
                        sink.setException(failure);
                    }
                },
                MoreExecutors.directExecutor());
        return TaskObservation.readOnly(sink);
    }

    /**
     * Returns the sliding-window submission control and completion signal. Cancelling it stops
     * further submissions and abandons every element not yet handed to the executor, so no future
     * of this batch stays pending; cancelling an element's own view directly completes it as {@code
     * CANCELLED}.
     *
     * @return the submission control signal
     */
    public ListenableFuture<?> submitCanceller() {
        return submitCanceller;
    }

    /**
     * Returns the futures for individual batch elements in input order.
     *
     * <p>An element that never reached the executor is still delivered here: it answers with the
     * batch name and attribute its abandonment instead of staying unidentified.
     *
     * @return the individual result futures
     */
    public ImmutableList<TaskFuture<T>> results() {
        return results;
    }

    TaskBatchResult<T> finish() {
        return finishWithTiming(null);
    }

    /** Shutdown failed after settlement. Wait only for cleanup, with no result to assemble. */
    void finishUndelivered(ParRuntime runtime) {
        try {
            long start = System.nanoTime();
            if (!awaitBarriers(ExecutionExitTracker.closeGraceBudgetNanos(closeGrace, token), start)) {
                runtime.warnIncompleteCleanup(
                        results.isEmpty() ? "" : results.get(0).taskName(), executionExit);
            }
        } finally {
            bindingLifetime.close();
        }
    }

    /** Also measures the existing cleanup wait when requested by the public caller. */
    TaskBatchResult<T> finishWithTiming(@Nullable ScopeTiming timing) {
        try {
            awaitElementsAndSubmission();
            return ScopeTiming.frozen(timing, awaitBarriersAndFreeze(timing, null));
        } finally {
            bindingLifetime.close();
        }
    }

    /**
     * Waits out the execution-exit and observation barriers within one close-grace budget that
     * starts now, including any terminal observation, then freezes the element results.
     */
    private TaskBatchResult<T> awaitBarriersAndFreeze(@Nullable ScopeTiming timing, @Nullable Task<?> terminal) {
        long start = System.nanoTime();
        long budget = ExecutionExitTracker.closeGraceBudgetNanos(closeGrace, token);
        boolean complete = awaitBarriers(budget, start);
        if (terminal != null) {
            complete &= ExecutionExitTracker.awaitSettledUninterruptibly(
                    terminal.observationView(), budget, start, "terminal observation signal");
        }
        if (timing != null) {
            timing.cleanupFinished(start);
        }
        return freezeResults(!complete);
    }

    /**
     * The {@link #finish()} of a batch carrying a terminal combine: additionally waits out the
     * combine's future and observation before freezing, and returns the combine's own result and
     * observation next to the element batch. The combine's execution slot is part of the shared tracker,
     * so the execution-exit barrier already covers it.
     */
    <C> BatchCombinedResult<T, C> finishCombined(Task<C> terminal) {
        return finishCombined(terminal, null);
    }

    /** Includes the terminal observation in the same cleanup interval. */
    <C> BatchCombinedResult<T, C> finishCombined(Task<C> terminal, @Nullable ScopeTiming timing) {
        try {
            awaitElementsAndSubmission();
            awaitAttribution(terminal);
            TaskBatchResult<T> frozen = awaitBarriersAndFreeze(timing, terminal);
            ImmediateResult<C> terminalResult = ImmediateResult.fromTask(terminal, terminationAtSettle(terminal));
            TaskExitObservation<C> terminalObservation = null;
            ListenableFuture<TaskExitObservation<C>> observation = terminal.observationView();
            if (observation.isDone()) {
                try {
                    terminalObservation = TaskExitObservation.withResult(
                            Verify.verifyNotNull(Futures.getDone(observation)), terminalResult);
                } catch (ExecutionException impossible) {
                    throw new AssertionError("terminal observation cannot fail", impossible);
                }
            }
            return ScopeTiming.frozen(timing, BatchCombinedResult.of(frozen, terminalResult, terminalObservation));
        } finally {
            bindingLifetime.close();
        }
    }

    /**
     * The {@link #finish()} of a {@link MappedBatch#raceK} batch: the same waits, then the race's own scope
     * termination instead of the all-success rule.
     */
    BatchRaceResult<T> finishRace(QuorumRace race) {
        return finishRace(race, null);
    }

    /** Measures cleanup after the race decision and all element attributions have settled. */
    @SuppressWarnings("EmptyCatch")
    BatchRaceResult<T> finishRace(QuorumRace race, @Nullable ScopeTiming timing) {
        try {
            awaitElementsAndSubmission();
            /* An element's settle pin wakes this thread before the race listener on that pin has run,
             * so the token may still be RUNNING here. The race completes only after its deciding
             * thread ran the token commit, and every element has settled, so this wait is short. */
            try {
                Uninterruptibles.getUninterruptibly(race);
            } catch (ExecutionException | CancellationException decided) {
            }
            TaskBatchResult<T> elements = awaitBarriersAndFreeze(timing, null);
            return ScopeTiming.frozen(
                    timing,
                    new BatchRaceResult<>(elements, deriveRaceTermination(elements, race), race.winnerIndices()));
        } finally {
            bindingLifetime.close();
        }
    }

    /**
     * Derives a race's scope termination from its token, which committed exactly one decision: a
     * won race reads {@code SUCCESS}; an unwinnable race reads the deciding miss's own frozen
     * termination; anything else is the cancellation that stopped the race first.
     */
    private ScopeTermination deriveRaceTermination(TaskBatchResult<T> elements, QuorumRace race) {
        CancellationToken raceToken = Verify.verifyNotNull(token, "a race batch carries its token");
        String batchName = elements.batchName();
        switch (raceToken.state()) {
            case QUORUM_REACHED:
                return ScopeTermination.succeeded();
            case FAIL_FAST:
                TaskTermination<T> deciding =
                        elements.results().get(race.decidingMiss()).termination();
                if (deciding.kind() == TaskTermination.Kind.FAILED) {
                    return ScopeTermination.failed(Verify.verifyNotNull(deciding.failureCause()), null);
                }
                return ScopeTermination.cancelled(Verify.verifyNotNull(deciding.cancellationReason()));
            default:
                if (raceToken.cancelledByCaller()) {
                    return ScopeTermination.cancelled(CancellationReason.cancelledByCaller(batchName));
                }
                return ScopeTermination.cancelled(Verify.verifyNotNull(
                        TokenOutcomes.cancellationReason(raceToken, batchName, null),
                        "race token %s committed no cancellation",
                        raceToken.state()));
        }
    }

    /** Waits out every element's settle attribution and the submission loop, uninterruptibly. */
    private void awaitElementsAndSubmission() {
        for (TaskFuture<T> result : results) {
            awaitAttribution(result);
        }
        try {
            Uninterruptibles.getUninterruptibly(submitCanceller);
        } catch (ExecutionException | CancellationException settled) {
        }
    }

    /** Waits out the execution-exit and element-observation barriers within the cleanup budget. */
    private boolean awaitBarriers(long budget, long start) {
        boolean exited = ExecutionExitTracker.awaitSettledUninterruptibly(
                executionExit.executionExit(), budget, start, "execution-exit signal");
        boolean observed = ExecutionExitTracker.awaitSettledUninterruptibly(
                observationsReady, budget, start, "batch observation signal");
        return exited && observed;
    }

    /**
     * Waits, uninterruptibly, until a batch task has settled and its settle attribution is pinned.
     * The pin listener runs on the settling thread right after the delegate completes, so this wait
     * ends with the settle itself and takes no cleanup budget. A failed pin is a broken kernel
     * invariant, reported when the freeze reads it.
     */
    @SuppressWarnings("EmptyCatch")
    private static void awaitAttribution(TaskFuture<?> task) {
        try {
            Uninterruptibles.getUninterruptibly(settledTerminationOf(task));
        } catch (ExecutionException ignored) {
        }
    }

    /**
     * The termination a batch freezes for a settled task: the attribution pinned when it settled,
     * so a fail-fast cascade committed by the task's own failure cannot reattribute it.
     */
    private static <T> TaskTermination<T> terminationAtSettle(TaskFuture<T> task) {
        try {
            return Verify.verifyNotNull(Futures.getDone(settledTerminationOf(task)));
        } catch (ExecutionException failure) {
            throw new AssertionError("settled task attribution cannot fail", failure.getCause());
        }
    }

    /**
     * The settle termination of a batch task. Every task this class freezes is a pinned view built
     * by {@link Task#of(String, CancellationToken, ListenableFuture)}: the constructor and both
     * factories are package-private, and the batch submission paths are their only producers.
     */
    private static <T> ListenableFuture<TaskTermination<T>> settledTerminationOf(TaskFuture<T> task) {
        return ((Task<T>) task).terminationFuture();
    }

    /** Freezes per-element results and observations; every future is terminal by here. */
    private TaskBatchResult<T> freezeResults(boolean cleanupTimedOut) {
        List<ImmediateResult<T>> frozen = new ArrayList<>(results.size());
        List<@Nullable TaskExitObservation<T>> observations = new ArrayList<>(results.size());
        for (TaskFuture<T> result : results) {
            ImmediateResult<T> immediate = ImmediateResult.fromTask(result, terminationAtSettle(result));
            frozen.add(immediate);
            ListenableFuture<TaskExitObservation<T>> observation = result.completionFuture();
            try {
                observations.add(
                        observation.isDone()
                                ? TaskExitObservation.withResult(
                                        Verify.verifyNotNull(Futures.getDone(observation)), immediate)
                                : null);
            } catch (ExecutionException impossible) {
                throw new AssertionError("task observation cannot fail", impossible);
            }
        }
        Map<String, Integer> unfinished = executionExit.unexitedExecutionSummary();
        String batchName = results.isEmpty() ? "" : results.get(0).taskName();
        return new TaskBatchResult<>(
                batchName,
                frozen,
                observations,
                unfinished,
                deriveScopeTermination(batchName, frozen),
                cleanupTimedOut);
    }

    /**
     * Derives the batch's scope termination from its frozen element results and its token. The
     * result depends only on frozen data, never on the order in which elements settled, so it
     * names the same failure {@link TaskBatchResult#orThrow()} throws.
     */
    private ScopeTermination deriveScopeTermination(String batchName, List<ImmediateResult<T>> frozen) {
        /* Priority: the first FAILED element in input order; the caller's own cancellation of the
         * batch; success when no element was cancelled; the first element cancelled directly,
         * which triggered any cascade; the first cancelled element. Every element is attributed
         * from the one batch token, so any other cancelled element already carries the token's
         * committed reason. */
        ImmediateResult<T> firstCancelled = null;
        ImmediateResult<T> firstDirectlyCancelled = null;
        for (ImmediateResult<T> result : frozen) {
            TaskTermination<T> termination = result.termination();
            if (termination.kind() == TaskTermination.Kind.FAILED) {
                return ScopeTermination.failed(Verify.verifyNotNull(termination.failureCause()), null);
            }
            if (termination.kind() == TaskTermination.Kind.CANCELLED) {
                if (firstCancelled == null) {
                    firstCancelled = result;
                }
                if (firstDirectlyCancelled == null
                        && Verify.verifyNotNull(termination.cancellationReason())
                                        .kind()
                                == CancellationReason.Kind.CANCELLED_BY_CALLER) {
                    firstDirectlyCancelled = result;
                }
            }
        }
        CancellationToken batchToken = token;
        if (batchToken != null && batchToken.cancelledByCaller()) {
            return ScopeTermination.cancelled(CancellationReason.cancelledByCaller(batchName));
        }
        if (firstCancelled == null) {
            return ScopeTermination.succeeded();
        }
        ImmediateResult<T> named = firstDirectlyCancelled != null ? firstDirectlyCancelled : firstCancelled;
        return ScopeTermination.cancelled(Verify.verifyNotNull(named.cancellationReason()));
    }

    /**
     * Returns the batch observation future: the input-ordered, immutable list of every element's
     * final {@link TaskExitObservation} snapshot — identity, submit/start/end times, wait before start,
     * outcome, failure, and on success the result.
     *
     * <p>Each element snapshot is published only after its future is terminal <em>and</em> its task
     * execution has exited (or was determined to never run), so the recorded end times are always final;
     * the aggregate completes only once every element snapshot is published. Elements that never
     * started — rejected, cancelled, or abandoned by the sliding window — are included with zero
     * start/end times and their real outcome. Once the batch scope has completed this future is
     * guaranteed to be done: {@link #awaitExecutionExit(Duration)} returning {@code true} implies
     * the data is already available, with no extra wait. A {@link #close()} that exhausts its close
     * grace while executions ignore interruption may leave this future pending; it then completes as
     * the remaining executions exit.
     *
     * <p>Element failure and cancellation complete this future successfully with the real outcome
     * data; it never returns {@code null}, never requires polling, and ignores cancellation ({@code
     * cancel(...)} returns {@code false}). This is the full-fidelity observation entry — timing,
     * failures, and wait before start — while {@link #report()} stays the lightweight outcome summary.
     * Register immediate reactions with {@code Futures.addCallback} on an executor of the caller's
     * choice.
     *
     * @return the batch observation future
     */
    public ListenableFuture<List<TaskExitObservation<T>>> observationsFuture() {
        return Verify.verifyNotNull(completionView.get());
    }

    /**
     * Waits for every element and returns its values in input order — the common "run these, give
     * me the results, fail if any failed" path in one call.
     *
     * <p>Unlike {@link #results()}, forgetting to handle failure is not possible here: the first
     * recorded element failure in input order takes precedence over fail-fast cancellation and
     * propagates as an {@link ExecutionException}; cancellation with no recorded failure surfaces
     * as {@link CancellationException}; and an interrupted wait restores the interrupt flag and
     * throws {@link LeanCancellationException}.
     *
     * @return the element values in input order
     * @throws ExecutionException if any element failed
     * @throws CancellationException if any element was cancelled
     * @throws LeanCancellationException if the calling thread is interrupted while waiting
     */
    public List<T> valuesOrThrow() throws ExecutionException {
        try {
            return Futures.allAsList(results).get();
        } catch (ExecutionException aggregateFailure) {
            Throwable recordedFailure = firstRecordedFailure();
            if (recordedFailure == null) {
                recordedFailure = aggregateFailure.getCause();
            }
            throw new ExecutionException(recordedFailure);
        } catch (CancellationException cancellation) {
            Throwable recordedFailure = firstRecordedFailure();
            if (recordedFailure != null) {
                throw new ExecutionException(recordedFailure);
            }
            throw cancellation;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LeanCancellationException cancellation =
                    new LeanCancellationException("interrupted while awaiting batch values");
            cancellation.initCause(e);
            throw cancellation;
        }
    }

    private @Nullable Throwable firstRecordedFailure() {
        return results.stream()
                .map(TaskFuture::failure)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * Creates a result for a fully submitted batch.
     *
     * <p>Freezing a batch ({@link #finish()}) reads every element's settle termination, which only
     * pinned views built by {@link Task#of(String, CancellationToken, ListenableFuture)} carry; a
     * batch of other views can be read live and closed, but not frozen. The library's own use is
     * the empty batch.
     *
     * @param <T> the element result type
     * @param results the individual result futures
     * @return a new batch result
     */
    static <T> TaskBatch<T> of(List<? extends TaskFuture<T>> results) {
        return new TaskBatch<>(
                Futures.immediateVoidFuture(),
                results,
                ExecutionExitTracker.empty(),
                null,
                null,
                BindingLifetime.DEFAULT);
    }

    /**
     * Creates a result for a batch whose submissions may still be running, carrying its
     * execution exit signal, its cancellation token, and its close grace.
     *
     * @param <T> the element result type
     * @param executionExit shared execution exit signal of this submission
     * @param submitCanceller the control and completion signal for remaining submissions
     * @param results the individual result futures
     * @param token the batch cancellation token used by {@link #close()}
     * @param closeGrace the close grace used by {@link #close()}
     * @return a new batch result
     */
    static <T> TaskBatch<T> of(
            ExecutionExitTracker executionExit,
            ListenableFuture<?> submitCanceller,
            List<? extends TaskFuture<T>> results,
            CancellationToken token,
            @Nullable Duration closeGrace) {
        return of(executionExit, submitCanceller, results, token, closeGrace, BindingLifetime.DEFAULT);
    }

    /** Carries only the grant's close flag. The task bodies own the application values. */
    static <T> TaskBatch<T> of(
            ExecutionExitTracker executionExit,
            ListenableFuture<?> submitCanceller,
            List<? extends TaskFuture<T>> results,
            CancellationToken token,
            @Nullable Duration closeGrace,
            BindingLifetime bindingLifetime) {
        return new TaskBatch<>(submitCanceller, results, executionExit, token, closeGrace, bindingLifetime);
    }

    /**
     * Cancels every unfinished element, then waits for task executions to exit within the batch's close
     * grace, and returns.
     *
     * <p>This is the batch's structured-close entry, symmetric with {@link TaskGroup#close()}:
     * cancellation goes through the batch token, so every element and the submission loop are
     * cancelled with the usual attribution. The close grace is a cleanup budget configured on
     * {@link BatchOptions#closeGrace(Duration)}, independent of the batch's execution timeout. When
     * never configured, the wait budget is derived from the batch's remaining deadline at close
     * time; {@link Duration#ZERO} makes this method cancel-only. The executor is never
     * shut down, and user code that ignores interruption may keep running after this method
     * returns.
     *
     * <p>If the calling thread is interrupted on entry, the cancellation still runs and the wait is
     * skipped with the interrupt flag preserved. Cancellation runs before the wait and settles
     * every bound element future synchronously, so once this method returns, every future in {@link
     * #results()} is terminal — even when an execution is still unwinding. A normal return does not by
     * itself make resources used by task executions safe to release; confirm execution exit with {@link
     * #awaitExecutionExit(Duration)} first.
     *
     * @throws IllegalStateException if called from within a task execution of this batch, including a
     *     nested inline call on the same thread
     */
    @Override
    public void close() {
        CancellationToken batchToken = token;
        ExecutionExitTracker.cancelAndAwaitExecutionExit(
                () -> {
                    if (batchToken != null) {
                        batchToken.cancel();
                    } else {
                        submitCanceller.cancel(true);
                    }
                },
                executionExit,
                ExecutionExitTracker.closeGraceBudgetNanos(closeGrace, token));
        bindingLifetime.close();
    }

    /**
     * Waits until every task execution of this batch has exited and every element future has settled, or
     * the budget elapses.
     *
     * <p>Execution exit means the user function returned or threw and its {@code finally} completed. A
     * execution publishes its exit before its future settles, so execution exit alone does not imply a
     * terminal future; this method waits out that window as well. A {@code true} result therefore
     * implies every future in {@link #results()} is terminal — {@link #report()} and {@link
     * #reportString()} called after it read a terminal snapshot — and also covers tasks that will
     * never be entered (cancelled, rejected, or abandoned before execution). It additionally waits
     * out the observation publication barrier, so a {@code true} result also implies {@link
     * #observationsFuture()} is already done with the final snapshots. It establishes a
     * happens-before edge from every task execution's writes to this thread; once {@code true}, the
     * result cannot be invalidated by a task starting late. {@code false} means the budget elapsed
     * while at least one execution had not exited or one future had not settled, which may include tasks
     * that have not started yet.
     *
     * <p>This method never cancels tasks and does not require prior cancellation: cancel through
     * {@link #submitCanceller()} or the element futures first when shutdown is intended, then wait
     * here. A zero timeout performs a single check.
     *
     * @param timeout the cleanup wait budget; independent of the batch's execution deadline
     * @return {@code true} if all task executions exited and all element futures settled within the
     *     budget
     * @throws NullPointerException if {@code timeout} is null
     * @throws IllegalArgumentException if {@code timeout} is negative
     * @throws IllegalStateException if called from within a task execution of this batch
     * @throws InterruptedException if the calling thread is interrupted before or during the wait
     */
    public boolean awaitExecutionExit(Duration timeout) throws InterruptedException {
        long budgetNanos = Deadlines.saturatedNanos(Objects.requireNonNull(timeout, "timeout cannot be null"));
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative: " + timeout);
        }
        long startNanos = System.nanoTime();
        if (!executionExit.awaitExecutionExit(timeout)) {
            return false;
        }
        for (TaskFuture<T> future : results) {
            if (!ExecutionExitTracker.awaitSettled(future, budgetNanos, startNanos, null)) {
                return false;
            }
        }
        return ExecutionExitTracker.awaitSettled(
                observationsFuture(), budgetNanos, startNanos, "batch observation signal");
    }

    /**
     * Generates execution report: counts tasks by termination branch and extracts first failure
     * exception.
     *
     * <p>Counts reflect the futures' states at call time: an element whose execution has exited but
     * whose future has not settled yet still counts as pending. For a terminal snapshot, call
     * this after {@link #awaitExecutionExit(Duration)} returned {@code true} or after {@link
     * #close()} returned — both guarantee every element future is terminal.
     *
     * <p>Each element is attributed from its own token, which is the batch's single token: {@code
     * DEADLINE_EXCEEDED} for deadline expiry, {@code ABORTED_BY_FAIL_FAST} for the cascade after a
     * sibling failure (only under {@link JoinPolicy#FAIL_FAST}; under {@link JoinPolicy#AWAIT_ALL}
     * a failure cancels no sibling), {@code CANCELLED_BY_PARENT_SCOPE} for batch-level or propagated
     * cancellation, and {@code CANCELLED_BY_CALLER} when no framework path committed (a direct
     * cancellation). A failure that merely signals observed cancellation (a cooperative checkpoint
     * or an interrupt racing the cascade cancel) is attributed the same way instead of reading
     * {@code USER_CODE_FAILURE}. The batch shares one token across all elements, so an element
     * whose direct cancellation <em>triggered</em> the fail-fast cascade keeps its own settle-time
     * attribution ({@code CANCELLED_BY_CALLER}), pinned before the cascade committed, so the
     * initiator stays distinguishable per element inside the batch.
     *
     * @return a BatchReport containing termination counts and the first exception (if any)
     */
    public BatchReport report() {
        EnumMap<TaskTermination.Kind, Integer> counts = new EnumMap<>(TaskTermination.Kind.class);
        int pending = 0;
        for (TaskFuture<T> result : results) {
            TaskTermination<T> termination = result.termination();
            if (termination == null) {
                pending++;
            } else {
                counts.merge(termination.kind(), 1, Integer::sum);
            }
        }
        Throwable firstException = results.stream()
                .map(TaskFuture::failure)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        return new BatchReport(Maps.immutableEnumMap(counts), pending, firstException);
    }

    /**
     * Returns a human-readable summary string of the execution report.
     *
     * <p>Format: {@code KIND1:count,KIND2:count[,PENDING:count] | firstException=message}
     *
     * @return formatted report string
     */
    public String reportString() {
        BatchReport r = report();
        StringBuilder sb =
                new StringBuilder(Joiner.on(',').withKeyValueSeparator(':').join(r.terminationCounts()));
        if (r.pending() != 0) {
            if (sb.length() != 0) {
                sb.append(',');
            }
            sb.append("PENDING:").append(r.pending());
        }
        if (r.firstException() != null) {
            sb.append(" | firstException=").append(TaskBatchResult.reportMessage(r.firstException()));
        }
        return sb.toString();
    }

    /** Immutable report of batch task execution state. */
    static final class BatchReport {
        private final ImmutableMap<TaskTermination.Kind, Integer> terminationCounts;
        private final int pending;
        private final @Nullable Throwable firstException;

        /**
         * Creates a batch report.
         *
         * @param terminationCounts counts keyed by termination branch
         * @param pending elements without a terminal termination at report time
         * @param firstException the first observed failure, or {@code null}
         */
        BatchReport(
                Map<TaskTermination.Kind, Integer> terminationCounts, int pending, @Nullable Throwable firstException) {
            this.terminationCounts =
                    Maps.immutableEnumMap(checkNotNull(terminationCounts, "terminationCounts cannot be null"));
            this.pending = pending;
            this.firstException = firstException;
        }

        /**
         * Provides counts by termination branch, for example {@code SUCCESS=3, FAILED=1}.
         *
         * @return the immutable termination count map, empty when the batch had no elements
         */
        public ImmutableMap<TaskTermination.Kind, Integer> terminationCounts() {
            return terminationCounts;
        }

        /**
         * Returns how many elements had no terminal termination when the report was taken.
         *
         * @return the pending element count
         */
        public int pending() {
            return pending;
        }

        /**
         * Returns the first exception from failed tasks.
         *
         * @return the first failure, or {@code null} if no task failed
         */
        public @Nullable Throwable firstException() {
            return firstException;
        }

        /**
         * Returns a diagnostic string with the counts and the first failure's type only; the
         * throwable's {@code toString} and message never run, so logging a report can neither
         * throw nor copy a message that may carry credentials. The format is for logs and
         * debuggers, not for parsing.
         */
        @Override
        public String toString() {
            return "BatchReport{terminationCounts=" + terminationCounts + ", pending=" + pending + ", firstException="
                    + ResultObjects.renderFailure(firstException, this) + '}';
        }
    }
}

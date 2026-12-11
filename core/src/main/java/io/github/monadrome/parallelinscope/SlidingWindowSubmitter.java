package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sliding-window concurrency limiter for task execution.
 *
 * <p>Implements a "submit one when one completes" pattern:
 *
 * <ol>
 *   <li>Submits an initial batch equal to {@code parallelism} on the calling thread
 *   <li>Claims the next element for every completion event of a submitted element — the completion
 *       listener itself performs the refill, so no framework thread parks waiting for work
 *   <li>Stops claiming when the batch is cancelled, a handoff fails, or every element is claimed
 * </ol>
 *
 * <p>Each submitted future is also the exact runnable handed to the worker pool, so cancelling it
 * is directly visible to queue maintenance such as {@code ThreadPoolExecutor.purge()}.
 *
 * @param <V> the result type of tasks
 */
final class SlidingWindowSubmitter<V> {

    private static final Logger LOGGER = LoggerFactory.getLogger(SlidingWindowSubmitter.class);

    private final ListeningExecutorService pool;
    private final MultiTaskContext unit;
    private final ExecutionExitTracker executionExit;
    private final @Nullable Duration closeGrace;

    /** Creates a submitter for the new immutable multi-task unit. */
    SlidingWindowSubmitter(ListeningExecutorService pool, MultiTaskContext unit) {
        this(pool, unit, ExecutionExitTracker.empty(), null);
    }

    /**
     * Creates a submitter for the new immutable multi-task unit, carrying the submission's shared
     * execution exit signal and close grace. The tracker must have registered one slot per
     * prepared task before {@link #submitAll(List, List)} runs.
     */
    SlidingWindowSubmitter(
            ListeningExecutorService pool,
            MultiTaskContext unit,
            ExecutionExitTracker executionExit,
            @Nullable Duration closeGrace) {
        this.unit = Objects.requireNonNull(unit, "unit cannot be null");
        this.executionExit = checkNotNull(executionExit, "executionExit cannot be null");
        this.closeGrace = closeGrace;
        this.pool = Objects.requireNonNull(pool, "pool cannot be null");
    }

    /**
     * Builds the caller-visible view of every element, before anything is submitted.
     *
     * <p>Each view wraps the prepared future directly, so it is the element's final handle from
     * creation on — no placeholder stands in for an element still waiting for a free slot, and no
     * later bind step swaps a delegate. That is what lets the caller bind its {@link
     * CancellationToken} before submission: the token holds the same objects the caller does, and
     * cancelling one forwards to the prepared future, whose {@code interruptTask()} reaches the
     * thread actually running the execution — including a caller thread running it inline.
     *
     * @param tasks prepared task futures, in element order
     * @return the element views, positionally aligned with {@code tasks}
     */
    ImmutableList<Task<V>> viewsFor(List<? extends ExecutionPhaseHintFuture<V>> tasks) {
        ImmutableList.Builder<Task<V>> views = ImmutableList.builderWithExpectedSize(tasks.size());
        for (ExecutionPhaseHintFuture<V> task : tasks) {
            views.add(Task.of(unit.name(), unit.cancellationToken(), task));
        }
        return views.build();
    }

    /**
     * Submits all tasks and returns the batch result immediately.
     *
     * <p>Each returned future is the {@link Task} view of the exact {@link
     * ExecutionPhaseHintFuture} passed in: the caller prepares tasks via {@link TaskSubmissions}
     * and builds their views with {@link #viewsFor}, and this executor only coordinates when each
     * prepared future enters the worker pool.
     *
     * @param tasks prepared task futures to execute
     * @param results the element views from {@link #viewsFor}, positionally aligned with {@code
     *     tasks}; taken as a parameter so the caller can bind them before submission starts
     * @return TaskBatch containing individual task futures
     */
    TaskBatch<V> submitAll(List<? extends ExecutionPhaseHintFuture<V>> tasks, List<Task<V>> results) {
        if (tasks.isEmpty()) {
            return TaskBatch.of(
                    executionExit,
                    Futures.immediateVoidFuture(),
                    ImmutableList.of(),
                    unit.cancellationToken(),
                    closeGrace);
        }

        RefillDriver driver = new RefillDriver(tasks, results);
        driver.drain();

        int remaining = tasks.size() - Math.min(tasks.size(), parallelism());
        if (remaining <= 0 || driver.initialHandoffFailure()) {
            return TaskBatch.of(
                    executionExit, Futures.immediateVoidFuture(), results, unit.cancellationToken(), closeGrace);
        }

        ListenableFuture<Integer> signal = driver.signal();
        signal.addListener(
                () -> {
                    if (signal.isCancelled()) {
                        driver.abandonUnclaimed(new InterruptedException("remaining task submission cancelled"));
                    }
                },
                directExecutor());

        return TaskBatch.of(executionExit, signal, results, unit.cancellationToken(), closeGrace);
    }

    /**
     * Attempts to record a shared submission failure for unsubmitted elements from {@code fromIndex}.
     *
     * <p>A successful claim records the original handoff cause before its rejection is settled.
     * Claiming every candidate first protects their metadata from the fail-fast cascade triggered
     * by settling those rejections. An independent cancellation can still publish a future's
     * termination while a claim is in progress. An enabled fail-fast cascade cancels already
     * handed-off elements.
     */
    private void failRemainingAsSubmissionFailures(
            List<? extends ExecutionPhaseHintFuture<V>> tasks, int fromIndex, Throwable failure) {
        int size = tasks.size();
        boolean[] claimed = new boolean[size - fromIndex];
        for (int pending = fromIndex; pending < size; pending++) {
            claimed[pending - fromIndex] = tasks.get(pending).claimSubmissionFailure(failure);
        }
        for (int pending = fromIndex; pending < size; pending++) {
            if (claimed[pending - fromIndex]) {
                tasks.get(pending).settleSubmissionFailure();
            }
        }
    }

    private void fallbackSubmit(List<? extends ExecutionPhaseHintFuture<V>> tasks, int i, Runnable onComplete) {
        ExecutionPhaseHintFuture<V> task = tasks.get(i);
        MultiTaskContext previous = SubmissionScope.install(unit);
        try {
            submit(task, onComplete);
        } finally {
            SubmissionScope.restore(previous);
        }
    }

    /**
     * Submits a prepared future to the worker pool. The listener is registered before the handoff,
     * so a task rejected or cancelled before it runs still releases its window slot when it
     * settles.
     *
     * <p>A task already terminal when its turn comes — cancelled by the deadline cascade while the
     * window was still filling, for example — is not handed to the pool at all: its {@code run()}
     * would CAS-fail and no-op, so the handoff is pure waste. The listener fires immediately for a
     * done future, releasing the slot for the next claim.
     */
    private void submit(ExecutionPhaseHintFuture<V> task, Runnable onComplete) {
        task.addListener(onComplete, directExecutor());
        if (!task.isDone()) {
            pool.execute(task);
        }
    }

    /**
     * Reports an executor handoff {@code Error} once, at the catch site that records it, after the
     * affected elements are settled so a logging backend that blocks cannot hold them pending. Rejections
     * are ordinary control flow and stay quiet; an {@code Error} escaping {@code execute()} signals
     * a broken executor or a failing VM and is always worth an operator's attention. The batch path
     * never reaches {@code ExecutionPhaseHintFuture.submitPrepared}, so this is the only place the
     * failure is logged — no site logs it twice.
     */
    private void logHandoffError(Throwable failure, int index, String phase) {
        if (failure instanceof Error) {
            try {
                LOGGER.error(
                        "executor handoff threw an Error in batch '{}' at element {} during {}; the affected"
                                + " elements are failed as submission failures",
                        unit.name(),
                        index,
                        phase,
                        failure);
            } catch (Throwable ignored) {
            }
        }
    }

    private int parallelism() {
        return unit.effectiveParallelism();
    }

    /**
     * Event-driven batch admission within the configured parallelism. A prepared future cancelled
     * before claiming execution eligibility skips its callable even when cancellation races an
     * executor handoff.
     */
    private final class RefillDriver {

        private final List<? extends ExecutionPhaseHintFuture<V>> tasks;
        private final List<Task<V>> results;
        private final int size;
        private final int start;
        /* The single drain holder consumes one slot per claim. For a handoff with a registered
         * completion listener, delivery of that listener releases the slot once. A refill
         * abandoned before listener registration stops the driver. Thus at most start claims
         * retain admission slots; execution-exit tracking uses its separate per-task records. */
        private final AtomicInteger nextIndex = new AtomicInteger();
        private final AtomicInteger freeSlots;
        private final AtomicBoolean draining = new AtomicBoolean();
        private final AtomicBoolean settled = new AtomicBoolean();
        private final AtomicInteger refillCount = new AtomicInteger();
        private final SettableFuture<Integer> signal = SettableFuture.create();
        private @Nullable Throwable initialFailure;

        RefillDriver(List<? extends ExecutionPhaseHintFuture<V>> tasks, List<Task<V>> results) {
            this.tasks = tasks;
            this.results = results;
            this.size = tasks.size();
            this.start = Math.min(size, parallelism());
            this.freeSlots = new AtomicInteger(start);
        }

        ListenableFuture<Integer> signal() {
            return signal;
        }

        /** Whether an initial-window handoff failed; the caller then mirrors the pre-refill shape. */
        boolean initialHandoffFailure() {
            return initialFailure != null;
        }

        /**
         * Claims and hands off elements while a window slot is free and elements remain. Runs on
         * the submitter for the initial window and afterwards on whichever thread completes an
         * element; concurrent completion events lose the guard and rely on the holder's loop.
         */
        void drain() {
            while (true) {
                if (!draining.compareAndSet(false, true)) {
                    return;
                }
                try {
                    while (nextIndex.get() < size && freeSlots.get() > 0) {
                        if (!handoff(nextIndex.getAndIncrement())) {
                            return;
                        }
                    }
                    if (nextIndex.get() >= size) {
                        settleSuccess();
                    }
                } finally {
                    draining.set(false);
                }
                if (settled.get() || nextIndex.get() >= size || freeSlots.get() <= 0) {
                    return;
                }
            }
        }

        /**
         * Hands off one claimed element. Initial-window claims skip a terminal element without
         * disturbing live siblings; refill claims treat one as the batch winding down and abandon
         * the rest. Returns {@code false} when the batch is settled and the drain must stop.
         */
        private boolean handoff(int index) {
            if (index >= size) {
                return false;
            }
            freeSlots.decrementAndGet();
            ExecutionPhaseHintFuture<V> task = tasks.get(index);
            if (index < start) {
                try {
                    fallbackSubmit(tasks, index, this::onComplete);
                } catch (Throwable failure) {
                    // Catching Throwable, not RuntimeException | Error: a hostile executor can
                    // sneak a checked failure through generics erasure, and every handoff failure
                    // must reach the same shared-verdict settlement.
                    try {
                        failRemainingAsSubmissionFailures(tasks, index, failure);
                        initialFailure = failure;
                        settleFailure(failure);
                    } finally {
                        logHandoffError(failure, index, "the initial window");
                    }
                    return false;
                }
                return true;
            }
            // The token commits before it cancels anything, so a refill run by that cascade sees
            // the decision here and claims nothing more.
            if (settled.get()
                    || task.isDone()
                    || unit.cancellationToken().state().shouldInterruptCurrentThread()) {
                abandonRemaining(tasks, results, index, null);
                settleSuccess();
                return false;
            }
            try {
                fallbackSubmit(tasks, index, this::onComplete);
                refillCount.incrementAndGet();
                return true;
            } catch (Throwable failure) {
                // Same Throwable audit as the initial window; this catch runs on the completing
                // element's thread, which must not take an escaped failure.
                try {
                    abandonRemaining(tasks, results, index, failure);
                    settleFailure(failure);
                } finally {
                    logHandoffError(failure, index, "the sliding-window refill");
                }
                return false;
            }
        }

        /** Releases the claimed element's window slot and claims the next element if one is free. */
        private void onComplete() {
            freeSlots.incrementAndGet();
            drain();
        }

        /**
         * Marks the driver settled, reserves the unclaimed tail, then abandons it. A refill
         * observing settled abandons from its claimed index; a refill past its last check can
         * still hand off its prepared future. The index exchange partitions normal submission
         * claims from this unclaimed tail. A refill
         * abandoning from an earlier claim can overlap the tail; each future and execution slot
         * accepts its terminal transition at most once.
         */
        void abandonUnclaimed(Throwable reason) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            abandonRemaining(tasks, results, nextIndex.getAndSet(size), reason);
        }

        private void settleSuccess() {
            if (settled.compareAndSet(false, true)) {
                signal.set(refillCount.get());
            }
        }

        private void settleFailure(Throwable failure) {
            if (settled.compareAndSet(false, true)) {
                // Unchecked failures keep their identity for diagnostics; a checked one is wrapped.
                signal.setException(
                        failure instanceof RuntimeException || failure instanceof Error
                                ? failure
                                : new RuntimeException(failure));
            }
        }
    }

    /**
     * Completes every future that will never receive a submission so the batch always reaches a
     * terminal state. Directly cancelling the prepared future produces {@code CANCELLED}; a
     * cancelled refill signal or a failed handoff records its cause as a submission failure.
     * Without this cleanup, the batch's synchronous result would wait on elements that no worker
     * will ever settle, and the recorded cause would be lost.
     *
     * <p>The abandoned prepared futures are never submitted, so their execution slots are released here
     * as skipped — exactly once, guarded by the same atomic state the cancel-before-run path uses.
     * The skip runs before the future is settled so that a caller observing the abandonment (a
     * thrown {@code valuesOrThrow}, a report) already finds the prepared execution released and its slot
     * published.
     *
     * @param tasks the prepared task futures, positionally aligned with {@code result}
     * @param result the batch futures
     * @param fromIndex the first never-submitted future index (inclusive)
     * @param reason the failure reported for the abandoned futures, or {@code null} to cancel them
     *     when the batch is already being cancelled
     */
    private static <V> void abandonRemaining(
            List<? extends ExecutionPhaseHintFuture<V>> tasks,
            List<Task<V>> result,
            int fromIndex,
            @Nullable Throwable reason) {
        if (reason == null) {
            for (int i = fromIndex; i < result.size(); i++) {
                tasks.get(i).skipExecution();
                tasks.get(i).cancel(true);
            }
            return;
        }
        int size = result.size();
        boolean[] claimed = new boolean[size - fromIndex];
        for (int i = fromIndex; i < size; i++) {
            claimed[i - fromIndex] = tasks.get(i).claimSubmissionFailure(reason);
        }
        for (int i = fromIndex; i < size; i++) {
            if (claimed[i - fromIndex]) {
                tasks.get(i).settleSubmissionFailure();
            }
        }
    }
}

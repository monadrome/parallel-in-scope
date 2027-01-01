package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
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
 *   <li>Returns a slot on each completion and requests a refill. A handoff already in progress can
 *       use that slot in the same loop, so no framework thread parks waiting for work
 *   <li>Stops claiming when the batch is cancelled, a handoff fails, or every element is claimed
 * </ol>
 *
 * <p>The registered executor receives the prepared future itself as the runnable. When it queues
 * that object directly, {@code ThreadPoolExecutor.purge()} can see cancellation. A wrapper or
 * scheduled executor may queue a different object.
 *
 * @param <V> the result type of tasks
 */
final class SlidingWindowSubmitter<V> {

    private static final Logger LOGGER = LoggerFactory.getLogger(SlidingWindowSubmitter.class);

    private final Executor pool;
    private final MultiTaskContext unit;
    private final ExecutionExitTracker executionExit;
    private final @Nullable Duration closeGrace;

    /** Creates a submitter for the new immutable multi-task unit. */
    SlidingWindowSubmitter(Executor pool, MultiTaskContext unit) {
        this(pool, unit, ExecutionExitTracker.empty(), null);
    }

    /**
     * Creates a submitter for the new immutable multi-task unit, carrying the submission's shared
     * execution exit signal and close grace. The tracker must have registered one slot per
     * prepared task before {@link #submitAll(List, List)} runs.
     */
    SlidingWindowSubmitter(
            Executor pool, MultiTaskContext unit, ExecutionExitTracker executionExit, @Nullable Duration closeGrace) {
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
        return submitAll(tasks, results, BindingLifetime.DEFAULT);
    }

    /** Transfers the run's binding lifetime to the returned batch, including partial submission. */
    TaskBatch<V> submitAll(
            List<? extends ExecutionPhaseHintFuture<V>> tasks, List<Task<V>> results, BindingLifetime bindingLifetime) {
        boolean empty = tasks.isEmpty();
        ListenableFuture<?> signal = empty ? Futures.immediateVoidFuture() : submitWindow(tasks);
        return TaskBatch.of(
                executionExit,
                signal,
                empty ? ImmutableList.of() : results,
                unit.cancellationToken(),
                closeGrace,
                bindingLifetime);
    }

    /** Start a nonempty window and expose cancellation before returning the submission signal. */
    private ListenableFuture<?> submitWindow(List<? extends ExecutionPhaseHintFuture<V>> tasks) {
        RefillDriver driver = new RefillDriver(tasks);
        driver.drain();

        int remaining = tasks.size() - Math.min(tasks.size(), parallelism());
        if (remaining <= 0 || driver.initialHandoffFailure()) {
            return Futures.immediateVoidFuture();
        }

        ListenableFuture<Integer> signal = driver.signal();
        signal.addListener(
                () -> {
                    if (signal.isCancelled()) {
                        driver.abandonUnclaimed(new InterruptedException("remaining task submission cancelled"));
                    }
                },
                directExecutor());

        return signal;
    }

    /**
     * Claims every remaining submission failure before settling any affected future.
     * This preserves {@code SUBMISSION_REJECTED} and the original cause for every claimed
     * position even if a completion listener starts fail-fast cancellation during settlement.
     *
     * <p>A failure before the affected future becomes terminal escapes to the caller. After
     * publication, a failing listener cannot prevent settlement of the other claimed positions.
     *
     * @return the first listener failure, if any, for logging once submission has settled
     */
    private @Nullable Throwable failRemainingAsSubmissionFailures(
            List<? extends ExecutionPhaseHintFuture<V>> tasks, int fromIndex, Throwable failure) {
        int size = tasks.size();
        boolean[] claimed = new boolean[size - fromIndex];
        for (int pending = fromIndex; pending < size; pending++) {
            claimed[pending - fromIndex] = tasks.get(pending).claimSubmissionFailure(failure);
        }
        Throwable listenerFailure = null;
        for (int pending = fromIndex; pending < size; pending++) {
            if (claimed[pending - fromIndex]) {
                ExecutionPhaseHintFuture<V> task = tasks.get(pending);
                try {
                    task.settleSubmissionFailure();
                } catch (Throwable thrown) {
                    // The executor can attach a direct listener before rejecting the runnable.
                    // Once the failure is published, that listener must not strand the suffix.
                    if (!task.isDone()) {
                        throw thrown;
                    }
                    if (listenerFailure == null) {
                        listenerFailure = thrown;
                    }
                }
            }
        }
        return listenerFailure;
    }

    /** Reports a failed completion callback after the submission signal has settled. */
    private void logListenerFailure(@Nullable Throwable failure) {
        if (failure != null) {
            try {
                LOGGER.error(
                        "completion listener failed while settling rejected tasks in batch '{}' with {}",
                        unit.name(),
                        failure.getClass().getName());
            } catch (Throwable ignored) {
            }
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
            task.executeOn(pool);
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
                                + " elements are failed as submission failures of type {}",
                        unit.name(),
                        index,
                        phase,
                        failure.getClass().getName());
            } catch (Throwable ignored) {
            }
        }
    }

    private int parallelism() {
        return unit.effectiveParallelism();
    }

    /** A caller already waiting for the last handoff can observe a rejection safely. */
    private static final class SubmissionSignal extends FailurePreservingFuture<Integer> {
        @Override
        protected String pendingToString() {
            return "waiting for batch submission";
        }
    }

    /**
     * Event-driven sliding-window refill for one batch.
     *
     * <p>The slot invariant: a claim consumes one window slot, the element's completion releases it
     * exactly once, and at most {@code start} claims are outstanding, so no more than {@code
     * parallelism} elements of this batch are ever in flight. Cancellation claims every unclaimed
     * index first ({@link #abandonUnclaimed}), so a refill that already claimed an index disposes
     * of it locally and never hands a cancelled batch's element to the pool.
     */
    private final class RefillDriver {

        private final List<? extends ExecutionPhaseHintFuture<V>> tasks;
        private final int size;
        private final int start;
        private final AtomicInteger nextIndex = new AtomicInteger();
        private final AtomicInteger freeSlots;
        private final AtomicBoolean draining = new AtomicBoolean();
        private final AtomicBoolean settled = new AtomicBoolean();
        private final AtomicInteger refillCount = new AtomicInteger();
        private final SubmissionSignal signal = new SubmissionSignal();
        private final Runnable onCompletion = this::onComplete;
        private @Nullable Throwable initialFailure;

        RefillDriver(List<? extends ExecutionPhaseHintFuture<V>> tasks) {
            this.tasks = tasks;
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
         * Claims and hands off elements while a window slot is free and elements remain. The
         * initial submitter and completion listeners share this loop. A completion that finds
         * the loop busy leaves its freed slot for the current owner.
         */
        void drain() {
            while (true) {
                if (!draining.compareAndSet(false, true)) {
                    return;
                }
                try {
                    while (nextIndex.get() < size && freeSlots.get() > 0) {
                        if (!handoff(nextIndex.getAndIncrement())) {
                            // The suffix is already settled or belongs to cancellation. Late
                            // completions must not walk it again when they return their slots.
                            nextIndex.set(size);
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
         * Hands off one claimed element. An interrupting batch decision stops both initial and
         * refill handoffs. While the batch is open, the initial window skips a terminal element
         * and continues with its siblings. During refill, a terminal element ends submission.
         * Returns {@code false} when the drain must stop.
         */
        private boolean handoff(int index) {
            if (index >= size) {
                return false;
            }
            freeSlots.decrementAndGet();
            ExecutionPhaseHintFuture<V> task = tasks.get(index);
            boolean initial = index < start;
            // The token commits before cancellation reaches the views. During that gap even
            // the initial window must stop, though an individually cancelled task frees a slot.
            if ((!initial && (settled.get() || task.isDone()))
                    || unit.cancellationToken().state().shouldInterruptCurrentThread()) {
                cancelRemaining(tasks, index);
                settleSuccess();
                return false;
            }
            try {
                submit(task, onCompletion);
                if (!initial) {
                    refillCount.incrementAndGet();
                }
                return true;
            } catch (Throwable failure) {
                // An executor can also throw a checked failure through generics erasure.
                // Keep the original handoff failure even if a completion listener throws.
                try {
                    Throwable listenerFailure = failRemainingAsSubmissionFailures(tasks, index, failure);
                    if (initial) {
                        initialFailure = failure;
                    }
                    // A blocking diagnostic must not leave a waiter parked on the signal.
                    settleFailure(failure);
                    logListenerFailure(listenerFailure);
                } finally {
                    logHandoffError(failure, index, initial ? "the initial window" : "the sliding-window refill");
                }
                return false;
            }
        }

        /** Returns the completed element's slot and requests a refill. */
        private void onComplete() {
            freeSlots.incrementAndGet();
            drain();
        }

        /**
         * Stops refills when the submission signal is cancelled. The caller that wins settlement
         * fails each unclaimed submission with {@code reason}. A handoff already in progress
         * remains responsible for its own position.
         */
        void abandonUnclaimed(Throwable reason) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            int firstUnclaimed = nextIndex.getAndSet(size);
            logListenerFailure(failRemainingAsSubmissionFailures(tasks, firstUnclaimed, reason));
        }

        private void settleSuccess() {
            if (settled.compareAndSet(false, true)) {
                signal.set(refillCount.get());
            }
        }

        private void settleFailure(Throwable failure) {
            if (settled.compareAndSet(false, true)) {
                // The cause-only constructor would call the executor failure's toString()
                // before completing the signal, which can throw and strand the batch.
                signal.setException(
                        failure instanceof RuntimeException || failure instanceof Error
                                ? failure
                                : new RuntimeException("task submission failed", failure));
            }
        }
    }

    /**
     * Cancels the suffix of a cancelled batch. Publish each skipped execution before the future
     * settles so a caller observing cancellation also sees that its slot has been released.
     */
    private static <V> void cancelRemaining(List<? extends ExecutionPhaseHintFuture<V>> tasks, int fromIndex) {
        for (int i = fromIndex; i < tasks.size(); i++) {
            tasks.get(i).skipExecution();
            tasks.get(i).cancel(true);
        }
    }
}

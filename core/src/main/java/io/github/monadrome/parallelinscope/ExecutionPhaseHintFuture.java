package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared runnable future with execution-phase hints for single tasks, batches, and groups.
 *
 * @param <V> result type
 */
final class ExecutionPhaseHintFuture<V> extends FailurePreservingFuture<V> implements RunnableFuture<V> {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExecutionPhaseHintFuture.class);

    /** Cleared permanently when the execution exits or becomes ineligible to run. */
    private volatile @Nullable Callable<V> callable;

    /** Execution hints are separate from the future's completion state. */
    private final AtomicReference<ExecutionPhase> phase = new AtomicReference<>(ExecutionPhase.SUBMITTED);

    private final @Nullable ExecutionRecord executionRecord;

    private volatile @Nullable Thread runner;

    /**
     * Only the winning cancel(true) delivers an interrupt. Register before reading runner;
     * runner exit waits for delivery before restoring the thread's flag or returning.
     */
    private volatile boolean interruptDeliveryInProgress;

    /**
     * Whether this future's winning {@code cancel(true)} delivered its interrupt to a published
     * runner. Written only by {@link #interruptTask()}, after {@code Thread.interrupt()} returns
     * normally, and read by the runner, after the delivery has finished, when it chooses the
     * late-failure log level. A refused delivery ({@code interrupt()} throws) leaves it false. A
     * future runs at most once, so the flag describes that one run and never the later tasks that
     * reuse the same thread.
     */
    private volatile boolean cancellationInterruptDelivered;

    /** Whether a {@link Checkpoints#onCancellation} abort of this run's execution ran; read at exit. */
    private final BooleanSupplier cancellationAbortRan;

    private volatile boolean inlineForbidden;

    /**
     * Set only during execute() for the inline guard. Clearing it after handoff avoids rejecting
     * a task later dequeued by the same worker that submitted it.
     */
    private volatile @Nullable Thread submittingThread;

    private volatile @Nullable TaskObservation<V> observation;

    /**
     * Recorded before settlement so submission-failure attribution survives fail-fast cancellation.
     */
    private volatile @Nullable SubmissionException submissionFailure;

    static <V> ExecutionPhaseHintFuture<V> create(Callable<V> callable) {
        return new ExecutionPhaseHintFuture<>(callable, null, () -> false);
    }

    static <V> ExecutionPhaseHintFuture<V> create(Callable<V> callable, @Nullable ExecutionRecord executionRecord) {
        return new ExecutionPhaseHintFuture<>(callable, executionRecord, () -> false);
    }

    /**
     * Creates a future whose late-failure log level also reads {@code cancellationAbortRan}, which
     * reports whether a {@link Checkpoints#onCancellation} abort of the execution ran.
     */
    static <V> ExecutionPhaseHintFuture<V> create(
            Callable<V> callable, @Nullable ExecutionRecord executionRecord, BooleanSupplier cancellationAbortRan) {
        return new ExecutionPhaseHintFuture<>(callable, executionRecord, cancellationAbortRan);
    }

    private ExecutionPhaseHintFuture(
            Callable<V> callable, @Nullable ExecutionRecord executionRecord, BooleanSupplier cancellationAbortRan) {
        this.callable = Objects.requireNonNull(callable, "callable cannot be null");
        this.executionRecord = executionRecord;
        this.cancellationAbortRan = checkNotNull(cancellationAbortRan, "cancellationAbortRan cannot be null");
    }

    /** Nonblocking hint; cancellation is visible even while interrupt delivery is pending. */
    ExecutionPhase phase() {
        ExecutionPhase current = verifyNotNull(phase.get());
        return current == ExecutionPhase.RUNNING && isCancelled() ? ExecutionPhase.CANCEL_REQUESTED_RUNNING : current;
    }

    private void releaseCallable() {
        callable = null;
    }

    /**
     * Whether a {@link Checkpoints#onCancellation} abort of this future's execution ran; meaningful
     * once the execution has exited, which precedes this future settling from its execution.
     */
    boolean cancellationAbortRan() {
        return cancellationAbortRan.getAsBoolean();
    }

    /** Kernel probe for execution-reference release; TaskGroup's test probes read it. */
    boolean callableReleased() {
        return callable == null;
    }

    /**
     * Rejects execution on the submitting thread as a submission failure. Use only for
     * ThreadPoolExecutor targets, where inline execution identifies a rejection-handler fallback.
     */
    void forbidInlineExecution() {
        this.inlineForbidden = true;
    }

    /**
     * Hands off this future; callers submit once. Handoff failures are recorded if execution has
     * not been claimed. The executor may run inline unless the inline guard rejects that path.
     */
    void submitPrepared(Executor executor) {
        try {
            if (inlineForbidden) {
                submittingThread = Thread.currentThread();
                try {
                    executeOn(executor);
                } finally {
                    submittingThread = null;
                }
            } else {
                executeOn(executor);
            }
        } catch (RejectedExecutionException rejected) {
            reject(rejected);
        } catch (Throwable failure) {
            /* Settle first: a logging backend that blocks must not hold the future pending. The
             * diagnostic still runs when a completion listener throws out of the settlement. */
            try {
                reject(failure);
            } finally {
                logHandoffError(failure);
            }
        }
    }

    /** Passes the original command through and lets the caller handle any submission failure. */
    void executeOn(Executor executor) {
        TaskObservation<V> sink = observation;
        if (sink != null) {
            sink.markHandoff();
        }
        executor.execute(this);
    }

    /** Logs an executor handoff {@code Error} after settlement; never throws. */
    private void logHandoffError(Throwable failure) {
        if (failure instanceof Error) {
            try {
                LOGGER.error(
                        "executor handoff threw an Error; task '{}' never reached a worker and is failed"
                                + " as a submission failure of type {}",
                        taskLabel(),
                        failure.getClass().getName());
            } catch (Throwable ignored) {
            }
        }
    }

    private String taskLabel() {
        ExecutionRecord record = executionRecord;
        return record == null ? "<untracked>" : record.name();
    }

    @Nullable
    TaskObservation<V> observation() {
        return observation;
    }

    @Override
    @Nullable
    CancellationToken cancellationParent() {
        TaskObservation<V> task = observation;
        return task == null ? null : task.cancellationToken();
    }

    void observation(TaskObservation<V> observation) {
        this.observation = Objects.requireNonNull(observation, "observation cannot be null");
    }

    private void reject(Throwable failure) {
        if (claimSubmissionFailure(failure)) {
            settleSubmissionFailure();
        }
    }

    /**
     * Claims without settling. Batch failure paths claim all affected tasks before settling any,
     * because settlement can synchronously trigger fail-fast cancellation of siblings.
     */
    boolean claimSubmissionFailure(Throwable failure) {
        if (!phase.compareAndSet(ExecutionPhase.SUBMITTED, ExecutionPhase.TERMINAL)) {
            return false;
        }
        skipExecution();
        SubmissionException wrapped = new SubmissionException(failure);
        submissionFailure = wrapped;
        TaskObservation<V> published = observation;
        if (published != null) {
            published.publishSkipped(TaskTermination.failed(FailureCause.submissionRejected(wrapped)), wrapped);
        }
        return true;
    }

    void settleSubmissionFailure() {
        setException(Objects.requireNonNull(submissionFailure, "submission failure was not claimed"));
    }

    @Nullable
    SubmissionException submissionFailure() {
        return submissionFailure;
    }

    private boolean claimExecution() {
        ExecutionRecord record = executionRecord;
        return record == null || record.claim();
    }

    private void releaseExecution() {
        ExecutionRecord record = executionRecord;
        if (record != null) {
            record.exited();
        }
    }

    void skipExecution() {
        releaseCallable();
        ExecutionRecord record = executionRecord;
        if (record != null) {
            record.skipped();
        }
    }

    @SuppressWarnings("ReferenceEquality")
    @Override
    public void run() {
        if (!phase.compareAndSet(ExecutionPhase.SUBMITTED, ExecutionPhase.RUNNING)) {
            return;
        }
        boolean interruptedOnEntry = Thread.interrupted();
        runner = Thread.currentThread();
        boolean skipped = !claimExecution();
        Callable<V> taskCode = callable;
        boolean cancelled = isCancelled();
        boolean inlineViolation = inlineForbidden && submittingThread == Thread.currentThread();
        Throwable lateFailure = null;
        try {
            if (inlineViolation) {
                setException(new SubmissionException(new RejectedExecutionException(
                        "task '" + taskLabel() + "' was run on the submitting thread by its executor's"
                                + " RejectedExecutionHandler, but its contract permits only a worker of its"
                                + " target Par; the pool was saturated at submission")));
            } else if (!skipped && !cancelled && taskCode != null) {
                set(taskCode.call());
            }
        } catch (Throwable failure) {
            if (!setException(failure) && isCancelled()) {
                lateFailure = failure;
            }
        } finally {
            releaseCallable();
            releaseExecution();
            runner = null;
            awaitInterruptDelivery();
            /* Classified only now: the delivery has finished, so its marker is final, and the
             * cleanup above never waits behind a custom interrupt() that is still running. */
            if (lateFailure != null) {
                logLateFailure(lateFailure);
            }
            try {
                if (interruptedOnEntry) {
                    Thread.currentThread().interrupt();
                } else {
                    Thread.interrupted();
                }
            } finally {
                phase.set(ExecutionPhase.TERMINAL);
            }
        }
    }

    /** Logs a failure that arrived after this future settled as cancelled; never throws. */
    @SuppressWarnings("EmptyCatch")
    private void logLateFailure(Throwable failure) {
        try {
            if (acknowledgesCancellation(failure)) {
                LOGGER.debug(
                        "task '{}' failed after cancellation with {}",
                        taskLabel(),
                        failure.getClass().getName());
            } else {
                LOGGER.warn(
                        "task '{}' failed after cancellation with {}",
                        taskLabel(),
                        failure.getClass().getName());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Decides whether an execution failure that arrived after this future settled as cancelled is
     * the execution's acknowledgement of that cancellation, logged at debug level, rather than a late
     * failure, logged at warn level.
     *
     * <p>Returns {@code true} for exactly three shapes: a
     * {@link CheckpointCancellation}, which only {@link Checkpoints} constructs after reading a
     * committed token; any failure of an execution whose {@link Checkpoints#onCancellation} abort
     * ran, which the abort is expected to cause; and an {@link InterruptedException} thrown on this
     * run after this future's cancellation interrupt was delivered to it, with the thread's
     * interrupt flag clear. Every other failure, including an unmarked or wrapped cancellation
     * exception and an {@code InterruptedException}
     * without this run's delivery, returns {@code false}. Must be called on the runner
     * thread from {@link #run()}, after the runner is withdrawn and any delivery has finished, and
     * before the thread's entry interrupt flag is restored.
     *
     * @param failure the late failure; the original object is logged at either level
     * @return {@code true} for a cancellation acknowledgement, else {@code false}
     */
    private boolean acknowledgesCancellation(Throwable failure) {
        if (failure instanceof CheckpointCancellation || cancellationAbortRan.getAsBoolean()) {
            return true;
        }
        return failure instanceof InterruptedException
                && cancellationInterruptDelivered
                && !Thread.currentThread().isInterrupted();
    }

    /**
     * Waits until no cancellation interrupt delivery is in progress. Exit calls it after
     * withdrawing the runner, before reading {@link #cancellationInterruptDelivered}, and before
     * restoring the thread's entry interrupt state.
     */
    private void awaitInterruptDelivery() {
        /* A delivery that woke this run's blocking call registered before its interrupt (the
         * interrupt synchronizes-with the woken call), so once this wait finishes the marker states
         * whether interrupt() returned normally. */
        while (interruptDeliveryInProgress) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /** Names the task and its phase hint while the future is pending. */
    @Override
    protected @Nullable String pendingToString() {
        /* The diagnostic rechecks completion after reading the hint, so a hint that
         * raced with completion never leaks into the terminal branch. The name and phase
         * fields are never cleared on completion, so no retained-local copy is needed. */
        return "task='" + taskLabel() + "', phase=" + phase();
    }

    @Override
    protected void interruptTask() {
        interruptDeliveryInProgress = true;
        try {
            Thread executing = runner;
            if (executing != null) {
                executing.interrupt();
                cancellationInterruptDelivered = true;
            }
        } finally {
            interruptDeliveryInProgress = false;
        }
    }

    @Override
    protected void afterDone() {
        if (!isCancelled()) {
            return;
        }
        if (phase.compareAndSet(ExecutionPhase.SUBMITTED, ExecutionPhase.CANCELLED_BEFORE_RUN)) {
            skipExecution();
        } else if (phase.compareAndSet(ExecutionPhase.RUNNING, ExecutionPhase.CANCEL_REQUESTED_RUNNING)) {
            skipExecutionIfPending();
        }
    }

    private void skipExecutionIfPending() {
        ExecutionRecord record = executionRecord;
        if (record != null && record.skipIfPending()) {
            releaseCallable();
        }
    }
}

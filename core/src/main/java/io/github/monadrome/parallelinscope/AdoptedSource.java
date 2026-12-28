package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verify;
import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.base.MoreObjects;
import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.internal.InternalFutures;
import java.lang.ref.WeakReference;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Kernel state of one adopted group member: a caller-supplied future the group owns from {@code
 * runAll()} on, mirrored into the member future the group binds, classifies, and freezes.
 *
 * <p>Lifecycle: the declaration creates the instance; preparation attaches the member's execution
 * context, whose execution slot stands for the source's outstanding work; then exactly one of {@link
 * #connect()} (the group admitted the member) or {@link #abandon()} (admission failed) claims the
 * source. A connected source settles the mirror through this class's own listener, which writes the
 * end time first; cancelling the mirror cancels the source with the mirror's own interrupt flag
 * ({@code cancel(true)} for every framework cancellation).
 *
 * <p>A listener of the source that throws while the group cancels it is logged and never
 * interrupts the group's cancellation cascade or cleanup. The execution slot is released once the
 * source has settled. The group does not close the source's value; resource lifetime remains with
 * the source's own pipeline or the value's recipient.
 */
final class AdoptedSource {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdoptedSource.class);

    private final String name;
    private final ListenableFuture<?> source;
    private final Mirror mirror = new Mirror();

    /** Set by the one winner between {@link #connect()} and {@link #abandon()}. */
    private final AtomicBoolean claimed = new AtomicBoolean();

    /** Guards {@link #sourceSettled()}: its listener and a cancellation may both observe the settle. */
    private final AtomicBoolean settled = new AtomicBoolean();

    private volatile boolean connected;

    // Token retirement cancels inline. A separate request can finish cancellation during
    // rollback, so remember which thread actually saw the failure without retaining it.
    private volatile @Nullable WeakReference<Thread> failedCancellationCaller;

    private volatile @Nullable TaskExecutionContext context;

    AdoptedSource(String name, ListenableFuture<?> source) {
        this.name = name;
        this.source = source;
    }

    /** The member future the group binds and classifies. */
    ListenableFuture<Object> mirror() {
        return mirror;
    }

    /** Attaches the prepared member context; called once on the admitting thread before binding. */
    void attach(TaskExecutionContext prepared) {
        verify(prepared.executionRecord() != null, "an adopted member must own an execution slot");
        this.context = prepared;
    }

    /**
     * Connects the source to the mirror after the group and member tokens are bound. A mirror the
     * group cancelled earlier has already cancelled the source; the connection still registers the
     * settle listener, so the execution slot is released when the source finally settles.
     */
    void connect() {
        verify(claimed.compareAndSet(false, true), "adopted source '%s' was already claimed", name);
        TaskExecutionContext prepared = verifyNotNull(context, "adopted member '%s' was not prepared", name);
        verify(verifyNotNull(prepared.executionRecord()).claim(), "adopted member '%s' already left UNCLAIMED", name);
        prepared.markStarted(System.nanoTime());
        connected = true;
        try {
            source.addListener(this::sourceSettled, directExecutor());
        } catch (Throwable failure) {
            connectionFailed(failure);
        }
    }

    /**
     * Registration can throw before or after invoking the listener. Preserve any earlier outcome
     * and observe actual exit even if the source declines cancellation or retained the listener.
     */
    private void connectionFailed(Throwable failure) {
        if (mirror.rejectConnection(failure)) {
            cancelSource(true);
        } else {
            warn("listener registration for adopted member '{}' failed after completion", failure);
        }
        if (settled.get()) {
            return;
        }
        try {
            releaseWhenSettled(this::sourceSettled);
        } catch (Throwable refusal) {
            warn("could not register an exit listener for adopted member '{}'", refusal);
        }
    }

    /** Exclude any cancellation failure that preceded the group's startup rollback. */
    void beginRecovery() {
        failedCancellationCaller = null;
    }

    /** Release an unconnected source and retire its execution slot on settlement. */
    void abandon(Throwable startup) {
        abandon(startup, new ParRuntime.Admission());
    }

    /** Sample only at actual recovery actions. A later discard of a claimed source is a no-op. */
    void recordCancellationFailure(ParRuntime.Admission admission) {
        WeakReference<Thread> caller = failedCancellationCaller;
        if (admission.attempt != null && caller != null && caller.get() == Thread.currentThread()) {
            admission.attempt.recoveryFailed = true;
        }
    }

    void abandon(Throwable startup, ParRuntime.Admission admission) {
        if (!claimed.compareAndSet(false, true)) {
            return;
        }
        TaskExecutionContext prepared = context;
        ExecutionRecord record = prepared == null ? null : prepared.executionRecord();
        if (record != null) {
            record.claim();
        }
        // The mirror propagates cancellation once, including when startup already cancelled it.
        mirror.cancel(true);
        recordCancellationFailure(admission);
        if (record != null) {
            try {
                releaseWhenSettled(record::exited);
            } catch (Throwable failure) {
                // As in connect(), give a still-pending source one exit-only retry. Either
                // registration may have retained the callback. Only one can release the slot.
                // Attach both failures to the original. A shared callback may throw startup
                // again on the retry, which must never create a suppression cycle.
                admission.recoveryFailed(startup, failure);
                admission.recover(startup, () -> releaseWhenSettled(record::exited));
            }
        }
    }

    /**
     * Runs {@code release} on confirmed settlement. Registration may throw after retaining or
     * invoking the callback, so the action must be idempotent. Recheck before rethrowing so an
     * exit during registration is still observed.
     */
    private void releaseWhenSettled(Runnable release) {
        if (source.isDone()) {
            release.run();
            return;
        }
        try {
            source.addListener(release, directExecutor());
        } catch (Throwable failure) {
            // Settlement can race a rejected registration. Only release a confirmed exit.
            if (source.isDone()) {
                release.run();
            }
            throw failure;
        }
    }

    private void sourceSettled() {
        if (!settled.compareAndSet(false, true)) {
            return;
        }
        TaskExecutionContext prepared = verifyNotNull(context);
        prepared.markEnded(System.nanoTime());
        try {
            verifyNotNull(prepared.executionRecord()).exited();
        } finally {
            if (!mirror.isDone()) {
                mirror.settleFrom(source);
            }
        }
    }

    /**
     * Cancels the source on the group's behalf; a failing listener of the source is only logged. A
     * listener that throws an {@link Error} stops Guava from running the source's later listeners,
     * which can include this member's settle listener, so a connected source that is done by now is
     * settled here instead.
     */
    private void cancelSource(boolean mayInterruptIfRunning) {
        try {
            source.cancel(mayInterruptIfRunning);
        } catch (Throwable listenerFailure) {
            try {
                failedCancellationCaller = new WeakReference<>(Thread.currentThread());
            } catch (Throwable ignored) {
                // Failure to capture attribution cannot interrupt cancellation.
            }
            warn("a listener of adopted member '{}' failed while the group cancelled it", listenerFailure);
        }
        if (connected && source.isDone()) {
            sourceSettled();
        }
    }

    /** A failing logging backend must never interrupt cancellation or the remaining submissions. */
    private void warn(String message, Throwable failure) {
        try {
            LOGGER.warn(message, name, failure);
        } catch (Throwable ignored) {
        }
    }

    /**
     * The member future propagates its own cancellation to the source with the same
     * {@code wasInterrupted()} flag. A framework cascade
     * always cancels with {@code cancel(true)}, while the mirror's own {@code cancel(false)} only
     * completes it as cancelled after the source already settled.
     */
    private final class Mirror extends FailurePreservingFuture<Object> {
        /**
         * Publishes the listener registration error as a {@link SubmissionException}. Returns
         * true only if this failure won the race with cancellation or inline delivery.
         */
        boolean rejectConnection(Throwable failure) {
            return setException(new SubmissionException(failure));
        }

        void settleFrom(ListenableFuture<?> settled) {
            if (settled.isCancelled()) {
                cancel(false);
                return;
            }
            // Guava can expose a stored failure without constructing ExecutionException(cause),
            // which would invoke user rendering. Other futures still need the ordinary read.
            // Only AbstractFuture guarantees a final, nonblocking implementation of this hook.
            if (settled instanceof AbstractFuture<?>) {
                Throwable failure = InternalFutures.tryInternalFastPathGetFailure((AbstractFuture<?>) settled);
                if (failure != null) {
                    setException(failure);
                    return;
                }
            }
            Object value;
            try {
                value = Futures.getDone(settled);
            } catch (ExecutionException failure) {
                Throwable cause = ResultObjects.readFailureDetail(
                        () -> MoreObjects.firstNonNull(failure.getCause(), failure), failure);
                setException(cause);
                return;
            } catch (CancellationException cancelled) {
                cancel(false);
                return;
            } catch (Throwable readFailure) {
                setException(readFailure);
                return;
            }
            set(value);
        }

        /** Names the adopted member while the mirror still waits on its source. */
        @Override
        protected @Nullable String pendingToString() {
            return "member='" + name + "'";
        }

        @Override
        protected void afterDone() {
            if (isCancelled()) {
                cancelSource(wasInterrupted());
            }
        }
    }
}

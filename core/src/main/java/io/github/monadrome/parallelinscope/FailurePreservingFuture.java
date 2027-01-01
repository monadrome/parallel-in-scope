package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verifyNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A task, adopted mirror or submission signal that preserves the exact failure without rendering it. */
abstract class FailurePreservingFuture<V> extends CancellationTarget implements ListenableFuture<V> {
    private static final Logger LOGGER = LoggerFactory.getLogger(FailurePreservingFuture.class);
    /** Keeps scope decisions inline and reports callback exceptions by type. */
    static final Executor DIRECT_LISTENER = action -> dispatchListener(action, directExecutor(), null);

    private final Completion completion = new Completion();

    /*
     * Keep the value or original failure in Guava's single atomic settlement. A side field
     * could expose a failure that lost to cancellation. Internal readers consume that data
     * directly. Only throwing reads construct ExecutionException, without rendering the cause.
     * Cancellation stays a real future cancellation, including the interrupt and cleanup hooks.
     */
    private final class Completion extends AbstractFuture<ImmediateResult<V>> implements Executor {
        /** Share this task's cancellation target across its inline listeners. */
        @Override
        public void execute(Runnable action) {
            dispatchListener(action, directExecutor(), FailurePreservingFuture.this);
        }

        boolean publish(ImmediateResult<V> result) {
            return super.set(result);
        }

        boolean interruptionRequested() {
            return super.wasInterrupted();
        }

        // Guava invokes interruptTask on the winning cancel call before afterDone and listeners.
        // Only that call may consume the failure, even if a listener calls cancel again.
        private @Nullable Throwable interruptFailure;
        private volatile @Nullable Recovery listenerRecovery;

        void listenerFailed() {
            Recovery owner = listenerRecovery;
            if (owner != null && owner.get() == Thread.currentThread()) {
                owner.failed = true;
            }
        }

        @Override
        public boolean cancel(boolean interrupt) {
            try {
                if (!super.cancel(interrupt)) {
                    return false;
                }
            } catch (Throwable failure) {
                listenerRecovery = null;
                rememberCancellationFailure();
                if (interruptFailure == null) {
                    throw failure;
                }
                warnFailure(LOGGER, "Task settlement failed after interrupt refusal with", failure);
            }
            listenerRecovery = null;
            Throwable refused = interruptFailure;
            if (refused != null) {
                interruptFailure = null;
                rethrowCancellationFailure(refused);
            }
            return true;
        }

        @Override
        protected void interruptTask() {
            try {
                FailurePreservingFuture.this.interruptTask();
            } catch (Throwable failure) {
                rememberCancellationFailure();
                interruptFailure = failure;
            }
        }

        @Override
        protected void afterDone() {
            // Only the winner reaches afterDone. The task can settle between a listener's
            // initial isDone check and its insertion, on a different caller.
            if (isCancelled()) {
                listenerRecovery = currentRecovery();
            }
            FailurePreservingFuture.this.afterDone();
        }

        // A timed get may format the future as settlement wins. Keep the outer diagnostic.
        @Override
        public String toString() {
            return FailurePreservingFuture.this.toString();
        }
    }

    /** Publishes a possibly null value. Returns true only if this call won settlement. */
    final boolean set(@Nullable V value) {
        return completion.publish(ImmediateResult.succeeded(value));
    }

    /** Publishes the original failure as data. Returns true only if this call won settlement. */
    final boolean setException(Throwable failure) {
        return completion.publish(failed(failure));
    }

    private static <T> ImmediateResult<T> failed(Throwable failure) {
        return ImmediateResult.failed(
                failure instanceof SubmissionException
                        ? FailureCause.submissionRejected(failure)
                        : FailureCause.userCodeFailure(failure));
    }

    /** Whether the winning cancellation requested interruption, regardless of interrupt delivery. */
    final boolean wasInterrupted() {
        return completion.interruptionRequested();
    }

    /** Called before cancellation cleanup when the caller requests interruption. */
    protected void interruptTask() {}

    /** Runs after settlement and before Guava delivers the registered listeners. */
    protected void afterDone() {}

    /** Returns a diagnostic hint or null. Settlement may race this pending-state query. */
    protected abstract @Nullable String pendingToString();

    /**
     * Reads a completed, non-cancelled input before token attribution. The result carries any
     * original failure as data. Guava's completed read preserves the caller's interrupt flag.
     */
    static <T> ImmediateResult<T> settledResult(ListenableFuture<T> input) {
        if (input instanceof FailurePreservingFuture) {
            try {
                return verifyNotNull(Futures.getDone(((FailurePreservingFuture<T>) input).completion));
            } catch (ExecutionException impossible) {
                throw new AssertionError("the completion carries failures as data", impossible);
            }
        }
        try {
            return ImmediateResult.succeeded(Futures.getDone(input));
        } catch (ExecutionException failure) {
            return failed(verifyNotNull(failure.getCause()));
        }
    }

    /**
     * Signals success without retaining the value in an aggregate. A failed result becomes a
     * cancelled signal. Cancelling a pending transform still cancels the same completion,
     * forwarding the interrupt request to the execution or adopted source.
     */
    final ListenableFuture<@Nullable Void> outcomeSignal() {
        return Futures.transformAsync(
                completion,
                result -> result.successful() ? Futures.immediateVoidFuture() : Futures.immediateCancelledFuture(),
                directExecutor());
    }

    @Override
    public final boolean cancel(boolean interrupt) {
        return completion.cancel(interrupt);
    }

    @Override
    public final boolean isCancelled() {
        return completion.isCancelled();
    }

    @Override
    public final boolean isDone() {
        return completion.isDone();
    }

    @Override
    public final void addListener(Runnable action, Executor executor) {
        // A listener registered after settlement runs for the registering caller, even
        // when that caller is cancelling other tasks under the same token.
        registerListener(completion, action, executor, completion.isDone() ? null : this);
    }

    /** Task listeners can report a recovery failure. Read-only views have no cancellation target. */
    static void registerListener(
            ListenableFuture<?> sink, Runnable action, Executor executor, @Nullable FailurePreservingFuture<?> target) {
        checkNotNull(action, "listener cannot be null");
        checkNotNull(executor, "executor cannot be null");
        if (directExecutor().equals(executor)) {
            sink.addListener(action, target == null ? DIRECT_LISTENER : target.completion);
        } else {
            sink.addListener(action, listener -> dispatchListener(listener, executor, target));
        }
    }

    /** Pass the original action to the executor so queued work retains only the listener. */
    private static void dispatchListener(
            Runnable action, Executor executor, @Nullable FailurePreservingFuture<?> target) {
        try {
            executor.execute(action);
        } catch (Exception failure) {
            // Guava would log the original exception here, including undeclared checked
            // exceptions. Keep Errors visible to the caller that delivered the listener.
            if (target != null) {
                target.completion.listenerFailed();
            }
            warnFailure(LOGGER, "Future listener dispatch failed with", failure);
        }
    }

    @Override
    public final @Nullable V get() throws InterruptedException, ExecutionException {
        return verifyNotNull(completion.get()).valueOrThrow();
    }

    @Override
    public final @Nullable V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        return verifyNotNull(completion.get(timeout, unit)).valueOrThrow();
    }

    /** Keeps failure rendering safe even when completion races Guava's timeout diagnostic. */
    @Override
    public final String toString() {
        String hint = isDone() ? null : pendingToString();
        String status = isDone() ? ResultObjects.doneBranch(this, this) : "PENDING, info=[" + hint + "]";
        return getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(this)) + "[status=" + status
                + "]";
    }
}

package io.github.monadrome.parallelinscope;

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

/** A task or adopted mirror whose failed reads preserve the exact cause without rendering it. */
abstract class FailurePreservingFuture<V> implements ListenableFuture<V> {
    private final Completion completion = new Completion();

    /*
     * Keep the value or original failure in Guava's single atomic settlement. A side field
     * could expose a failure that lost to cancellation. Internal readers consume that data
     * directly. Only throwing reads construct ExecutionException, without rendering the cause.
     * Cancellation stays a real future cancellation, including the interrupt and cleanup hooks.
     */
    private final class Completion extends AbstractFuture<ImmediateResult<V>> {
        boolean publish(ImmediateResult<V> result) {
            return set(result);
        }

        boolean interruptionRequested() {
            return wasInterrupted();
        }

        @Override
        protected void interruptTask() {
            FailurePreservingFuture.this.interruptTask();
        }

        @Override
        protected void afterDone() {
            FailurePreservingFuture.this.afterDone();
        }

        // A timed get may format the future as settlement wins. Keep the outer diagnostic.
        @Override
        public String toString() {
            return FailurePreservingFuture.this.toString();
        }
    }

    final boolean set(@Nullable V value) {
        return completion.publish(ImmediateResult.succeeded(value));
    }

    final boolean setException(Throwable failure) {
        return completion.publish(failed(failure));
    }

    private static <T> ImmediateResult<T> failed(Throwable failure) {
        return ImmediateResult.failed(
                failure instanceof SubmissionException
                        ? FailureCause.submissionRejected(failure)
                        : FailureCause.userCodeFailure(failure));
    }

    final boolean wasInterrupted() {
        return completion.interruptionRequested();
    }

    /** Called before cancellation cleanup when the caller requests interruption. */
    protected void interruptTask() {}

    /** Runs after settlement and before Guava delivers the registered listeners. */
    protected void afterDone() {}

    protected abstract @Nullable String pendingToString();

    /** The raw outcome of a settled, non-cancelled future, before token attribution. */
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
        completion.addListener(action, executor);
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

package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.AbstractFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

/** A task or adopted mirror whose failed reads preserve the exact cause without rendering it. */
abstract class FailurePreservingFuture<V> extends AbstractFuture<V> {
    /*
     * Guava constructs ExecutionException(cause), which calls cause.toString() before a
     * listener can classify the failure. Publish a safe carrier in the same atomic settlement
     * as the failure. A separate cause field could expose a failure that lost to cancellation.
     */
    @Override
    protected final boolean setException(Throwable failure) {
        return super.setException(new StoredFailure(failure));
    }

    @Override
    public final @Nullable V get() throws InterruptedException, ExecutionException {
        try {
            return super.get();
        } catch (ExecutionException failure) {
            throw originalFailure(failure);
        }
    }

    @Override
    public final @Nullable V get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return super.get(timeout, unit);
        } catch (ExecutionException failure) {
            throw originalFailure(failure);
        }
    }

    /** Keeps failure rendering safe even when completion races Guava's timeout diagnostic. */
    @Override
    public final String toString() {
        String hint = isDone() ? null : pendingToString();
        String status = isDone() ? ResultObjects.doneBranch(this, this) : "PENDING, info=[" + hint + "]";
        return getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(this)) + "[status=" + status
                + "]";
    }

    private static ExecutionException originalFailure(ExecutionException failure) {
        Throwable stored = failure.getCause();
        if (stored instanceof StoredFailure) {
            Throwable original = ((StoredFailure) stored).original;
            return new ExecutionException(original.getClass().getName(), original);
        }
        return failure;
    }

    /** Only the carrier's fixed text is visible to Guava's exception constructor. */
    private static final class StoredFailure extends Exception {
        private static final long serialVersionUID = 1L;
        private final Throwable original;

        StoredFailure(Throwable original) {
            super(null, null, false, false);
            this.original = original;
        }
    }
}

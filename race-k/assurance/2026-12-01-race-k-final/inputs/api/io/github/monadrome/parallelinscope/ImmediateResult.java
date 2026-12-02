package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import com.google.common.base.Verify;
import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * A terminal value or failure, independent of execution and resource lifetime.
 *
 * <p>Success may contain null. Every other outcome contains a throwable; reading it throws an
 * ExecutionException with that same throwable as its cause, including cancellation. This shallowly
 * immutable container never waits, checks interruption, or changes the execution that produced it.
 */
public final class ImmediateResult<T> {

    /**
     * Creates an already successful result, including a null value.
     */
    public static <T> ImmediateResult<T> succeeded(@Nullable T value) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a failed result preserving the original throwable in {@link #failure()}.
     */
    public static <T> ImmediateResult<T> failed(FailureCause cause) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a cancelled result preserving the supplied throwable for transport reads.
     */
    public static <T> ImmediateResult<T> cancelled(CancellationReason reason, Throwable failure) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the immutable logical termination represented by this result.
     */
    public TaskTermination<T> termination() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the closed failure cause, or null unless this result failed.
     */
    @Nullable
    public FailureCause failureCause() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the closed cancellation reason, or null unless this result was cancelled.
     */
    @Nullable
    public CancellationReason cancellationReason() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the original failure, or null on success.
     */
    @Nullable
    public Throwable failure() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Whether the termination is {@link TaskTermination.Kind#SUCCESS}, matching {@link
     * TaskExitObservation#successful()}.
     *
     * @return {@code true} exactly when this result holds a value
     */
    public boolean successful() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Consumes the three canonical task termination branches.
     */
    public <R> R fold(Function<? super @Nullable T, ? extends R> onSuccess, Function<? super FailureCause, ? extends R> onFailure, Function<? super CancellationReason, ? extends R> onCancelled) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Reads the value immediately, or wraps the stored failure without changing its identity.
     *
     * @return the successful value, possibly null
     * @throws ExecutionException with the stored failure as its cause for every non-success outcome
     */
    @Nullable
    public T valueOrThrow() throws ExecutionException {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a read-only, already-completed Guava adapter for this frozen value or failure.
     * Cancellation always returns false and {@code isCancelled()} is always false. Stored failures,
     * including cancellation exceptions, become {@link ExecutionException} causes without conversion.
     * Both {@code get} methods read immediately and preserve the calling thread's interrupt flag.
     * The adapter represents result transport only; it does not wait for execution exit or runtime
     * quiescence. Listeners run through the consumer's executor, outside the completed business scope.
     * Its {@code toString()} renders the adapter's own identity in Guava's future envelope, with
     * the same value and failure redaction as this result's diagnostic.
     */
    public ListenableFuture<@Nullable T> asFuture() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a diagnostic string naming the termination branch and either the value's identity or
     * the failure's type, for example {@code ImmediateResult[kind=FAILED,
     * failure=java.lang.IllegalStateException]}. A success value renders as
     * {@code SimpleClassName@identityHash} ("null" when null); its own {@code toString} is never
     * called, and a failure renders as its type only — neither its rendering nor its message ever
     * runs — so logging a result neither leaks contents nor runs user rendering code. The format
     * is for logs and debuggers, not for parsing. Identity stays reference identity: results with
     * equal contents are distinct objects.
     */
    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Immutable logical termination of one task.
 *
 * <p>A termination is exactly one of success, failure, or cancellation. It records the logical
 * outcome only: it does not say whether user code ran, and it is independent from physical thread
 * exit. Use execution-exit observation APIs before releasing resources shared with a task.
 *
 * @param <T> the successful value type
 */
public final class TaskTermination<T> {

    /**
     * The three mutually exclusive logical termination branches.
     */
    public enum Kind {

        /**
         * The callable produced a value.
         */
        SUCCESS,
        /**
         * User code or submission failed.
         */
        FAILED,
        /**
         * The task was cancelled.
         */
        CANCELLED
    }

    /**
     * Creates a successful termination carrying {@code value}, which may be null.
     */
    public static <T> TaskTermination<T> success(@Nullable T value) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a failed termination using its closed failure cause.
     */
    public static <T> TaskTermination<T> failed(FailureCause failureCause) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a cancelled termination; cancellation may happen before or after user code starts.
     */
    public static <T> TaskTermination<T> cancelled(CancellationReason reason) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the branch kind.
     */
    public Kind kind() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the successful value, or null for a non-success branch or a successful null value.
     */
    @Nullable
    public T value() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the closed failure cause, or null unless {@link #kind()} is {@code FAILED}.
     */
    @Nullable
    public FailureCause failureCause() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the cancellation reason, or null unless {@link #kind()} is {@code CANCELLED}.
     */
    @Nullable
    public CancellationReason cancellationReason() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns whether this is the success branch.
     */
    public boolean successful() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Applies one handler for each branch without exposing a mutable or extensible union.
     */
    public <R> R fold(Function<? super @Nullable T, ? extends R> onSuccess, Function<? super FailureCause, ? extends R> onFailure, Function<? super CancellationReason, ? extends R> onCancelled) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a diagnostic string naming the branch and its payload; a success
     * value renders as {@code SimpleClassName@identityHash} ("null" when null), never through its
     * own {@code toString}. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

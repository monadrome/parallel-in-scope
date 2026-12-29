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

    /** The three mutually exclusive logical termination branches. */
    public enum Kind {
        /** The callable produced a value. */
        SUCCESS,
        /** User code or submission failed. */
        FAILED,
        /** The task was cancelled. */
        CANCELLED
    }

    private final Kind kind;
    private final @Nullable T value;
    private final @Nullable FailureCause failureCause;
    private final @Nullable CancellationReason cancellationReason;

    private TaskTermination(
            Kind kind,
            @Nullable T value,
            @Nullable FailureCause failureCause,
            @Nullable CancellationReason cancellationReason) {
        this.kind = checkNotNull(kind, "kind cannot be null");
        this.value = value;
        this.failureCause = failureCause;
        this.cancellationReason = cancellationReason;
    }

    /**
     * Creates a successful termination carrying {@code value}, which may be null.
     *
     * @param <T> the successful value type
     * @param value the task value, possibly null
     * @return a success even when the value is null
     */
    public static <T> TaskTermination<T> success(@Nullable T value) {
        return new TaskTermination<>(Kind.SUCCESS, value, null, null);
    }

    /**
     * Creates a failed termination using its closed failure cause.
     *
     * @param <T> the successful value type
     * @param failureCause the classification and original throwable
     * @return a failure carrying the supplied cause
     */
    public static <T> TaskTermination<T> failed(FailureCause failureCause) {
        return new TaskTermination<>(
                Kind.FAILED, null, checkNotNull(failureCause, "failureCause cannot be null"), null);
    }

    /**
     * Creates a cancelled termination; cancellation may happen before or after user code starts.
     *
     * @param <T> the successful value type
     * @param reason the recorded cancellation reason
     * @return a cancellation independent of execution exit
     */
    public static <T> TaskTermination<T> cancelled(CancellationReason reason) {
        return new TaskTermination<>(Kind.CANCELLED, null, null, checkNotNull(reason, "reason cannot be null"));
    }

    /**
     * Returns the branch kind.
     *
     * @return one of {@code SUCCESS}, {@code FAILED} or {@code CANCELLED}
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Check {@link #successful()} to distinguish a successful null from a missing value.
     *
     * @return the value on success, possibly null, or {@code null} on failure or cancellation
     */
    public @Nullable T value() {
        return value;
    }

    /**
     * Identifies which stage failed and preserves the original throwable.
     *
     * @return the recorded failure, or {@code null} for success or cancellation
     */
    public @Nullable FailureCause failureCause() {
        return failureCause;
    }

    /**
     * Identifies the cancellation recorded for this task, which can differ from its scope.
     *
     * @return the recorded reason, or {@code null} for success or failure
     */
    public @Nullable CancellationReason cancellationReason() {
        return cancellationReason;
    }

    /**
     * Returns whether this is the success branch.
     *
     * @return {@code true} for any successful value, including null
     */
    public boolean successful() {
        return kind == Kind.SUCCESS;
    }

    /**
     * Validates all three handlers, then calls only the one matching the task outcome.
     * An exception from that handler propagates to the caller.
     *
     * @param <R> the common handler result type
     * @param onSuccess receives the successful value, which may be null
     * @param onFailure receives the failure classification and its original cause
     * @param onCancelled receives the cancellation reason
     * @return the value produced by the matching handler
     * @throws NullPointerException if any handler is null, including an unused handler
     */
    public <R> R fold(
            Function<? super @Nullable T, ? extends R> onSuccess,
            Function<? super FailureCause, ? extends R> onFailure,
            Function<? super CancellationReason, ? extends R> onCancelled) {
        checkNotNull(onSuccess, "onSuccess cannot be null");
        checkNotNull(onFailure, "onFailure cannot be null");
        checkNotNull(onCancelled, "onCancelled cannot be null");
        switch (kind) {
            case SUCCESS:
                return onSuccess.apply(value);
            case FAILED:
                return onFailure.apply(checkNotNull(failureCause, "failureCause cannot be null"));
            case CANCELLED:
                return onCancelled.apply(checkNotNull(cancellationReason, "cancellationReason cannot be null"));
            default:
                throw new AssertionError("unknown task termination kind: " + kind);
        }
    }

    /**
     * Returns a diagnostic string naming the branch and its payload; a success
     * value renders as {@code SimpleClassName@identityHash} ("null" when null), never through its
     * own {@code toString}. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        if (kind == Kind.SUCCESS) {
            return "TaskTermination[kind=" + kind + ", value=" + ResultObjects.render(value, this) + ']';
        }
        if (kind == Kind.FAILED) {
            return "TaskTermination[kind=" + kind + ", failure=" + failureCause + ']';
        }
        return "TaskTermination[kind=" + kind + ", cancellation=" + cancellationReason + ']';
    }
}

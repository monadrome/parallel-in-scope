package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import com.google.common.base.Verify;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Immutable three-state logical termination of a Batch or Group scope.
 *
 * <p>A scope termination is exactly one of success, failure, or cancellation. The failure and
 * cancellation payloads are read directly from the matching branch accessor; the other branch's
 * accessors return {@code null}. Instances are created only through the restricted factories, so
 * a branch never carries another branch's payload. The value is safe for concurrent reads and holds
 * one primary outcome per scope run; member outcomes remain available on the scope result.
 */
public final class ScopeTermination {

    /**
     * The mutually exclusive scope states.
     */
    public enum Kind {

        /**
         * The scope's success condition held: every logical member succeeded, or, for a {@link
         * Par#raceK} race, {@code k} members succeeded and the rest may have any termination.
         */
        SUCCESS,
        /**
         * A primary member or combine failure ended the scope.
         */
        FAILED,
        /**
         * A cancellation reason ended the scope.
         */
        CANCELLED
    }

    /**
     * Returns the shared immutable successful scope termination, without a failure or cancellation payload.
     */
    public static ScopeTermination succeeded() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a failed scope termination with one primary failure cause.
     *
     * @param failureCause the closed failure classification, retaining the original throwable
     * @param failedTask the failed task identity recorded by the caller, or {@code null} when the
     *     recording path has none
     */
    public static ScopeTermination failed(FailureCause failureCause, @Nullable String failedTask) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a cancelled scope termination with one primary cancellation reason.
     */
    public static ScopeTermination cancelled(CancellationReason cancellationReason) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the scope state.
     */
    public Kind kind() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the primary failure cause, or null unless {@link #kind()} is {@code FAILED}.
     */
    @Nullable
    public FailureCause failureCause() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the primary cancellation reason, or null unless {@link #kind()} is {@code CANCELLED}.
     */
    @Nullable
    public CancellationReason cancellationReason() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the original throwable of the primary failure, by identity, or null for success and
     * cancellation.
     */
    @Nullable
    public Throwable failure() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the task identity recorded with the primary failure, or null on success, on
     * cancellation, and when the recording path supplied none. A group failure records the failed
     * member or terminal combine name; the value is diagnostic metadata, not a lookup key.
     */
    @Nullable
    public String failedTask() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns whether the scope's success condition held; see {@link Kind#SUCCESS}. A successful
     * {@link Par#raceK} race can still hold failed or cancelled candidates.
     */
    public boolean successful() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

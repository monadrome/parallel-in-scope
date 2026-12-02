package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Stable task-level cancellation reason with an optional diagnostic source identity.
 *
 * <p>The source is diagnostic metadata. It distinguishes nested parents, members, deadlines, and
 * request handles without making callers depend on internal scope names for classification.
 */
public final class CancellationReason {

    /**
     * The stable task-level cancellation categories.
     */
    public enum Kind {

        /**
         * A caller cancelled the task or its owning scope.
         */
        CANCELLED_BY_CALLER,
        /**
         * Cancellation propagated from an enclosing scope.
         */
        CANCELLED_BY_PARENT_SCOPE,
        /**
         * The task's effective deadline expired.
         */
        DEADLINE_EXCEEDED,
        /**
         * A sibling's non-success made the task moot. Under {@link JoinPolicy#FAIL_FAST} it marks
         * the siblings cancelled after a failure or a direct member cancellation; under {@link
         * JoinPolicy#AWAIT_ALL} it marks only a terminal combine skipped because some member did
         * not succeed.
         */
        ABORTED_BY_FAIL_FAST,
        /**
         * A member cancellation caused a containing scope to stop.
         */
        CANCELLED_BY_MEMBER,
        /**
         * A {@link Par#raceK} race already accepted its {@code k} winners, so the task was no
         * longer needed. The race itself succeeded; only the unfinished candidates carry this
         * reason.
         */
        QUORUM_REACHED
    }

    public static CancellationReason cancelledByCaller() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason cancelledByCaller(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason cancelledByParentScope() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason cancelledByParentScope(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason deadlineExceeded() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason deadlineExceeded(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason abortedByFailFast() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason abortedByFailFast(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    public static CancellationReason cancelledByMember(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates the reason for a task cancelled because its {@link Par#raceK} race had already
     * accepted its winners.
     *
     * @param source the diagnostic identity of the race, usually its batch name
     * @return a {@link Kind#QUORUM_REACHED} reason carrying {@code source}
     */
    public static CancellationReason quorumReached(String source) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the stable category.
     */
    public Kind kind() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the diagnostic source identity.
     */
    public String source() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

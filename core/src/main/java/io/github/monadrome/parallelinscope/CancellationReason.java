package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Stable task-level cancellation reason with an optional diagnostic source identity.
 *
 * <p>The source is diagnostic metadata. It distinguishes nested parents, members, deadlines, and
 * request handles without making callers depend on internal scope names for classification.
 */
public final class CancellationReason {

    /** The stable task-level cancellation categories. */
    public enum Kind {
        /** A caller cancelled the task or its owning scope. */
        CANCELLED_BY_CALLER,
        /**
         * The owning scope cancelled this task, including after a request signal or the
         * direct cancellation of another group member under {@link JoinPolicy#FAIL_FAST}.
         * An inherited deadline expiry retains {@link #DEADLINE_EXCEEDED}.
         */
        CANCELLED_BY_PARENT_SCOPE,
        /** The task's effective deadline expired. */
        DEADLINE_EXCEEDED,
        /**
         * A failure triggered {@link JoinPolicy#FAIL_FAST} and cancelled unfinished siblings,
         * including tasks still awaiting submission. Under the same policy, siblings cancelled
         * after a direct member cancellation report {@link #CANCELLED_BY_PARENT_SCOPE}.
         * Under {@link JoinPolicy#AWAIT_ALL} this reason marks a skipped combine when the
         * skip wins the scope decision. A group combine's own timeout takes precedence
         * and reports {@link #DEADLINE_EXCEEDED}.
         * A race also uses it when too few candidates can still succeed.
         */
        ABORTED_BY_FAIL_FAST,
        /** A member cancellation caused a containing scope to stop. */
        CANCELLED_BY_MEMBER,
        /**
         * A {@link MappedBatch#raceK} race already accepted its {@code k} winners, so the task was no
         * longer needed. The race itself succeeded; only the unfinished candidates carry this
         * reason.
         */
        QUORUM_REACHED
    }

    private static final String UNSPECIFIED_SOURCE = "unspecified";

    private final Kind kind;
    private final String source;

    private CancellationReason(Kind kind, String source) {
        this.kind = checkNotNull(kind, "kind cannot be null");
        this.source = checkNotNull(source, "source cannot be null");
    }

    /**
     * Creates a reason for caller cancellation.
     *
     * @return a {@link Kind#CANCELLED_BY_CALLER} reason with an unspecified source
     */
    public static CancellationReason cancelledByCaller() {
        return cancelledByCaller(UNSPECIFIED_SOURCE);
    }

    /**
     * Creates a reason for caller cancellation.
     *
     * @param source the diagnostic identity to include in the reason
     * @return a {@link Kind#CANCELLED_BY_CALLER} reason carrying {@code source}
     */
    public static CancellationReason cancelledByCaller(String source) {
        return new CancellationReason(Kind.CANCELLED_BY_CALLER, source);
    }

    /**
     * Creates a reason for cancellation by the owning scope.
     *
     * @return a {@link Kind#CANCELLED_BY_PARENT_SCOPE} reason with an unspecified source
     */
    public static CancellationReason cancelledByParentScope() {
        return cancelledByParentScope(UNSPECIFIED_SOURCE);
    }

    /**
     * Creates a reason for cancellation by the owning scope.
     *
     * @param source the diagnostic identity to include in the reason
     * @return a {@link Kind#CANCELLED_BY_PARENT_SCOPE} reason carrying {@code source}
     */
    public static CancellationReason cancelledByParentScope(String source) {
        return new CancellationReason(Kind.CANCELLED_BY_PARENT_SCOPE, source);
    }

    /**
     * Creates a reason for an expired deadline.
     *
     * @return a {@link Kind#DEADLINE_EXCEEDED} reason with an unspecified source
     */
    public static CancellationReason deadlineExceeded() {
        return deadlineExceeded(UNSPECIFIED_SOURCE);
    }

    /**
     * Creates a reason for an expired deadline.
     *
     * @param source the diagnostic identity to include in the reason
     * @return a {@link Kind#DEADLINE_EXCEEDED} reason carrying {@code source}
     */
    public static CancellationReason deadlineExceeded(String source) {
        return new CancellationReason(Kind.DEADLINE_EXCEEDED, source);
    }

    /**
     * Creates a reason for a fail-fast cancellation.
     *
     * @return a {@link Kind#ABORTED_BY_FAIL_FAST} reason with an unspecified source
     */
    public static CancellationReason abortedByFailFast() {
        return abortedByFailFast(UNSPECIFIED_SOURCE);
    }

    /**
     * Creates a reason for a fail-fast cancellation.
     *
     * @param source the diagnostic identity to include in the reason
     * @return a {@link Kind#ABORTED_BY_FAIL_FAST} reason carrying {@code source}
     */
    public static CancellationReason abortedByFailFast(String source) {
        return new CancellationReason(Kind.ABORTED_BY_FAIL_FAST, source);
    }

    /**
     * Creates a reason for a group cancelled by a member.
     *
     * @param source the diagnostic identity to include in the reason
     * @return a {@link Kind#CANCELLED_BY_MEMBER} reason carrying {@code source}
     */
    public static CancellationReason cancelledByMember(String source) {
        return new CancellationReason(Kind.CANCELLED_BY_MEMBER, source);
    }

    /**
     * Creates the reason for a task cancelled because its {@link MappedBatch#raceK} race had already
     * accepted its winners.
     *
     * @param source the diagnostic identity of the race, usually its batch name
     * @return a {@link Kind#QUORUM_REACHED} reason carrying {@code source}
     */
    public static CancellationReason quorumReached(String source) {
        return new CancellationReason(Kind.QUORUM_REACHED, source);
    }

    /**
     * Returns the stable category.
     *
     * @return the cancellation category for programmatic checks
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the diagnostic source identity.
     *
     * @return the supplied source or {@code "unspecified"} if none was supplied
     */
    public String source() {
        return source;
    }

    @Override
    public String toString() {
        return "CancellationReason[kind=" + kind + ", source=" + source + ']';
    }
}

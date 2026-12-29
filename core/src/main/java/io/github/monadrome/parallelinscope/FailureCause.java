package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Closed classification of a failed task while retaining the original throwable.
 *
 * <p>The class is intentionally final. Java 8 has no sealed classes, so callers select one of the
 * two factories instead of constructing or extending an arbitrary failure branch.
 */
public final class FailureCause {

    /** The stable failure categories exposed by the task termination model. */
    public enum Kind {
        /** User code or a user-owned callback threw. */
        USER_CODE_FAILURE,
        /** Executor handoff or another submission-stage operation failed. */
        SUBMISSION_REJECTED
    }

    private final Kind kind;
    private final Throwable cause;

    private FailureCause(Kind kind, Throwable cause) {
        this.kind = checkNotNull(kind, "kind cannot be null");
        this.cause = checkNotNull(cause, "cause cannot be null");
    }

    /**
     * Creates a user-code failure retaining {@code cause} by identity.
     *
     * @param cause the throwable raised by user code or a callback
     * @return a {@link Kind#USER_CODE_FAILURE} carrying that same object
     */
    public static FailureCause userCodeFailure(Throwable cause) {
        return new FailureCause(Kind.USER_CODE_FAILURE, cause);
    }

    /**
     * Creates a submission rejection retaining {@code cause} by identity.
     *
     * @param cause the throwable from the failed submission
     * @return a {@link Kind#SUBMISSION_REJECTED} carrying that same object
     */
    public static FailureCause submissionRejected(Throwable cause) {
        return new FailureCause(Kind.SUBMISSION_REJECTED, cause);
    }

    /**
     * Returns the stable failure category.
     *
     * @return the classification assigned when the failure was recorded
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the original throwable.
     *
     * @return the exact throwable passed to the factory
     */
    public Throwable cause() {
        return cause;
    }

    /**
     * Returns whether this is a user-code failure.
     *
     * @return {@code true} for {@link Kind#USER_CODE_FAILURE}
     */
    public boolean userCodeFailure() {
        return kind == Kind.USER_CODE_FAILURE;
    }

    /**
     * Returns whether this is a submission-stage rejection.
     *
     * @return {@code true} for {@link Kind#SUBMISSION_REJECTED}
     */
    public boolean submissionRejected() {
        return kind == Kind.SUBMISSION_REJECTED;
    }

    /**
     * Returns a diagnostic string naming the category and the cause's type only; the throwable's
     * {@code toString} and message never run, so logging a failure can neither throw nor copy a
     * message that may carry credentials. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        return "FailureCause[kind=" + kind + ", cause=" + ResultObjects.renderFailure(cause, this) + ']';
    }
}

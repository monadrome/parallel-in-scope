package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Closed classification of a failed task while retaining the original throwable.
 *
 * <p>The class is intentionally final. Java 8 has no sealed classes, so callers select one of the
 * two factories instead of constructing or extending an arbitrary failure branch.
 */
public final class FailureCause {

    /**
     * The stable failure categories exposed by the task termination model.
     */
    public enum Kind {

        /**
         * User code or a user-owned callback threw.
         */
        USER_CODE_FAILURE,
        /**
         * Executor handoff or another submission-stage operation failed.
         */
        SUBMISSION_REJECTED
    }

    /**
     * Creates a user-code failure retaining {@code cause} by identity.
     */
    public static FailureCause userCodeFailure(Throwable cause) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Creates a submission rejection retaining {@code cause} by identity.
     */
    public static FailureCause submissionRejected(Throwable cause) {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the stable failure category.
     */
    public Kind kind() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns the original throwable.
     */
    public Throwable cause() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns whether this is a user-code failure.
     */
    public boolean userCodeFailure() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns whether this is a submission-stage rejection.
     */
    public boolean submissionRejected() {
        throw new UnsupportedOperationException("sanitized API view");
    }

    /**
     * Returns a diagnostic string naming the category and the cause's type only; the throwable's
     * {@code toString} and message never run, so logging a failure can neither throw nor copy a
     * message that may carry credentials. The format is for logs and debuggers, not for parsing.
     */
    @Override
    public String toString() {
        throw new UnsupportedOperationException("sanitized API view");
    }
}

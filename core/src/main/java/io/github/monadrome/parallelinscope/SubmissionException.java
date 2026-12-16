package io.github.monadrome.parallelinscope;

/**
 * Identifies a failed executor handoff or listener registration for an adopted member.
 * {@code TaskGroup} classifies member failures by this type, so it must stay
 * a distinct shared type rather than being wrapped anonymously.
 */
final class SubmissionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    SubmissionException(Throwable cause) {
        super("Task submission failed", cause);
    }
}

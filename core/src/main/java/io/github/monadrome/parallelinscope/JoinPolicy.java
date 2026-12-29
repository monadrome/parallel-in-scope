package io.github.monadrome.parallelinscope;

/**
 * When a batch or group decides its outcome, declared once per scope at admission through {@link
 * BatchOptions#joinPolicy(JoinPolicy)} or {@link ScopeStart#joinPolicy(JoinPolicy)}.
 *
 * <p>The policy changes only when the scope's outcome is decided. Once it is decided, everything
 * still running is cancelled and interrupted exactly as before. A deadline, a {@code cancelOn}
 * source, and an enclosing scope's cancellation cancel the scope under either policy. Either way
 * the scope termination is the first failure in input or declaration order when any member failed
 * (see {@link ScopeTermination}), and {@code orThrow()} throws that failure.
 */
public enum JoinPolicy {

    /**
     * The default. The first member that does not succeed decides the outcome: a failure or a
     * direct member cancellation cancels every unfinished sibling. Siblings cancelled after a
     * failure end {@code CANCELLED} with {@link CancellationReason.Kind#ABORTED_BY_FAIL_FAST}.
     * Siblings cancelled by the group after a direct member cancellation report {@link
     * CancellationReason.Kind#CANCELLED_BY_PARENT_SCOPE}.
     */
    FAIL_FAST,

    /**
     * The outcome is decided when every member has settled. A member failure or a direct member
     * cancellation ends only that member; its siblings run to completion and keep their own
     * results. A batch keeps submitting after a mapper failure.
     *
     * <p>Under either policy, if {@code execute()} throws before starting a batch element,
     * submission stops. That element and later elements report {@link
     * FailureCause.Kind#SUBMISSION_REJECTED} unless cancellation wins first for the
     * individual element. A saturated pool that runs the mapper inline and returns normally
     * has completed the handoff.
     *
     * <p>Under {@code AWAIT_ALL}, a terminal combine runs only when every member succeeded.
     * If any member did not succeed, the combine is cancelled without running when the
     * last member settles, with {@link CancellationReason.Kind#ABORTED_BY_FAIL_FAST}.
     */
    AWAIT_ALL
}

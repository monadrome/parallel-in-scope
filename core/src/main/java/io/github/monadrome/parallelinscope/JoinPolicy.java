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
     * results. A batch keeps submitting after a mapper failure. If the executor rejects a
     * handoff, the rejected element and every later element fail with {@link
     * FailureCause.Kind#SUBMISSION_REJECTED} under either policy. A declared terminal combine
     * still runs only when every member succeeded. When the last member settles
     * and any member did not succeed, the combine is cancelled without running, with {@link
     * CancellationReason.Kind#ABORTED_BY_FAIL_FAST}.
     */
    AWAIT_ALL
}

package io.github.monadrome.parallelinscope;

/**
 * When a batch or group decides its outcome, declared once per scope at admission through {@link
 * BatchOptions#joinPolicy(JoinPolicy)} or {@link ScopeStart#joinPolicy(JoinPolicy)}.
 *
 * <p>For {@code runAll()}, the policy determines how a member failure or direct cancellation
 * affects other members. Deadlines, {@code cancelOn} and parent cancellation apply under both
 * policies. If any task failed, {@link ScopeTermination} reports the first failure in input or
 * declaration order, with the combine last.
 *
 * <p>In a batch, if {@code execute()} throws before starting an element, submission stops.
 * That element and later elements report {@link FailureCause.Kind#SUBMISSION_REJECTED} unless
 * cancellation wins first for the individual element. {@link #FAIL_FAST} requests cancellation
 * of unfinished earlier work. {@link #AWAIT_ALL} lets earlier work continue. A saturated pool
 * that runs the mapper inline and returns normally has completed the handoff.
 *
 * <p>A group submits its members independently. A rejected member's submission failure affects
 * siblings according to the group's policy.
 */
public enum JoinPolicy {

    /**
     * The default. A mapper or group member failure triggers cancellation of unfinished
     * siblings. Siblings cancelled by that failure report {@link
     * CancellationReason.Kind#ABORTED_BY_FAIL_FAST}. After a batch handoff failure,
     * fail-fast cancellation targets unfinished earlier work and preserves the submission
     * failures of the rejected element and later elements.
     *
     * <p>A directly cancelled group member causes the group to request cancellation of
     * unfinished siblings. Those cancelled by the group report {@link
     * CancellationReason.Kind#CANCELLED_BY_PARENT_SCOPE}.
     */
    FAIL_FAST,

    /**
     * Wait for all members to settle. An individual failure or direct member cancellation
     * does not cancel siblings. A batch continues submitting after a mapper failure.
     * A group continues submitting other members after a rejected submission.
     *
     * <p>A terminal combine requires every member to succeed. Otherwise, once all members
     * settle, the scope requests cancellation of the combine. The combine reports
     * {@link CancellationReason.Kind#ABORTED_BY_FAIL_FAST} if that request wins, or the
     * reason for an earlier scope cancellation. A group combine's own timeout takes
     * precedence and reports {@link CancellationReason.Kind#DEADLINE_EXCEEDED}.
     */
    AWAIT_ALL
}

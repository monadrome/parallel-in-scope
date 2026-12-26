package io.github.monadrome.parallelinscope;

import com.google.common.util.concurrent.ListenableFuture;
import java.util.concurrent.CancellationException;
import org.jspecify.annotations.Nullable;

/**
 * Maps a {@link CancellationToken}'s committed state onto the {@link CancellationReason} of the work
 * it cancelled. This is the single implementation of the token-to-reason attribution table shared by
 * {@code TaskGroup} member classification, {@code TaskFuture} termination attribution and
 * observation snapshots, and batch reports.
 *
 * <p>The mapping reads the token as the single authority, because a token commits its state before
 * cancelling the futures bound to it:
 *
 * <ul>
 *   <li>{@code TIMEOUT} → {@link CancellationReason.Kind#DEADLINE_EXCEEDED}
 *   <li>{@code FAIL_FAST} → {@link CancellationReason.Kind#ABORTED_BY_FAIL_FAST}
 *   <li>{@code QUORUM_REACHED} → {@link CancellationReason.Kind#QUORUM_REACHED}
 *   <li>{@code CANCELLED} → {@link CancellationReason.Kind#CANCELLED_BY_PARENT_SCOPE}: the
 *       token-as-a-whole was cancelled, which is the post-hoc view of the owning unit
 *   <li>{@code PROPAGATED_CANCELLED} → the token carries no reason of its own, so {@link
 *       CancellationToken#originState()} walks the parent chain: an originating {@code TIMEOUT}
 *       stays {@code DEADLINE_EXCEEDED}, anything else (including a won race) is {@code
 *       CANCELLED_BY_PARENT_SCOPE}
 *   <li>{@code RUNNING}/{@code COMPLETED} → no framework cancellation path committed; the caller
 *       supplies what an unattributed cancellation means in its context via {@code whenUncommitted}
 * </ul>
 */
final class TokenOutcomes {

    private TokenOutcomes() {}

    /**
     * Attributes work cancelled under {@code token} from the token's committed state.
     *
     * @param token the token owning the cancelled work
     * @param source the diagnostic source identity carried by the reason
     * @param whenUncommitted the reason when the token is still {@code RUNNING} or {@code
     *     COMPLETED}, meaning no framework path cancelled the work (for example a direct user
     *     cancellation); null lets an uncommitted token yield null
     * @return the attributed reason, or {@code whenUncommitted} when no framework cancellation
     *     path committed
     */
    static @Nullable CancellationReason cancellationReason(
            CancellationToken token, String source, @Nullable CancellationReason whenUncommitted) {
        switch (token.state()) {
            case TIMEOUT:
                return CancellationReason.deadlineExceeded(source);
            case FAIL_FAST:
                return CancellationReason.abortedByFailFast(source);
            case QUORUM_REACHED:
                return CancellationReason.quorumReached(source);
            case PROPAGATED_CANCELLED:
                return token.originState() == CancellationToken.State.TIMEOUT
                        ? CancellationReason.deadlineExceeded(source)
                        : CancellationReason.cancelledByParentScope(source);
            case CANCELLED:
                return CancellationReason.cancelledByParentScope(source);
            case COMPLETED:
            case RUNNING:
            default:
                return whenUncommitted;
        }
    }

    /**
     * A checkpoint or interruption can beat the cancellation cascade to settlement. An abort
     * can also produce a truncated value or an exception from the closed resource. Only a
     * committed token turns those outcomes into cancellation. Submission failures and errors
     * always keep their own attribution.
     */
    static boolean mayReflectCancellation(ImmediateResult<?> result, ListenableFuture<?> settled) {
        FailureCause failure = result.failureCause();
        if (failure != null) {
            Throwable cause = failure.cause();
            if (failure.submissionRejected() || !(cause instanceof Exception)) {
                return false;
            }
            if (cause instanceof CancellationException || cause instanceof InterruptedException) {
                return true;
            }
        }
        return settled instanceof ExecutionPhaseHintFuture
                && ((ExecutionPhaseHintFuture<?>) settled).cancellationAbortRan();
    }
}

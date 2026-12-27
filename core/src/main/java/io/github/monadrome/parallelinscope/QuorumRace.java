package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationToken.State.FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationToken.State.QUORUM_REACHED;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * The first-{@code k}-successes decision of one {@link MappedBatch#raceK} batch, used as the business
 * outcome its {@link CancellationToken} binds.
 *
 * <p>The race counts each candidate's settle-time termination exactly once, in the order the
 * race accepts them. It is won when it accepts the {@code k}th success, and lost as soon as a
 * miss (a failure, rejection, or cancellation) leaves fewer than {@code k} successes reachable.
 * After that single decision the winner prefix and the deciding miss are frozen; later events,
 * including the cancellation cascade the decision triggers, are ignored. The deciding thread runs
 * three steps in order: the token's commit, completing this future with {@code null} however the
 * race was decided (which completes the token's future and so cancels nested scopes), and only
 * then the cancellation of the losers. A completed race therefore implies the token has committed
 * its state, whichever transition won. The outcome is read from the token state, {@link
 * #winnerIndices()}, and {@link #decidingMiss()}, never from this future's value.
 *
 * <p>Cancelling this future, which the token does when an explicit or parent cancellation wins,
 * first closes the tally so the accepted prefix stays frozen, then cancels every candidate with the
 * same interrupt flag.
 */
final class QuorumRace extends AbstractFuture<Object> {

    /**
     * The token side of a decision: commits the token's state, whether or not another transition
     * committed first, and returns the cancellation of the losers to run after the race completes.
     */
    interface Commit {
        @Nullable
        Runnable commit(boolean won);
    }

    private final int quorum;
    private final List<? extends ListenableFuture<?>> candidates;
    private final AtomicReference<Tally> tally;
    private volatile @Nullable Commit decisionCommit;

    /**
     * Creates a race and subscribes it to every candidate's settle termination.
     *
     * @param quorum the number of successes that win, {@code 1 <= quorum <= candidates.size()}
     * @param candidates the batch views, in input order, created before this call so their
     *     settle terminations are pinned before this race reads them
     */
    QuorumRace(int quorum, List<? extends Task<?>> candidates) {
        checkArgument(
                quorum >= 1 && quorum <= candidates.size(), "quorum %s is outside [1, %s]", quorum, candidates.size());
        this.quorum = quorum;
        this.candidates = ImmutableList.copyOf(candidates);
        this.tally = new AtomicReference<>(new Tally(null, 0, candidates.size(), -1, false));
        for (int index = 0; index < candidates.size(); index++) {
            int position = index;
            ListenableFuture<? extends TaskTermination<?>> settled =
                    candidates.get(index).terminationFuture();
            settled.addListener(() -> accept(position, settledSuccessfully(settled)), directExecutor());
        }
    }

    /**
     * Connect before submission. A losing deadline must leave the cascade to the deciding
     * thread so nested scopes see the committed reason before a candidate is interrupted.
     */
    ListenableFuture<?> bindRace(
            CancellationToken token, ListenableFuture<?> submitCanceller, ScheduledExecutorService timer) {
        ListenableFuture<?> allFutures = ScopeJoin.allWork(candidates, submitCanceller);
        return token.bindOutcome(
                allFutures,
                timer,
                commit -> {
                    decisionCommit = won -> {
                        // Even a losing commit must drain the window. A concurrent cancellation
                        // can be suspended between its commit and cancelling the token future.
                        commit.tryCommit(won ? QUORUM_REACHED : FAIL_FAST);
                        return () -> allFutures.cancel(true);
                    };
                    return this;
                },
                CancellationToken.LateDeadline.DEFER_TO_WINNER);
    }

    /**
     * Returns the accepted winner positions in acceptance order: exactly {@code k} after a win, and
     * the successes accepted before the race was decided or cancelled otherwise. Stable once
     * {@link #isDone()}.
     */
    ImmutableList<Integer> winnerIndices() {
        return Verify.verifyNotNull(tally.get()).winners();
    }

    /**
     * Returns the position of the miss that made the race unwinnable, or {@code -1} when the race
     * won, was cancelled, or is still open.
     */
    int decidingMiss() {
        return Verify.verifyNotNull(tally.get()).decidingMiss;
    }

    private static boolean settledSuccessfully(ListenableFuture<? extends TaskTermination<?>> settled) {
        try {
            return Verify.verifyNotNull(Futures.getDone(settled)).successful();
        } catch (ExecutionException brokenPin) {
            return false;
        }
    }

    private void accept(int position, boolean success) {
        /* One CAS publishes each event; the event that flips decided is the single decision, and
         * it completes this future only after the winners and the deciding miss are visible. */
        while (true) {
            Tally current = Verify.verifyNotNull(tally.get());
            if (current.decided) {
                return;
            }
            Tally next = current.after(position, success, quorum);
            if (tally.compareAndSet(current, next)) {
                if (next.decided) {
                    decide(next.decidingMiss < 0);
                }
                return;
            }
        }
    }

    /**
     * Runs the decision's three steps. Completing this race completes the token's future, which
     * cancels nested scopes before the losers are interrupted, so a nested scope running inline in
     * a loser reads its parent's cancellation rather than a bare interrupt.
     */
    private void decide(boolean won) {
        Runnable cancelLosers = null;
        try {
            Commit commit = decisionCommit;
            if (commit != null) {
                cancelLosers = commit.commit(won);
            }
        } finally {
            // The freeze waits for this future, so it completes even if the commit throws.
            set(null);
        }
        if (cancelLosers != null) {
            cancelLosers.run();
        }
    }

    /** Closes the tally before cancelling, so no success accepted later joins the frozen prefix. */
    @CanIgnoreReturnValue
    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        tally.updateAndGet(current -> Verify.verifyNotNull(current).decided ? current : current.closed());
        return super.cancel(mayInterruptIfRunning);
    }

    @Override
    protected void afterDone() {
        if (isCancelled()) {
            boolean interrupt = wasInterrupted();
            for (ListenableFuture<?> candidate : candidates) {
                candidate.cancel(interrupt);
            }
        }
    }

    /** One accepted winner position, linked to the one accepted before it. */
    private static final class Winner {
        final int position;
        final @Nullable Winner previous;

        Winner(int position, @Nullable Winner previous) {
            this.position = position;
            this.previous = previous;
        }
    }

    /**
     * Immutable race counters; {@code undecided} counts candidates whose termination is unread.
     * Winners form a linked chain from the latest, so accepting one is O(1).
     */
    private static final class Tally {
        final @Nullable Winner latest;
        final int winnerCount;
        final int undecided;
        final int decidingMiss;
        final boolean decided;

        Tally(@Nullable Winner latest, int winnerCount, int undecided, int decidingMiss, boolean decided) {
            this.latest = latest;
            this.winnerCount = winnerCount;
            this.undecided = undecided;
            this.decidingMiss = decidingMiss;
            this.decided = decided;
        }

        Tally after(int position, boolean success, int quorum) {
            int remaining = undecided - 1;
            if (success) {
                int accepted = winnerCount + 1;
                return new Tally(new Winner(position, latest), accepted, remaining, -1, accepted == quorum);
            }
            boolean unreachable = winnerCount + remaining < quorum;
            return new Tally(latest, winnerCount, remaining, unreachable ? position : -1, unreachable);
        }

        Tally closed() {
            return new Tally(latest, winnerCount, undecided, -1, true);
        }

        ImmutableList<Integer> winners() {
            Integer[] positions = new Integer[winnerCount];
            Winner winner = latest;
            for (int index = winnerCount - 1; index >= 0; index--) {
                Winner current = Verify.verifyNotNull(winner);
                positions[index] = current.position;
                winner = current.previous;
            }
            return ImmutableList.copyOf(positions);
        }
    }

    @Override
    protected @Nullable String pendingToString() {
        Tally current = Verify.verifyNotNull(tally.get());
        return "quorum=" + quorum + ", winners=" + current.winners() + ", undecided=" + current.undecided;
    }
}

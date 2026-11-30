package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The first-{@code k}-successes decision of one {@link Par#raceK} batch, used as the business
 * outcome its {@link CancellationToken} binds.
 *
 * <p>The race counts each candidate's settle-time termination exactly once, in the order the
 * race accepts them. It succeeds when it accepts the {@code k}th success, and fails as soon as a
 * miss (a failure, rejection, or cancellation) leaves fewer than {@code k} successes reachable.
 * After that single decision the winner prefix and the deciding miss are frozen; later events,
 * including the cancellation cascade the decision triggers, are ignored. The deciding thread runs
 * the token's commit before it completes this future, so a completed race implies the token has
 * committed its state, whichever transition won.
 *
 * <p>Cancelling this future, which the token does when a deadline, a {@code cancelOn} source, or
 * a parent wins, cancels every candidate with the same interrupt flag.
 */
final class QuorumRace extends AbstractFuture<Object> {

    private final int quorum;
    private final List<? extends ListenableFuture<?>> candidates;
    private final AtomicReference<Tally> tally;
    private volatile @Nullable Consumer<Boolean> decisionCommit;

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
        this.tally = new AtomicReference<>(new Tally(ImmutableList.of(), candidates.size(), -1, false));
        for (int index = 0; index < candidates.size(); index++) {
            int position = index;
            ListenableFuture<? extends TaskTermination<?>> settled =
                    candidates.get(index).terminationFuture();
            settled.addListener(() -> accept(position, settledSuccessfully(settled)), directExecutor());
        }
    }

    /**
     * Installs the token commit the deciding thread runs before completing this race; {@code true}
     * means the race was won. Called once, by the bind, before any candidate is handed off. A race
     * decided without one (its bind found the deadline already expired) only completes.
     */
    void commitDecisionWith(Consumer<Boolean> commit) {
        decisionCommit = checkNotNull(commit, "commit cannot be null");
    }

    /**
     * Returns the accepted winner positions in acceptance order: exactly {@code k} after a win, and
     * the successes accepted before the decision otherwise. Stable once {@link #isDone()}.
     */
    ImmutableList<Integer> winnerIndices() {
        return Verify.verifyNotNull(tally.get()).winners;
    }

    /**
     * Returns the position of the miss that made the race unwinnable, or {@code -1} when the race
     * won or is still open.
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
                    // The freeze waits for this future, so it completes even if the commit throws.
                    try {
                        Consumer<Boolean> commit = decisionCommit;
                        if (commit != null) {
                            commit.accept(next.decidingMiss < 0);
                        }
                    } finally {
                        if (next.decidingMiss < 0) {
                            set(null);
                        } else {
                            setException(
                                    new LeanCancellationException("race can no longer reach " + quorum + " successes"));
                        }
                    }
                }
                return;
            }
        }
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

    /** Immutable race counters; {@code undecided} counts candidates whose termination is unread. */
    private static final class Tally {
        final ImmutableList<Integer> winners;
        final int undecided;
        final int decidingMiss;
        final boolean decided;

        Tally(ImmutableList<Integer> winners, int undecided, int decidingMiss, boolean decided) {
            this.winners = winners;
            this.undecided = undecided;
            this.decidingMiss = decidingMiss;
            this.decided = decided;
        }

        Tally after(int position, boolean success, int quorum) {
            int remaining = undecided - 1;
            if (success) {
                ImmutableList<Integer> accepted = ImmutableList.<Integer>builderWithExpectedSize(winners.size() + 1)
                        .addAll(winners)
                        .add(position)
                        .build();
                return new Tally(accepted, remaining, -1, accepted.size() == quorum);
            }
            boolean unreachable = winners.size() + remaining < quorum;
            return new Tally(winners, remaining, unreachable ? position : -1, unreachable);
        }
    }

    @Override
    protected @Nullable String pendingToString() {
        Tally current = Verify.verifyNotNull(tally.get());
        return "quorum=" + quorum + ", winners=" + current.winners + ", undecided=" + current.undecided;
    }
}

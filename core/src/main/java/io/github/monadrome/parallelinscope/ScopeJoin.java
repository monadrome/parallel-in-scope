package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static io.github.monadrome.parallelinscope.CancellationToken.State.COMPLETED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.FAIL_FAST;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.DeliveryErrors;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/** Selects the join policy and builds independent signals for the decision and the drain. */
final class ScopeJoin {
    private ScopeJoin() {}

    /**
     * Connects this token to submitted work under {@link JoinPolicy#FAIL_FAST} and arms its
     * deadline; see {@link #bind(CancellationToken, List, ListenableFuture, ScheduledExecutorService, JoinPolicy)}.
     */
    static ListenableFuture<?> bind(
            CancellationToken token,
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer) {
        return bind(token, futures, submitCanceller, timer, JoinPolicy.FAIL_FAST);
    }

    /**
     * Connects this token to submitted work and arms its deadline.
     *
     * <p>Under {@link JoinPolicy#FAIL_FAST} it commits
     * {@code COMPLETED} when every future succeeds, {@code TIMEOUT} when its deadline expires first,
     * and {@code FAIL_FAST} when any future fails or is cancelled. Under {@link
     * JoinPolicy#AWAIT_ALL} a failed or cancelled future commits nothing: the token commits {@code
     * COMPLETED} once every future has settled, whatever each settled as, unless its deadline, an
     * explicit cancellation, or its parent committed first. Every cancelling transition cancels the
     * futures and the submission canceller; cancelling an already-successful future is a no-op, so
     * a late cancel never destroys a recorded result. An already-expired deadline commits {@code
     * TIMEOUT} synchronously and cancels the futures before this method returns, so no submitted
     * task can still enter user code on an expired deadline.
     *
     * <p>Register settle listeners before binding. A deadline, another task or an external
     * cancellation can still commit the token while a listener runs.
     *
     * @param token shared signal for this work
     * @param futures task futures whose result types may differ, as with a batch and its combine
     * @param submitCanceller the submission future to cancel with the tasks
     * @param timer fallback scheduler used to detect the deadline when this token's tree carries
     *     no domain scheduler of its own
     * @param joinPolicy when a future's failure or cancellation decides this token
     * @return the aggregate that completes when every submitted future and the submission
     *     canceller are done, so callers tracking completion reuse it instead of building a
     *     second aggregate over the same futures
     */
    static ListenableFuture<?> bind(
            CancellationToken token,
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> submitCanceller,
            ScheduledExecutorService timer,
            JoinPolicy joinPolicy) {
        boolean failFast = checkNotNull(joinPolicy, "joinPolicy cannot be null") == JoinPolicy.FAIL_FAST;
        /* A deadline action already dispatched when another transition wins still cancels: when the
         * work settled the token future first, it is the only canceller left for the submission
         * handle. */
        ListenableFuture<?> allFutures = allWork(token, futures, submitCanceller);
        return token.bindOutcome(
                allFutures, timer, commit -> joinOutcome(token, futures, allFutures, failFast, commit));
    }

    /** The submission can outlive the last task. Both ordinary joins and races wait for it. */
    static ListenableFuture<?> allWork(
            CancellationToken token, List<? extends ListenableFuture<?>> futures, ListenableFuture<?> submitCanceller) {
        return new Work(token, outcomeSignals(futures, submitCanceller), null);
    }

    static ListenableFuture<?> raceWork(QuorumRace race, ListenableFuture<?> submitCanceller) {
        return new Work(race.token, outcomeSignals(race.inputs, submitCanceller), race);
    }

    /** Report each candidate to the broadcaster before Guava can fold them into one failure. */
    static void cancelRace(@Nullable ListenableFuture<?> work, DeliveryErrors errors) {
        if (work instanceof Work) {
            QuorumRace race = ((Work) work).race;
            if (race != null) {
                race.cancel(true, errors);
            }
        }
    }

    /** Only token delivery isolates runtime refusals. Direct work cancellation reports them. */
    static void cancelWork(ListenableFuture<?> work, DeliveryErrors errors) {
        if (work instanceof Work) {
            Work aggregate = (Work) work;
            aggregate.cancelInputs(true, failure -> errors.fromListener(aggregate.token, failure));
        } else {
            work.cancel(true);
        }
    }

    /**
     * Guava calls afterDone before notifying listeners. Defer each refusal until the winning
     * cancel call returns from Guava, when we know which caller's error policy applies.
     */
    abstract static class Aggregate<V> extends AbstractFuture<V> {
        final CancellationToken token;
        final ImmutableList<? extends ListenableFuture<?>> inputs;
        private @Nullable List<Throwable> refusals;

        Aggregate(CancellationToken token, List<? extends ListenableFuture<?>> inputs) {
            this.token = token;
            this.inputs = ImmutableList.copyOf(inputs);
        }

        @Override
        protected final void afterDone() {
            if (isCancelled()) {
                refusals = token.cancelAll(inputs, wasInterrupted());
            }
        }

        @Override
        public boolean cancel(boolean interrupt) {
            DeliveryErrors errors = new DeliveryErrors();
            boolean cancelled = cancelInputs(interrupt, errors::record);
            errors.rethrow();
            return cancelled;
        }

        final boolean cancelInputs(boolean interrupt, Consumer<Throwable> report) {
            Throwable listenerFailure = null;
            try {
                if (!super.cancel(interrupt)) {
                    return false;
                }
            } catch (Throwable failure) {
                listenerFailure = failure;
            }
            List<Throwable> failures = refusals;
            refusals = null;
            if (failures != null) {
                failures.forEach(report);
            }
            if (listenerFailure != null) {
                report.accept(listenerFailure);
            }
            return true;
        }
    }

    /** Observe settlement through Guava and cancel every signal even when an earlier one throws. */
    private static final class Work extends Aggregate<Void> {
        final @Nullable QuorumRace race;

        Work(CancellationToken token, List<ListenableFuture<?>> signals, @Nullable QuorumRace race) {
            super(token, signals);
            this.race = race;
            Futures.successfulAsList(signals).addListener(() -> set(null), directExecutor());
        }

        @Override
        protected String pendingToString() {
            return "signals=" + inputs.size();
        }
    }

    /** Waits for all signals, forwarding cancellation without running an interruptible action. */
    static ListenableFuture<?> allSettled(List<? extends ListenableFuture<?>> futures) {
        return Futures.successfulAsList(outcomeSignals(futures, null));
    }

    /** Only success versus non-success matters to the token and the combine gate. */
    private static ListenableFuture<?> failFastOutcome(List<? extends ListenableFuture<?>> futures) {
        return Futures.allAsList(outcomeSignals(futures, null));
    }

    private static List<ListenableFuture<?>> outcomeSignals(
            List<? extends ListenableFuture<?>> futures, @Nullable ListenableFuture<?> submission) {
        List<ListenableFuture<?>> signals = new ArrayList<>(futures.size() + (submission == null ? 0 : 1));
        for (ListenableFuture<?> future : futures) {
            signals.add(outcomeSignal(future));
        }
        if (submission != null) {
            signals.add(outcomeSignal(submission));
        }
        return signals;
    }

    private static ListenableFuture<?> outcomeSignal(ListenableFuture<?> future) {
        // Registration on the completion preserves the view's listener order. Keep an
        // independent signal for each aggregate so their cancellation paths stay separate.
        ListenableFuture<?> source = future instanceof Task ? ((Task<?>) future).delegate() : future;
        if (source instanceof FailurePreservingFuture) {
            return ((FailurePreservingFuture<?>) source).outcomeSignal();
        }
        // Guava can log Errors and secondary failures during aggregation. Convert
        // failures of ordinary futures to cancellation before the aggregate sees them.
        return Futures.catchingAsync(
                future, Throwable.class, ignored -> Futures.immediateCancelledFuture(), directExecutor());
    }

    /**
     * Builds the join-policy business outcome over {@code futures} and connects its commit: {@code
     * COMPLETED} on success, and under fail-fast {@code FAIL_FAST} plus cancellation on failure.
     */
    private static ListenableFuture<?> joinOutcome(
            CancellationToken token,
            List<? extends ListenableFuture<?>> futures,
            ListenableFuture<?> allFutures,
            boolean failFast,
            CancellationToken.Commit commit) {
        // Fail-fast decides on the first failure or cancellation; await-all only once all settled.
        ListenableFuture<?> businessOutcome = failFast ? failFastOutcome(futures) : allSettled(futures);
        Futures.addCallback(
                businessOutcome,
                new FutureCallback<Object>() {
                    @Override
                    public void onSuccess(@Nullable Object result) {
                        commit.tryCommit(COMPLETED);
                    }

                    @Override
                    public void onFailure(Throwable failure) {
                        /* An await-all aggregate never fails; it is only ever cancelled through the
                         * futureToken bridge, after another transition already committed. */
                        if (failFast) {
                            token.decide(commit, FAIL_FAST, null, allFutures);
                        }
                    }
                },
                FailurePreservingFuture.DIRECT_LISTENER);
        return businessOutcome;
    }
}

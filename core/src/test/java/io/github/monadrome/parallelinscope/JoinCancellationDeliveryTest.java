package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class JoinCancellationDeliveryTest {
    @Test
    void aBrokenSettlementPinCannotWinTheRace() {
        CancellationToken token = CancellationToken.create();
        var failure = new IllegalStateException("classification failed");
        // Let observation succeed so only the later settle pin sees the classification failure.
        var observed = new AtomicBoolean();
        var candidate = ExecutionPhaseHintFuture.create(() -> 7, null, () -> {
            if (observed.get()) {
                throw failure;
            }
            return false;
        });
        var batch = PreparedStates.batchOver(token, List.of(candidate));
        batch.results().get(0).completionFuture().addListener(() -> observed.set(true), directExecutor());
        var race = PreparedStates.raceOver(token, batch, 1, new ManualClock().scheduler());

        candidate.run();

        assertThat(race.isDone()).isTrue();
        assertThat(token.state()).isEqualTo(CancellationToken.State.FAIL_FAST);
        assertThat(race.winnerIndices()).isEmpty();
        assertThat(race.decidingMiss()).isZero();
        assertThatThrownBy(() -> batch.finishRace(race))
                .isInstanceOf(AssertionError.class)
                .cause()
                .isSameAs(failure);
    }

    @Test
    void recoveryCountsAnAggregateCancellationFailureCapturedByAnInlineCallback() {
        var context = PreparedStates.singleTaskContext("rollback");
        var token = context.multiTaskContext().cancellationToken();
        var task = TaskSubmissions.prepare(context, () -> 7);
        var secondary = new AssertionError("cancellation listener failed");
        task.addListener(
                () -> {
                    throw secondary;
                },
                directExecutor());
        var aggregate = ScopeJoin.allSettled(List.of(task));
        // The callback captures the exception before it reaches the recovering caller.
        var first = ExecutionPhaseHintFuture.create(() -> 1);
        ListenableFuture<Boolean> callback =
                Futures.whenAllComplete(first).call(() -> aggregate.cancel(true), directExecutor());
        var completion = ScopeJoin.bind(
                token,
                List.of(first, task),
                Futures.immediateVoidFuture(),
                new ManualClock().scheduler(),
                JoinPolicy.AWAIT_ALL);

        try (ParRuntime runtime =
                ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            var counts = runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.BATCH);
            var attempt = new ScopeLifecycleMetrics.Attempt(counts, new ScopeTiming());
            var primary = new IllegalStateException("startup failed");
            new ParRuntime.Admission(attempt).retireStartup(token, primary);
            attempt.finish(false);

            assertThat(completion.isDone()).isTrue();
            assertThat(task.isCancelled()).isTrue();
            assertThatThrownBy(() -> Futures.getDone(callback))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isSameAs(secondary);
            assertThat(primary).hasNoSuppressedExceptions();
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        }
    }
}

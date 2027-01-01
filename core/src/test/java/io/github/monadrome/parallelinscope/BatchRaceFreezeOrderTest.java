package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.SettableFuture;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The freeze of a {@link MappedBatch#raceK} batch waits for the race decision.
 *
 * <p>Interleaving: the settling thread publishes an element's settle pin, which releases the
 * freezing thread, and only then runs the race listener registered on that pin, which commits the
 * token. A gate registered on the pin ahead of the race holds the settling thread between those
 * two steps while the freezing thread proceeds. The freeze must not read the token until the race
 * has completed. Cancelling the race closes its tally before a success that is still in the
 * same window can join the accepted prefix.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchRaceFreezeOrderTest {

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void cleanUp() {
        timer.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiryBeforeBindingClosesTheRaceWithoutAcceptingAnyCandidate(boolean deliveredBeforeBind) {
        ManualClock clock = new ManualClock();
        CancellationToken token = new CancellationToken(null, 1L, clock.ticker(), clock.scheduler());
        SettableFuture<String> candidate = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, Collections.singletonList(candidate));
        clock.advanceWithoutFiring(java.time.Duration.ofNanos(1));
        if (deliveredBeforeBind) {
            // No bound race existed when the broadcast finished. Binding must still close it.
            token.timeoutCancel();
        }

        QuorumRace race = PreparedStates.raceOver(token, batch, 1, clock.scheduler());

        assertThat(token.state()).isEqualTo(CancellationToken.State.TIMEOUT);
        assertThat(candidate.isCancelled()).isTrue();
        assertThat(race.isCancelled()).isTrue();
        assertThat(race.winnerIndices()).isEmpty();
        assertThat(race.decidingMiss()).isEqualTo(-1);
        assertThat(clock.pendingHandles()).isZero();
    }

    @Test
    void directRaceCancellationReportsRefusalsAfterCancellingAllCandidates() throws Exception {
        var token = CancellationToken.create();
        var first = new AssertionError("first candidate");
        var second = new AssertionError("second candidate");
        try (var workers = new PreparedStates.RefusingWorkers(first, second);
                var log = new FailureLog(CancellationToken.class)) {
            var batch = PreparedStates.batchOver(token, workers.tasks);
            var race = PreparedStates.raceOver(token, batch, 1, timer);
            workers.start();

            var thrown = assertThrows(AssertionError.class, () -> race.cancel(true));

            assertThat(thrown).isSameAs(first);
            assertThat(thrown.getSuppressed()).isEmpty();
            assertThat(workers.tasks).allMatch(task -> task.isCancelled());
            assertThat(log.messages()).containsExactly(CancellationFailureProbe.additional(second));
            assertThat(race.isCancelled()).isTrue();
            assertThat(race.cancel(true)).isFalse();
        }
    }

    @Test
    void raceCancellationInterruptsCandidatesBeforeItsFirstListener() {
        var token = CancellationToken.create();
        var first = new SettlementPromise();
        var second = new SettlementPromise();
        var batch = PreparedStates.batchOver(token, List.of(first, second));
        var interrupted = new AtomicReference<List<Boolean>>();
        var race = PreparedStates.raceOver(
                token,
                batch,
                1,
                timer,
                () -> interrupted.set(List.of(first.wasInterrupted(), second.wasInterrupted())));

        token.cancel();

        assertThat(race.isCancelled()).isTrue();
        assertThat(interrupted).hasValue(List.of(true, true));
        assertThat(race.winnerIndices()).isEmpty();
    }

    @Test
    void theFreezeWaitsForTheRaceToCommitTheToken() throws Exception {
        CancellationToken token = CancellationToken.create();
        SettableFuture<String> element = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, Collections.singletonList(element));
        CountDownLatch gateEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ((Task<String>) batch.results().get(0))
                .terminationFuture()
                .addListener(
                        () -> {
                            gateEntered.countDown();
                            SettleSignallingExecutor.await(release);
                        },
                        Runnable::run);
        QuorumRace race = PreparedStates.raceOver(token, batch, 1, timer);

        Thread settler = new Thread(() -> element.set("reply"), "settler");
        settler.start();
        SettleSignallingExecutor.await(gateEntered);
        AtomicReference<@Nullable BatchRaceResult<String>> frozen = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> freezeFailure = new AtomicReference<>();
        Thread freezer = new Thread(
                () -> {
                    try {
                        frozen.set(batch.finishRace(race));
                    } catch (Throwable failure) {
                        freezeFailure.set(failure);
                    }
                },
                "freezer");
        freezer.start();
        awaitParkedOrFinished(freezer);
        release.countDown();
        settler.join(TimeUnit.SECONDS.toMillis(10));
        freezer.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(freezeFailure.get()).isNull();
        BatchRaceResult<String> result = frozen.get();
        assertThat(result).isNotNull();
        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.winnerIndices()).containsExactly(0);
    }

    /**
     * A success whose race listener runs after an explicit cancellation of the batch must not join
     * the frozen prefix: cancelling the race closes its tally first.
     */
    @Test
    void cancellingTheRaceFreezesTheAcceptedPrefix() throws Exception {
        CancellationToken token = CancellationToken.create();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, java.util.Arrays.asList(first, second));
        CountDownLatch gateEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ((Task<String>) batch.results().get(0))
                .terminationFuture()
                .addListener(
                        () -> {
                            gateEntered.countDown();
                            SettleSignallingExecutor.await(release);
                        },
                        Runnable::run);
        QuorumRace race = PreparedStates.raceOver(token, batch, 2, timer);

        Thread settler = new Thread(() -> first.set("reply"), "settler");
        settler.start();
        SettleSignallingExecutor.await(gateEntered);
        token.cancel();
        release.countDown();
        settler.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(race.isCancelled()).isTrue();
        assertThat(race.winnerIndices()).isEmpty();
        assertThat(race.decidingMiss()).isEqualTo(-1);
    }

    @Test
    void cancellationInvalidatesASuccessThatAlreadyReadRunning() throws Exception {
        CancellationToken token = spy(CancellationToken.create());
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, List.of(first, second));
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean accepting = new AtomicBoolean();
        ((Task<String>) batch.results().get(0))
                .terminationFuture()
                .addListener(() -> accepting.set(true), Runnable::run);
        QuorumRace race = PreparedStates.raceOver(token, batch, 2, timer);
        doAnswer(invocation -> {
                    Object state = invocation.callRealMethod();
                    if (accepting.compareAndSet(true, false)) {
                        read.countDown();
                        SettleSignallingExecutor.await(release);
                    }
                    return state;
                })
                .when(token)
                .state();
        Thread settler = new Thread(() -> first.set("reply"), "settler");
        settler.start();
        try {
            SettleSignallingExecutor.await(read);
            token.cancel();
        } finally {
            release.countDown();
            settler.join(TimeUnit.SECONDS.toMillis(10));
        }
        assertThat(settler.isAlive()).isFalse();
        assertThat(race.isCancelled()).isTrue();
        assertThat(race.winnerIndices()).isEmpty();
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("reply");
    }

    /**
     * A success can take the last slot and then lose the token transition to caller cancellation.
     * The candidate retains its position and must still drain losers after notification.
     * Once the race completes, cancelling it through the bridge has no effect.
     */
    @Test
    void aDecisionAfterAnUnfinishedCancellationStillCancelsTheLosers() throws Exception {
        CancellationToken token = spy(CancellationToken.create());
        SettableFuture<String> winner = SettableFuture.create();
        SettableFuture<String> loser = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, java.util.Arrays.asList(winner, loser));
        QuorumRace race = PreparedStates.raceOver(token, batch, 1, timer);
        CountDownLatch cancellationCommitted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread canceller = new Thread(token::cancel, "canceller");
        // A bound race now receives cancellation before the Guava bridge. On this childless
        // token the first state read after notification selects which handles to cancel.
        var notified = new AtomicBoolean();
        token.addStateListener(ignored -> notified.set(true));
        doAnswer(invocation -> {
                    Object state = invocation.callRealMethod();
                    if (Thread.currentThread() == canceller && notified.compareAndSet(true, false)) {
                        cancellationCommitted.countDown();
                        SettleSignallingExecutor.await(release);
                    }
                    return state;
                })
                .when(token)
                .state();
        // Enter the gap after the tally accepted the winner but before the token commit.
        var beforeCommit = new AtomicReference<List<Boolean>>();
        Field field = QuorumRace.class.getDeclaredField("decisionCommit");
        field.setAccessible(true);
        var delegate = (QuorumRace.Commit) Verify.verifyNotNull(field.get(race));
        field.set(race, (QuorumRace.Commit) won -> {
            canceller.start();
            SettleSignallingExecutor.await(cancellationCommitted);
            beforeCommit.set(List.of(race.isDone(), loser.isDone()));
            delegate.commit(won);
        });
        boolean loserCancelledBeforeRelease;
        try {
            winner.set("reply");
            loserCancelledBeforeRelease = loser.isCancelled();
        } finally {
            release.countDown();
            canceller.join(TimeUnit.SECONDS.toMillis(10));
        }

        // Assert on the test thread. A future listener can catch an assertion thrown during settlement.
        assertThat(beforeCommit).hasValue(List.of(false, false));
        assertThat(canceller.isAlive()).isFalse();
        assertThat(race.isDone()).isTrue();
        assertThat(race.winnerIndices()).containsExactly(0);
        assertThat(loserCancelledBeforeRelease).isTrue();
        assertThat(token.state()).isEqualTo(CancellationToken.State.CANCELLED);
    }

    /**
     * A deadline that fires after the race committed, but before the race completed, must not
     * interrupt the losers ahead of the child tokens: only the winning transition cancels.
     */
    @Test
    void aLateDeadlineDoesNotCancelLosersBeforeChildTokensLearnOfTheWin() {
        ManualClock clock = new ManualClock();
        CancellationToken token = new CancellationToken(
                null, clock.read() + TimeUnit.SECONDS.toNanos(1), clock.ticker(), clock.scheduler());
        CancellationToken child = new CancellationToken(token);
        SettableFuture<String> winner = SettableFuture.create();
        SettableFuture<String> loser = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, java.util.Arrays.asList(winner, loser));
        QuorumRace race = PreparedStates.raceOver(token, batch, 1, clock.scheduler());
        AtomicReference<CancellationToken.@Nullable State> childAtLoserCancel = new AtomicReference<>();
        loser.addListener(() -> childAtLoserCancel.set(child.state()), Runnable::run);
        AtomicReference<Boolean> pendingAfterAlarm = new AtomicReference<>();
        token.addStateListener(state -> {
            if (state == CancellationToken.State.QUORUM_REACHED) {
                clock.advance(java.time.Duration.ofSeconds(2));
                pendingAfterAlarm.set(!loser.isDone());
            }
        });

        winner.set("reply");

        assertThat(race.isDone()).isTrue();
        assertThat(loser.isCancelled()).isTrue();
        assertThat(pendingAfterAlarm).hasValue(true);
        assertThat(childAtLoserCancel.get()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(token.state()).isEqualTo(CancellationToken.State.QUORUM_REACHED);
    }

    /** A losing deadline cannot preempt the deciding thread even inside a race completion listener. */
    @Test
    void aDeadlineInTheCompletionPublicationGapDoesNotCancelLosers() {
        ManualClock clock = new ManualClock();
        CancellationToken token = new CancellationToken(
                null, clock.read() + TimeUnit.SECONDS.toNanos(1), clock.ticker(), clock.scheduler());
        CancellationToken child = new CancellationToken(token);
        SettableFuture<String> winner = SettableFuture.create();
        SettableFuture<String> loser = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, java.util.Arrays.asList(winner, loser));
        AtomicReference<CancellationToken.@Nullable State> childAtLoserCancel = new AtomicReference<>();
        loser.addListener(() -> childAtLoserCancel.set(child.state()), Runnable::run);
        AtomicReference<Boolean> pendingAfterAlarm = new AtomicReference<>();
        QuorumRace race = PreparedStates.raceOver(token, batch, 1, clock.scheduler(), () -> {
            clock.advance(java.time.Duration.ofSeconds(2));
            pendingAfterAlarm.set(!loser.isDone());
        });

        winner.set("reply");

        assertThat(race.isDone()).isTrue();
        assertThat(loser.isCancelled()).isTrue();
        assertThat(pendingAfterAlarm).hasValue(true);
        assertThat(childAtLoserCancel.get()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(token.state()).isEqualTo(CancellationToken.State.QUORUM_REACHED);
    }

    /**
     * With a zero close grace the freeze must still wait for every candidate to settle: the race
     * completes before the deciding thread cancels its losers, so a freeze that only waited for the
     * race would read a loser that has not settled.
     */
    @Test
    void aZeroGraceFreezeWaitsForLosersTheRaceHasNotCancelledYet() throws Exception {
        CancellationToken token = CancellationToken.create();
        SettableFuture<String> winner = SettableFuture.create();
        SettableFuture<String> loser = SettableFuture.create();
        TaskBatch<String> batch =
                PreparedStates.batchOver(token, java.util.Arrays.asList(winner, loser), java.time.Duration.ZERO);
        AtomicReference<@Nullable BatchRaceResult<String>> frozen = new AtomicReference<>();
        AtomicReference<@Nullable Throwable> freezeFailure = new AtomicReference<>();
        AtomicReference<@Nullable QuorumRace> raceRef = new AtomicReference<>();
        Thread freezer = new Thread(
                () -> {
                    try {
                        frozen.set(batch.finishRace(Verify.verifyNotNull(raceRef.get())));
                    } catch (Throwable failure) {
                        freezeFailure.set(failure);
                    }
                },
                "freezer");
        AtomicReference<Thread.@Nullable State> freezerAtGate = new AtomicReference<>();
        AtomicReference<@Nullable Boolean> loserSettledAtGate = new AtomicReference<>();
        QuorumRace race = PreparedStates.raceOver(token, batch, 1, timer, () -> {
            freezer.start();
            try {
                freezerAtGate.set(awaitParkedOrFinished(freezer));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            loserSettledAtGate.set(loser.isDone());
        });
        raceRef.set(race);

        try {
            winner.set("reply");
        } finally {
            loser.cancel(false);
            freezer.join(TimeUnit.SECONDS.toMillis(10));
        }

        assertThat(freezerAtGate.get()).isEqualTo(Thread.State.WAITING);
        assertThat(loserSettledAtGate.get()).isFalse();
        assertThat(freezeFailure.get()).isNull();
        BatchRaceResult<String> result = Verify.verifyNotNull(frozen.get());
        TerminationAssertions.assertScopeSucceeded(result.termination());
        TerminationAssertions.assertCancelled(
                result.results().get(1).termination(), CancellationReason.Kind.QUORUM_REACHED);
    }

    @Test
    void anOpenRaceDescribesItsTally() {
        CancellationToken token = CancellationToken.create();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, java.util.Arrays.asList(first, second));
        QuorumRace race = PreparedStates.raceOver(token, batch, 2, timer);

        first.set("reply");

        assertThat(race.isDone()).isFalse();
        assertThat(race.toString()).contains("quorum=2, winners=[0], undecided=1");
        second.set("reply");
        assertThat(race.isDone()).isTrue();
        assertThat(race.winnerIndices()).containsExactly(0, 1);
    }

    /** Check the deciding miss before a blocking freeze can hide a missing transition. */
    @Test
    void theFirstUnreachableMissClosesTheRaceBeforeFreezing() {
        CancellationToken token = CancellationToken.create();
        SettableFuture<String> deciding = SettableFuture.create();
        SettableFuture<String> tolerated = SettableFuture.create();
        SettableFuture<String> pending = SettableFuture.create();
        SettableFuture<String> winner = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, List.of(deciding, tolerated, pending, winner));
        QuorumRace race = PreparedStates.raceOver(token, batch, 3, timer);

        winner.set("first");
        tolerated.setException(new IllegalStateException("still reachable"));
        assertThat(race.isDone()).isFalse();
        assertThat(race.winnerIndices()).containsExactly(3);
        assertThat(pending.isDone()).isFalse();

        deciding.setException(new IllegalStateException("unreachable"));
        assertThat(race.isDone()).isTrue();
        assertThat(race.decidingMiss()).isZero();
        assertThat(token.state()).isEqualTo(CancellationToken.State.FAIL_FAST);
        assertThat(pending).isCancelled();
        assertThat(batch.finishRace(race).winnerIndices()).containsExactly(3);
    }

    /** Returns once the thread has finished or parked; the pin it first waits on is already set. */
    private static Thread.State awaitParkedOrFinished(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            Thread.State state = thread.getState();
            if (state == Thread.State.TERMINATED || state == Thread.State.WAITING) {
                return state;
            }
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("thread neither parked nor finished: " + state);
            }
            Thread.sleep(1);
        }
    }
}

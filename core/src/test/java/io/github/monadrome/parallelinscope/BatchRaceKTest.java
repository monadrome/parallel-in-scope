package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.Verify;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link MappedBatch#raceK}: the first {@code k} successful positions win, and the decision cancels the
 * rest without making the race itself a cancelled scope.
 *
 * <p>Invariants and the interleavings each test pins:
 *
 * <ul>
 *   <li>The {@code k}th accepted success commits {@code SUCCESS}; unfinished candidates, running or
 *       not yet handed off, read {@code QUORUM_REACHED}, a running one is interrupted, and a nested
 *       scope inside it reads {@code CANCELLED_BY_PARENT_SCOPE}. The win cancels neither the caller's
 *       {@code cancelOn} source, the enclosing scope, an unrelated scope, nor the executor.
 *   <li>Misses are tolerated while {@code k} successes stay reachable; the miss that makes them
 *       unreachable decides the race with its own cause, without waiting for blocked candidates,
 *       and no further element is claimed. A checked deciding failure surfaces from
 *       {@code winnerValuesOrThrow} wrapped in {@code CompletionException}.
 *   <li>Concurrent successes contending for the last slot yield exactly {@code k} distinct winners.
 *   <li>A parallelism below {@code k} still reaches the win without exceeding its window.
 *   <li>A deadline, a {@code cancelOn} source, or a pre-cancelled source decides the race as
 *       {@code CANCELLED} with its own attribution; a pre-cancelled source runs no candidate. A race
 *       nested in a scope that its caller cancels reads {@code CANCELLED_BY_PARENT_SCOPE}.
 *   <li>An interrupt-ignoring loser can outlive a zero-grace return; the frozen result reports it.
 *   <li>Invalid arguments and a closed runtime are rejected before any candidate runs.
 * </ul>
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("NullAway.Init")
class BatchRaceKTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(5);

    private ExecutorService pool;
    private ExecutorService innerPool;
    private ExecutorService unrelatedPool;
    private ExecutorService callerPool;
    private ParRuntime runtime;

    @AfterEach
    void cleanUp() {
        if (runtime != null) {
            runtime.close();
        }
        for (ExecutorService executor : Arrays.asList(pool, innerPool, unrelatedPool, callerPool)) {
            if (executor != null) {
                executor.shutdownNow();
            }
        }
    }

    private Par par(int threads) {
        pool = Executors.newFixedThreadPool(threads);
        runtime = ParRuntime.builder().register(ParId.of("pool"), pool).build();
        return runtime.par(ParId.of("pool"));
    }

    @Test
    void winnersFollowAcceptanceOrderWhileResultsKeepInputOrder() throws Exception {
        SettleSignallingExecutor ordered = new SettleSignallingExecutor(Executors.newFixedThreadPool(2), 2);
        pool = ordered;
        ParId id = ParId.of("pool");
        runtime = ParRuntime.builder().register(id, ordered).build();

        BatchRaceResult<String> race = runtime.par(id)
                .batch("reverse-acceptance", TIMEOUT)
                .parallelism(2)
                .map(Arrays.asList("a", "b"), value -> {
                    if ("b".equals(value)) {
                        ordered.markCurrentRun();
                    } else {
                        // Wait for B's settlement listeners, not just the return of B's mapper.
                        SettleSignallingExecutor.await(ordered.markedRunReturned());
                    }
                    return value;
                })
                .raceK(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactly(1, 0);
        assertThat(race.winnerValuesOrThrow()).containsExactly("b", "a");
        assertThat(race.results()).hasSize(2);
        assertThat(race.results().get(0).valueOrThrow()).isEqualTo("a");
        assertThat(race.results().get(1).valueOrThrow()).isEqualTo("b");
    }

    /** Two of three replicas answer; the third is interrupted and the race succeeds. */
    @Test
    void theKthSuccessWinsAndInterruptsTheRunningLoser() {
        Par replicas = par(3);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch slowInterrupted = new CountDownLatch(1);

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .map(Arrays.asList("a", "b", "slow"), replica -> {
                    if (replica.equals("slow")) {
                        slowStarted.countDown();
                        blockUntilInterrupted(slowInterrupted);
                        return "late";
                    }
                    SettleSignallingExecutor.await(slowStarted);
                    return "reply-" + replica;
                })
                .raceK(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(0, 1);
        assertThat(race.winnerValuesOrThrow()).containsExactlyInAnyOrder("reply-a", "reply-b");
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.QUORUM_REACHED);
        assertThat(slowInterrupted.getCount()).isZero();
        assertThat(race.executionExitConfirmed()).isTrue();
        assertThat(race.completions()).hasSize(3).doesNotContainNull();
    }

    /**
     * A failure does not defeat the race while two successes remain reachable. The successes wait
     * until the failing candidate's run has returned, so the miss settles before the quorum and
     * cannot be cancelled with {@code QUORUM_REACHED} instead.
     */
    @Test
    void aMissIsToleratedWhileKSuccessesRemainReachable() {
        pool = Executors.newFixedThreadPool(3);
        SettleSignallingExecutor settling = new SettleSignallingExecutor(pool, 3);
        runtime = ParRuntime.builder().register(ParId.of("pool"), settling).build();
        Par replicas = runtime.par(ParId.of("pool"));
        IllegalStateException unavailable = new IllegalStateException("replica down");

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .map(Arrays.asList("down", "b", "c"), replica -> {
                    if (replica.equals("down")) {
                        settling.markCurrentRun();
                        throw unavailable;
                    }
                    SettleSignallingExecutor.await(settling.markedRunReturned());
                    return "reply-" + replica;
                })
                .raceK(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(1, 2);
        assertThat(race.results().get(0).throwable()).isSameAs(unavailable);
    }

    /**
     * A miss after an accepted success is tolerated while that success and the remaining candidate
     * can still reach {@code k}: reachability counts accepted winners, not only undecided ones. Two
     * nested settle signals order the runs as success {@code b}, then the miss, then success
     * {@code c}.
     */
    @Test
    void aMissAfterAnAcceptedSuccessIsToleratedWhileKRemainsReachable() {
        pool = Executors.newFixedThreadPool(3);
        SettleSignallingExecutor afterMiss = new SettleSignallingExecutor(pool, 3);
        SettleSignallingExecutor afterFirstSuccess = new SettleSignallingExecutor(afterMiss, 3);
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), afterFirstSuccess)
                .build();
        Par replicas = runtime.par(ParId.of("pool"));
        IllegalStateException unavailable = new IllegalStateException("replica down");

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .map(Arrays.asList("b", "down", "c"), replica -> {
                    if (replica.equals("b")) {
                        afterFirstSuccess.markCurrentRun();
                        return "reply-b";
                    }
                    if (replica.equals("down")) {
                        SettleSignallingExecutor.await(afterFirstSuccess.markedRunReturned());
                        afterMiss.markCurrentRun();
                        throw unavailable;
                    }
                    SettleSignallingExecutor.await(afterMiss.markedRunReturned());
                    return "reply-c";
                })
                .raceK(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactly(0, 2);
        assertThat(race.results().get(1).throwable()).isSameAs(unavailable);
    }

    /** With parallelism one, the second failure of four decides k = 3 and claims nothing more. */
    @Test
    void theMissThatMakesKUnreachableDecidesWithItsOwnCause() {
        Par replicas = par(1);
        IllegalStateException first = new IllegalStateException("first down");
        IllegalStateException second = new IllegalStateException("second down");
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .parallelism(1)
                .map(Arrays.asList("x", "y", "c", "d"), replica -> {
                    entered.incrementAndGet();
                    if (replica.equals("x")) {
                        throw first;
                    }
                    if (replica.equals("y")) {
                        throw second;
                    }
                    return "reply-" + replica;
                })
                .raceK(3);

        TerminationAssertions.assertScopeFailed(race.termination(), FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(race.termination().failure()).isSameAs(second);
        assertThatThrownBy(race::winnerValuesOrThrow).isSameAs(second);
        assertThat(race.winnerIndices()).isEmpty();
        assertThat(entered).hasValue(2);
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        TerminationAssertions.assertCancelled(
                race.results().get(3).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    /** A deciding miss at input position 0 still decides a lost race, not a won one. */
    @Test
    void aDecidingMissAtTheFirstPositionLosesTheRace() {
        Par replicas = par(1);
        IllegalStateException down = new IllegalStateException("only replica down");

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .<String, String>map(Collections.singletonList("only"), replica -> {
                    throw down;
                })
                .raceK(1);

        TerminationAssertions.assertScopeFailed(race.termination(), FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(race.termination().failure()).isSameAs(down);
        assertThat(race.winnerIndices()).isEmpty();
    }

    /** A checked deciding failure is the race's failure and is thrown wrapped in CompletionException. */
    @Test
    void aCheckedDecidingFailureIsWrappedInCompletionException() {
        Par replicas = par(1);
        Exception checked = new Exception("checked deciding miss");

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .map(
                        Collections.singletonList("only"),
                        replica -> BatchRaceKTest.<String, RuntimeException>sneakyThrow(checked))
                .raceK(1);

        TerminationAssertions.assertScopeFailed(race.termination());
        assertThat(race.termination().failure()).isSameAs(checked);
        assertThatThrownBy(race::winnerValuesOrThrow)
                .isInstanceOf(CompletionException.class)
                .cause()
                .isSameAs(checked);
    }

    /** Impossibility is decided without waiting for the blocked candidates, which are interrupted. */
    @Test
    void impossibilityInterruptsBlockedCandidates() {
        Par replicas = par(4);
        CountDownLatch blockedStarted = new CountDownLatch(2);
        CountDownLatch interrupted = new CountDownLatch(2);
        IllegalStateException down = new IllegalStateException("down");

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .map(Arrays.asList("x", "y", "c", "d"), replica -> {
                    if (replica.equals("x") || replica.equals("y")) {
                        SettleSignallingExecutor.await(blockedStarted);
                        throw down;
                    }
                    blockedStarted.countDown();
                    blockUntilInterrupted(interrupted);
                    return "late";
                })
                .raceK(3);

        TerminationAssertions.assertScopeFailed(race.termination(), FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(race.termination().failure()).isSameAs(down);
        assertThat(interrupted.getCount()).isZero();
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
    }

    /** Two candidates released together never both take the single slot. */
    @Test
    void concurrentSuccessesYieldExactlyKDistinctWinners() throws Exception {
        Par replicas = par(3);
        for (int round = 0; round < 50; round++) {
            CyclicBarrier together = new CyclicBarrier(3);

            BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                    .map(Arrays.asList(0, 1, 2), index -> {
                        await(together);
                        return "reply-" + index;
                    })
                    .raceK(2);

            TerminationAssertions.assertScopeSucceeded(race.termination());
            assertThat(race.winnerIndices()).hasSize(2).doesNotHaveDuplicates();
            List<String> expected = new ArrayList<>();
            for (int winner : race.winnerIndices()) {
                expected.add("reply-" + winner);
            }
            assertThat(race.winnerValuesOrThrow()).containsExactlyElementsOf(expected);
            for (int winner : race.winnerIndices()) {
                TerminationAssertions.assertSuccess(race.results().get(winner).termination());
            }
        }
    }

    /** With parallelism two, a k = 3 race still wins and never has more than two candidates out. */
    @Test
    void parallelismBelowKStillWinsWithoutWideningTheWindow() throws Exception {
        /* This test checks the window invariant through raceK on whatever schedule occurs; it does
         * not force the schedule on which a widened initial window would show. The deterministic
         * check of the initial window size is SlidingWindowSubmitterTest#honorsBatchParallelism.
         * A candidate's window slot is released only after its body has returned, so at every
         * handoff the outstanding count (handoffs, including this one, minus returned bodies) is
         * at most the parallelism on every schedule. */
        pool = Executors.newFixedThreadPool(4);
        SettleSignallingExecutor counting = new SettleSignallingExecutor(pool, 3);
        AtomicInteger handoffs = new AtomicInteger();
        AtomicInteger returnedBodies = new AtomicInteger();
        AtomicInteger maximumOutstanding = new AtomicInteger();
        counting.beforeEachHandoff(() ->
                maximumOutstanding.accumulateAndGet(handoffs.incrementAndGet() - returnedBodies.get(), Math::max));
        runtime = ParRuntime.builder().register(ParId.of("pool"), counting).build();
        Par replicas = runtime.par(ParId.of("pool"));
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximumActive = new AtomicInteger();
        CyclicBarrier firstWindow = new CyclicBarrier(2);

        BatchRaceResult<Integer> race = replicas.batch("read", TIMEOUT)
                .parallelism(2)
                .map(Arrays.asList(1, 2, 3), value -> {
                    int nowActive = active.incrementAndGet();
                    maximumActive.accumulateAndGet(nowActive, Math::max);
                    try {
                        if (value != 3) {
                            await(firstWindow);
                        }
                        return value;
                    } finally {
                        active.decrementAndGet();
                        returnedBodies.incrementAndGet();
                    }
                })
                .raceK(3);

        assertThat(handoffs).hasValue(3);
        assertThat(maximumOutstanding).hasValue(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).hasSize(3).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(maximumActive).hasValue(2);
        List<Integer> expected = new ArrayList<>();
        for (int winner : race.winnerIndices()) {
            TerminationAssertions.assertSuccess(race.results().get(winner).termination());
            expected.add(winner + 1);
        }
        List<Integer> winnerValues = race.winnerValuesOrThrow();
        assertThat(winnerValues).containsExactlyElementsOf(expected);
        for (int position = 0; position < race.winnerIndices().size(); position++) {
            assertThat(race.results().get(race.winnerIndices().get(position)).valueOrThrow())
                    .isEqualTo(winnerValues.get(position));
        }
    }

    /** k = n requires every candidate; successful nulls count as successes. */
    @Test
    void kEqualToTheInputSizeCountsSuccessfulNulls() {
        Par replicas = par(2);

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .<String, String>map(Arrays.asList("a", "b"), replica -> null)
                .raceK(2);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(0, 1);
        assertThat(race.winnerValuesOrThrow()).containsExactly(null, null);
    }

    /** Elements not yet handed off when the race is won never enter the mapper. */
    @Test
    void unclaimedCandidatesNeverRunAfterAWin() {
        Par replicas = par(1);
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .parallelism(1)
                .map(Arrays.asList("a", "b", "c"), replica -> {
                    entered.incrementAndGet();
                    return replica;
                })
                .raceK(1);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactly(0);
        assertThat(entered).hasValue(1);
        TerminationAssertions.assertCancelled(
                race.results().get(1).termination(), CancellationReason.Kind.QUORUM_REACHED);
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.QUORUM_REACHED);
    }

    /** A nested scope inside a loser sees its parent's cancellation, not a win of its own. */
    @Test
    void aNestedScopeInALoserSeesParentCancellation() {
        Par replicas = par(2);
        innerPool = Executors.newFixedThreadPool(1);
        runtime.close();
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), pool)
                .register(ParId.of("inner"), innerPool)
                .build();
        Par outer = runtime.par(ParId.of("pool"));
        Par inner = runtime.par(ParId.of("inner"));
        CountDownLatch innerStarted = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<String>> nested = new AtomicReference<>();

        BatchRaceResult<String> race = outer.batch("read", TIMEOUT)
                .map(Arrays.asList("fast", "nesting"), replica -> {
                    if (replica.equals("fast")) {
                        SettleSignallingExecutor.await(innerStarted);
                        return "fast";
                    }
                    nested.set(inner.batchInheriting("nested")
                            .map(Collections.singletonList("deep"), item -> {
                                innerStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return item;
                            })
                            .runAll());
                    return "nesting";
                })
                .raceK(1);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactly(0);
        TaskBatchResult<String> nestedResult = Verify.verifyNotNull(nested.get());
        TerminationAssertions.assertCancelled(
                nestedResult.results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        TerminationAssertions.assertScopeCancelled(
                nestedResult.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    /**
     * A win cancels only the race's own candidates: the caller's {@code cancelOn} source, the
     * enclosing scope, an unrelated scope, and the race's executor are untouched.
     */
    @Test
    void aWinCancelsNeitherTheSourceNorTheEnclosingOrUnrelatedScopes() throws Exception {
        pool = Executors.newFixedThreadPool(2);
        innerPool = Executors.newSingleThreadExecutor();
        unrelatedPool = Executors.newSingleThreadExecutor();
        callerPool = Executors.newSingleThreadExecutor();
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), pool)
                .register(ParId.of("outer"), innerPool)
                .register(ParId.of("unrelated"), unrelatedPool)
                .build();
        Par replicas = runtime.par(ParId.of("pool"));
        Par outer = runtime.par(ParId.of("outer"));
        Par unrelated = runtime.par(ParId.of("unrelated"));
        SettableFuture<Void> callerOwnedSignal = SettableFuture.create();
        CountDownLatch unrelatedStarted = new CountDownLatch(1);
        CountDownLatch unrelatedInterrupted = new CountDownLatch(1);
        CountDownLatch releaseUnrelated = new CountDownLatch(1);
        CountDownLatch loserStarted = new CountDownLatch(1);
        try {
            Future<TaskBatchResult<String>> unrelatedCall = callerPool.submit(() -> unrelated
                    .batch("unrelated", TIMEOUT)
                    .closeGrace(CLOSE_GRACE)
                    .map(Collections.singletonList("unrelated"), item -> {
                        unrelatedStarted.countDown();
                        try {
                            if (!releaseUnrelated.await(20, TimeUnit.SECONDS)) {
                                throw new AssertionError("unrelated scope was not released");
                            }
                            return item;
                        } catch (InterruptedException unexpected) {
                            unrelatedInterrupted.countDown();
                            Thread.currentThread().interrupt();
                            throw new AssertionError("won race interrupted unrelated scope", unexpected);
                        }
                    })
                    .runAll());
            SettleSignallingExecutor.await(unrelatedStarted);

            TaskBatchResult<BatchRaceResult<String>> enclosing = outer.batch("enclosing", TIMEOUT)
                    .closeGrace(CLOSE_GRACE)
                    .map(
                            Collections.singletonList("enclosing"),
                            ignored -> replicas.batchInheriting("read")
                                    .parallelism(2)
                                    .cancelOn(callerOwnedSignal)
                                    .closeGrace(CLOSE_GRACE)
                                    .map(Arrays.asList("fast", "slow"), replica -> {
                                        if (replica.equals("fast")) {
                                            SettleSignallingExecutor.await(loserStarted);
                                            return "winner";
                                        }
                                        loserStarted.countDown();
                                        blockUntilInterrupted(new CountDownLatch(1));
                                        return "late";
                                    })
                                    .raceK(1))
                    .runAll();

            TerminationAssertions.assertScopeSucceeded(enclosing.termination());
            BatchRaceResult<String> race = enclosing.valuesOrThrow().get(0);
            TerminationAssertions.assertScopeSucceeded(race.termination());
            assertThat(callerOwnedSignal.isDone()).isFalse();
            assertThat(callerOwnedSignal.isCancelled()).isFalse();
            assertThat(unrelatedCall.isDone()).isFalse();
            assertThat(unrelatedInterrupted.getCount()).isEqualTo(1);

            TaskBatchResult<String> executorProbe = replicas.batch("probe", TIMEOUT)
                    .map(Collections.singletonList("probe"), Function.identity())
                    .runAll();
            TerminationAssertions.assertScopeSucceeded(executorProbe.termination());
            assertThat(executorProbe.valuesOrThrow()).containsExactly("probe");

            releaseUnrelated.countDown();
            TaskBatchResult<String> unrelatedResult = unrelatedCall.get(10, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeSucceeded(unrelatedResult.termination());
            assertThat(unrelatedResult.valuesOrThrow()).containsExactly("unrelated");
        } finally {
            releaseUnrelated.countDown();
        }
    }

    /** Cancelling a running loser after the win must not hand the unclaimed suffix to the executor. */
    @Test
    void theDecisionClaimsNoFurtherElement() {
        pool = Executors.newFixedThreadPool(2);
        AtomicInteger handoffs = new AtomicInteger();
        ExecutorService rejectingAfterTwo = new java.util.concurrent.AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                if (handoffs.incrementAndGet() > 2) {
                    throw new java.util.concurrent.RejectedExecutionException("handed off after the decision");
                }
                pool.execute(command);
            }

            @Override
            public void shutdown() {}

            @Override
            public List<Runnable> shutdownNow() {
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return false;
            }
        };
        runtime = ParRuntime.builder()
                .register(ParId.of("window"), rejectingAfterTwo)
                .build();
        CountDownLatch runningLoserStarted = new CountDownLatch(1);

        BatchRaceResult<String> race = runtime.par(ParId.of("window"))
                .batch("read", TIMEOUT)
                .parallelism(2)
                .map(Arrays.asList("fast", "running", "c", "d"), replica -> {
                    if (replica.equals("running")) {
                        runningLoserStarted.countDown();
                        blockUntilInterrupted(new CountDownLatch(1));
                        return replica;
                    }
                    SettleSignallingExecutor.await(runningLoserStarted);
                    return replica;
                })
                .raceK(1);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(handoffs).hasValue(2);
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.QUORUM_REACHED);
        TerminationAssertions.assertCancelled(
                race.results().get(3).termination(), CancellationReason.Kind.QUORUM_REACHED);
    }

    /**
     * A nested scope running inline in a loser, on a direct executor, learns of the parent's win
     * before the loser's thread is interrupted, so it reads parent cancellation, not a bare
     * interrupt that lets its element finish successfully.
     */
    @Test
    void anInlineNestedScopeSeesParentCancellationBeforeTheInterrupt() {
        pool = Executors.newFixedThreadPool(2);
        innerPool = MoreExecutors.newDirectExecutorService();
        runtime = ParRuntime.builder()
                .register(ParId.of("pool"), pool)
                .register(ParId.of("direct"), innerPool)
                .build();
        Par outer = runtime.par(ParId.of("pool"));
        Par inline = runtime.par(ParId.of("direct"));
        CountDownLatch nestedStarted = new CountDownLatch(1);
        AtomicReference<TaskBatchResult<String>> nested = new AtomicReference<>();

        BatchRaceResult<String> race = outer.batch("read", TIMEOUT)
                .map(Arrays.asList("fast", "nesting"), replica -> {
                    if (replica.equals("fast")) {
                        SettleSignallingExecutor.await(nestedStarted);
                        return "fast";
                    }
                    nested.set(inline.batchInheriting("nested")
                            .map(Collections.singletonList("deep"), item -> {
                                nestedStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return item;
                            })
                            .runAll());
                    return "nesting";
                })
                .raceK(1);

        TerminationAssertions.assertScopeSucceeded(race.termination());
        TaskBatchResult<String> nestedResult = Verify.verifyNotNull(nested.get());
        TerminationAssertions.assertCancelled(
                nestedResult.results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    /** The deadline stops a race that has one of two replies; the accepted prefix stays visible. */
    @Test
    void aDeadlineBeforeTheKthSuccessCancelsTheRace() {
        Par replicas = par(2);

        BatchRaceResult<String> race = replicas.batch("read", Duration.ofMillis(100))
                .map(Arrays.asList("a", "stuck"), replica -> {
                    if (replica.equals("stuck")) {
                        blockUntilInterrupted(new CountDownLatch(1));
                    }
                    return replica;
                })
                .raceK(2);

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(race.winnerIndices()).containsExactly(0);
        assertThatThrownBy(race::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
        TerminationAssertions.assertCancelled(
                race.results().get(1).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
    }

    @Test
    void aSuccessAfterCheckpointExpiryKeepsItsValueButCannotJoinTheWinnerPrefix() throws Exception {
        callerPool = Executors.newSingleThreadExecutor();
        try (var fixture = new BatchCombineFixture()) {
            var submitted = new CountDownLatch(3);
            fixture.mapper.action = command -> submitted.countDown();
            var run = callerPool.submit(() -> fixture.map
                    .batch("read", TIMEOUT)
                    .parallelism(3)
                    .map(List.of("late", "first", "pending"), replica -> {
                        if (replica.equals("late")) {
                            fixture.clock.advanceWithoutFiring(TIMEOUT);
                            assertThatThrownBy(Checkpoints::checkpoint).isInstanceOf(CancellationException.class);
                        }
                        return replica;
                    })
                    .raceK(3));

            // Complete both runs, including their settlement listeners, before delivering the alarm.
            SettleSignallingExecutor.await(submitted);
            fixture.mapper.commands.get(1).run();
            fixture.mapper.commands.get(0).run();
            var pending = (Future<?>) fixture.mapper.commands.get(2);
            assertThat(pending.isDone()).isFalse();
            fixture.clock.advance(Duration.ZERO);

            var race = run.get(5, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(race.results().get(1).valueOrThrow()).isEqualTo("first");
            assertThat(race.results().get(0).valueOrThrow()).isEqualTo("late");
            TerminationAssertions.assertCancelled(
                    race.results().get(2).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(race.winnerIndices()).containsExactly(1);
            assertThatThrownBy(race::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
        }
    }

    /** A caller's source that completes first cancels the race as the caller's cancellation. */
    @Test
    void aCancelOnSourceBeforeTheKthSuccessCancelsTheRace() {
        Par replicas = par(2);
        SettableFuture<Void> stop = SettableFuture.create();
        CountDownLatch stuckStarted = new CountDownLatch(1);

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .cancelOn(stop)
                .map(Arrays.asList("stopper", "stuck"), replica -> {
                    if (replica.equals("stuck")) {
                        stuckStarted.countDown();
                        blockUntilInterrupted(new CountDownLatch(1));
                        return replica;
                    }
                    SettleSignallingExecutor.await(stuckStarted);
                    stop.set(null);
                    blockUntilInterrupted(new CountDownLatch(1));
                    return replica;
                })
                .raceK(2);

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(race.winnerIndices()).isEmpty();
    }

    /** A source already complete before the race starts runs no candidate. */
    @Test
    void aPreCancelledSourceRunsNoCandidate() {
        Par replicas = par(2);
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                .cancelOn(Futures.immediateVoidFuture())
                .map(Arrays.asList("a", "b"), replica -> {
                    entered.incrementAndGet();
                    return replica;
                })
                .raceK(1);

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(entered).hasValue(0);
    }

    /** A race nested in a scope that its caller cancels reads parent cancellation, not its own. */
    @Test
    void anEnclosingScopeCancellationStopsANestedRace() throws Exception {
        pool = Executors.newSingleThreadExecutor();
        innerPool = Executors.newFixedThreadPool(2);
        callerPool = Executors.newSingleThreadExecutor();
        runtime = ParRuntime.builder()
                .register(ParId.of("outer"), pool)
                .register(ParId.of("inner"), innerPool)
                .build();
        Par outer = runtime.par(ParId.of("outer"));
        Par inner = runtime.par(ParId.of("inner"));
        SettableFuture<Void> parentStop = SettableFuture.create();
        CountDownLatch candidatesStarted = new CountDownLatch(2);
        CountDownLatch nestedReturned = new CountDownLatch(1);
        AtomicReference<BatchRaceResult<String>> nested = new AtomicReference<>();

        Future<TaskBatchResult<String>> outerCall = callerPool.submit(() -> outer.batch("enclosing", TIMEOUT)
                .cancelOn(parentStop)
                .closeGrace(CLOSE_GRACE)
                .map(Collections.singletonList("enclosing"), ignored -> {
                    nested.set(inner.batchInheriting("read")
                            .parallelism(2)
                            .closeGrace(CLOSE_GRACE)
                            .map(Arrays.asList("a", "b"), replica -> {
                                candidatesStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return "late";
                            })
                            .raceK(2));
                    nestedReturned.countDown();
                    return "outer-late";
                })
                .runAll());

        SettleSignallingExecutor.await(candidatesStarted);
        assertThat(parentStop.set(null)).isTrue();
        TaskBatchResult<String> enclosing = outerCall.get(10, TimeUnit.SECONDS);
        SettleSignallingExecutor.await(nestedReturned);

        TerminationAssertions.assertScopeCancelled(
                enclosing.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        BatchRaceResult<String> race = Verify.verifyNotNull(nested.get());
        TerminationAssertions.assertScopeCancelled(
                race.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThatThrownBy(race::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
    }

    /** A rejected handoff is a miss; when every candidate is rejected the race fails as rejected. */
    @Test
    void rejectedCandidatesAreMisses() {
        runtime = ParRuntime.builder()
                .register(ParId.of("rejecting"), new TaskGroupTest.RejectingExecutor())
                .build();

        BatchRaceResult<String> race = runtime.par(ParId.of("rejecting"))
                .batch("read", TIMEOUT)
                .map(Arrays.asList("a", "b"), replica -> replica)
                .raceK(1);

        TerminationAssertions.assertScopeFailed(race.termination(), FailureCause.Kind.SUBMISSION_REJECTED);
        assertThat(race.winnerIndices()).isEmpty();
    }

    /** A loser that ignores interruption can outlive a zero-grace return without changing the result. */
    @Test
    void anInterruptIgnoringLoserIsReportedAsUnexited() {
        Par replicas = par(2);
        CountDownLatch loserStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            BatchRaceResult<String> race = replicas.batch("read", TIMEOUT)
                    .closeGrace(Duration.ZERO)
                    .map(Arrays.asList("fast", "stubborn"), replica -> {
                        if (replica.equals("stubborn")) {
                            loserStarted.countDown();
                            awaitIgnoringInterrupts(release);
                            return "late";
                        }
                        SettleSignallingExecutor.await(loserStarted);
                        return "fast";
                    })
                    .raceK(1);

            TerminationAssertions.assertScopeSucceeded(race.termination());
            assertThat(race.winnerValuesOrThrow()).containsExactly("fast");
            TerminationAssertions.assertCancelled(
                    race.results().get(1).termination(), CancellationReason.Kind.QUORUM_REACHED);
            assertThat(race.executionExitConfirmed()).isFalse();
            assertThat(race.unexitedExecutions()).containsEntry("read", 1);
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isEqualTo(1);
            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isZero();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting quiescence", e);
        } finally {
            release.countDown();
        }
    }

    /** A race nested on its own executor is recorded in the runtime's wait graph, as map is. */
    @Test
    void aNestedRaceOnTheSamePoolIsAnExecutorSelfLoop() {
        Par replicas = par(4);

        List<Integer> values = replicas.batch("outer", TIMEOUT)
                .map(
                        Arrays.asList(1, 2),
                        value -> replicas.batchInheriting("inner")
                                .map(Collections.singletonList(value), item -> item + 1)
                                .raceK(1)
                                .winnerValuesOrThrow()
                                .get(0))
                .runAll()
                .valuesOrThrow();

        assertThat(values).containsExactly(2, 3);
        assertThat(runtime.executorDependencyReport().cyclicComponents()).hasSize(1);
    }

    @Test
    void invalidArgumentsAreRejectedBeforeAnyCandidateRuns() {
        Par replicas = par(1);
        AtomicInteger entered = new AtomicInteger();
        List<String> two = Arrays.asList("a", "b");
        BatchOptions options = BatchOptions.timeout("read", TIMEOUT);
        java.util.function.Function<String, String> counting = replica -> {
            entered.incrementAndGet();
            return replica;
        };

        assertThatThrownBy(() -> replicas.batch(options).map(two, counting).raceK(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.batch(options).map(two, counting).raceK(3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.batch(options)
                        .map(Collections.emptyList(), counting)
                        .raceK(1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.batch(options).map(null, counting).raceK(1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.batch(options.joinPolicy(JoinPolicy.AWAIT_ALL))
                        .map(two, counting)
                        .raceK(1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.batch(options)
                        .map(Arrays.asList("a", null), counting)
                        .raceK(1))
                .isInstanceOf(NullPointerException.class);
        assertThat(entered).hasValue(0);
    }

    @Test
    void aClosedRuntimeRejectsARaceWithoutReadingTheDeclaredInputs() {
        Par replicas = par(1);
        List<String> input = new java.util.AbstractList<>() {
            @Override
            public int size() {
                throw new AssertionError("read before admission");
            }

            @Override
            public String get(int index) {
                throw new AssertionError("read before admission");
            }
        };
        MappedBatch<String> mapped = replicas.batch("read", TIMEOUT).map(input, value -> value);
        runtime.close();

        assertThatThrownBy(() -> mapped.raceK(1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(mapped::runAll).isInstanceOf(IllegalStateException.class);
    }

    /** A race on a closed runtime is rejected before any candidate runs. */
    @Test
    void aClosedRuntimeRejectsTheRaceBeforeAnyCandidateRuns() {
        Par replicas = par(1);
        AtomicInteger entered = new AtomicInteger();
        runtime.close();

        assertThatThrownBy(() -> replicas.batch("read", TIMEOUT)
                        .map(Collections.singletonList("a"), replica -> {
                            entered.incrementAndGet();
                            return replica;
                        })
                        .raceK(1))
                .isInstanceOf(IllegalStateException.class);
        assertThat(entered).hasValue(0);
    }

    /** The reason a win gives its losers carries the quorum-reached kind and the race's name. */
    @Test
    void quorumReachedCarriesItsKindAndSource() {
        CancellationReason reason = CancellationReason.quorumReached("read");

        assertThat(reason.kind()).isEqualTo(CancellationReason.Kind.QUORUM_REACHED);
        assertThat(reason.source()).isEqualTo("read");
    }

    private static void blockUntilInterrupted(CountDownLatch interrupted) {
        try {
            new CountDownLatch(1).await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted.countDown();
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        if (!Uninterruptibles.awaitUninterruptibly(latch, 30, TimeUnit.SECONDS)) {
            throw new AssertionError("release latch was not counted down");
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("barrier was not reached", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T, E extends Throwable> T sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable;
    }
}

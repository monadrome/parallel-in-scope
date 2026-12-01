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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link Par#raceK}: the first {@code k} successful positions win, and the decision cancels the
 * rest without making the race itself a cancelled scope.
 *
 * <p>Invariants and the interleavings each test pins:
 *
 * <ul>
 *   <li>The {@code k}th accepted success commits {@code SUCCESS}; unfinished candidates, running or
 *       not yet handed off, read {@code QUORUM_REACHED}, a running one is interrupted, and a nested
 *       scope inside it reads {@code CANCELLED_BY_PARENT_SCOPE}.
 *   <li>Misses are tolerated while {@code k} successes stay reachable; the miss that makes them
 *       unreachable decides the race with its own cause, without waiting for blocked candidates,
 *       and no further element is claimed.
 *   <li>Concurrent successes contending for the last slot yield exactly {@code k} distinct winners.
 *   <li>A deadline, a {@code cancelOn} source, or a pre-cancelled source decides the race as
 *       {@code CANCELLED} with its own attribution; a pre-cancelled source runs no candidate.
 *   <li>An interrupt-ignoring loser can outlive a zero-grace return; the frozen result reports it.
 *   <li>Invalid arguments are rejected before any candidate runs.
 * </ul>
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@SuppressWarnings("NullAway.Init")
class BatchRaceKTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private ExecutorService pool;
    private ExecutorService innerPool;
    private ParRuntime runtime;

    @AfterEach
    void cleanUp() {
        if (runtime != null) {
            runtime.close();
        }
        for (ExecutorService executor : Arrays.asList(pool, innerPool)) {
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

    /** Two of three replicas answer; the third is interrupted and the race succeeds. */
    @Test
    void theKthSuccessWinsAndInterruptsTheRunningLoser() {
        Par replicas = par(3);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch slowInterrupted = new CountDownLatch(1);

        BatchRaceResult<String> race = replicas.raceK(
                2,
                Arrays.asList("a", "b", "slow"),
                replica -> {
                    if (replica.equals("slow")) {
                        slowStarted.countDown();
                        blockUntilInterrupted(slowInterrupted);
                        return "late";
                    }
                    SettleSignallingExecutor.await(slowStarted);
                    return "reply-" + replica;
                },
                BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(0, 1);
        assertThat(race.winnerValuesOrThrow()).containsExactlyInAnyOrder("reply-a", "reply-b");
        TerminationAssertions.assertCancelled(
                race.results().get(2).termination(), CancellationReason.Kind.QUORUM_REACHED);
        assertThat(slowInterrupted.getCount()).isZero();
        assertThat(race.executionExitConfirmed()).isTrue();
        assertThat(race.completions()).hasSize(3).doesNotContainNull();
    }

    /** A fast failure does not defeat the race while two successes remain reachable. */
    @Test
    void aMissIsToleratedWhileKSuccessesRemainReachable() {
        Par replicas = par(3);
        IllegalStateException unavailable = new IllegalStateException("replica down");

        BatchRaceResult<String> race = replicas.raceK(
                2,
                Arrays.asList("down", "b", "c"),
                replica -> {
                    if (replica.equals("down")) {
                        throw unavailable;
                    }
                    return "reply-" + replica;
                },
                BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(1, 2);
        assertThat(race.results().get(0).failure()).isSameAs(unavailable);
    }

    /** With parallelism one, the second failure of four decides k = 3 and claims nothing more. */
    @Test
    void theMissThatMakesKUnreachableDecidesWithItsOwnCause() {
        Par replicas = par(1);
        IllegalStateException first = new IllegalStateException("first down");
        IllegalStateException second = new IllegalStateException("second down");
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.raceK(
                3,
                Arrays.asList("x", "y", "c", "d"),
                replica -> {
                    entered.incrementAndGet();
                    if (replica.equals("x")) {
                        throw first;
                    }
                    if (replica.equals("y")) {
                        throw second;
                    }
                    return "reply-" + replica;
                },
                BatchOptions.timeout("read", TIMEOUT).parallelism(1));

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

        BatchRaceResult<String> race = replicas.raceK(
                1,
                Collections.singletonList("only"),
                replica -> {
                    throw down;
                },
                BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeFailed(race.termination(), FailureCause.Kind.USER_CODE_FAILURE);
        assertThat(race.termination().failure()).isSameAs(down);
        assertThat(race.winnerIndices()).isEmpty();
    }

    /** Impossibility is decided without waiting for the blocked candidates, which are interrupted. */
    @Test
    void impossibilityInterruptsBlockedCandidates() {
        Par replicas = par(4);
        CountDownLatch blockedStarted = new CountDownLatch(2);
        CountDownLatch interrupted = new CountDownLatch(2);
        IllegalStateException down = new IllegalStateException("down");

        BatchRaceResult<String> race = replicas.raceK(
                3,
                Arrays.asList("x", "y", "c", "d"),
                replica -> {
                    if (replica.equals("x") || replica.equals("y")) {
                        SettleSignallingExecutor.await(blockedStarted);
                        throw down;
                    }
                    blockedStarted.countDown();
                    blockUntilInterrupted(interrupted);
                    return "late";
                },
                BatchOptions.timeout("read", TIMEOUT));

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

            BatchRaceResult<String> race = replicas.raceK(
                    2,
                    Arrays.asList(0, 1, 2),
                    index -> {
                        await(together);
                        return "reply-" + index;
                    },
                    BatchOptions.timeout("read", TIMEOUT));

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

    /** k = n requires every candidate; successful nulls count as successes. */
    @Test
    void kEqualToTheInputSizeCountsSuccessfulNulls() {
        Par replicas = par(2);

        BatchRaceResult<String> race =
                replicas.raceK(2, Arrays.asList("a", "b"), replica -> null, BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactlyInAnyOrder(0, 1);
        assertThat(race.winnerValuesOrThrow()).containsExactly(null, null);
    }

    /** Elements not yet handed off when the race is won never enter the mapper. */
    @Test
    void unclaimedCandidatesNeverRunAfterAWin() {
        Par replicas = par(1);
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.raceK(
                1,
                Arrays.asList("a", "b", "c"),
                replica -> {
                    entered.incrementAndGet();
                    return replica;
                },
                BatchOptions.timeout("read", TIMEOUT).parallelism(1));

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

        BatchRaceResult<String> race = outer.raceK(
                1,
                Arrays.asList("fast", "nesting"),
                replica -> {
                    if (replica.equals("fast")) {
                        SettleSignallingExecutor.await(innerStarted);
                        return "fast";
                    }
                    nested.set(inner.map(
                            Collections.singletonList("deep"),
                            item -> {
                                innerStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return item;
                            },
                            BatchOptions.inheritTimeout("nested")));
                    return "nesting";
                },
                BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeSucceeded(race.termination());
        assertThat(race.winnerIndices()).containsExactly(0);
        TaskBatchResult<String> nestedResult = Verify.verifyNotNull(nested.get());
        TerminationAssertions.assertCancelled(
                nestedResult.results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        TerminationAssertions.assertScopeCancelled(
                nestedResult.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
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
                .raceK(
                        1,
                        Arrays.asList("fast", "running", "c", "d"),
                        replica -> {
                            if (replica.equals("running")) {
                                runningLoserStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return replica;
                            }
                            SettleSignallingExecutor.await(runningLoserStarted);
                            return replica;
                        },
                        BatchOptions.timeout("read", TIMEOUT).parallelism(2));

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

        BatchRaceResult<String> race = outer.raceK(
                1,
                Arrays.asList("fast", "nesting"),
                replica -> {
                    if (replica.equals("fast")) {
                        SettleSignallingExecutor.await(nestedStarted);
                        return "fast";
                    }
                    nested.set(inline.map(
                            Collections.singletonList("deep"),
                            item -> {
                                nestedStarted.countDown();
                                blockUntilInterrupted(new CountDownLatch(1));
                                return item;
                            },
                            BatchOptions.inheritTimeout("nested")));
                    return "nesting";
                },
                BatchOptions.timeout("read", TIMEOUT));

        TerminationAssertions.assertScopeSucceeded(race.termination());
        TaskBatchResult<String> nestedResult = Verify.verifyNotNull(nested.get());
        TerminationAssertions.assertCancelled(
                nestedResult.results().get(0).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    /** The deadline stops a race that has one of two replies; the accepted prefix stays visible. */
    @Test
    void aDeadlineBeforeTheKthSuccessCancelsTheRace() {
        Par replicas = par(2);

        BatchRaceResult<String> race = replicas.raceK(
                2,
                Arrays.asList("a", "stuck"),
                replica -> {
                    if (replica.equals("stuck")) {
                        blockUntilInterrupted(new CountDownLatch(1));
                    }
                    return replica;
                },
                BatchOptions.timeout("read", Duration.ofMillis(100)));

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(race.winnerIndices()).containsExactly(0);
        assertThatThrownBy(race::winnerValuesOrThrow).isInstanceOf(CancellationException.class);
        TerminationAssertions.assertCancelled(
                race.results().get(1).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
    }

    /** A caller's source that completes first cancels the race as the caller's cancellation. */
    @Test
    void aCancelOnSourceBeforeTheKthSuccessCancelsTheRace() {
        Par replicas = par(2);
        SettableFuture<Void> stop = SettableFuture.create();
        CountDownLatch stuckStarted = new CountDownLatch(1);

        BatchRaceResult<String> race = replicas.raceK(
                2,
                Arrays.asList("stopper", "stuck"),
                replica -> {
                    if (replica.equals("stuck")) {
                        stuckStarted.countDown();
                        blockUntilInterrupted(new CountDownLatch(1));
                        return replica;
                    }
                    SettleSignallingExecutor.await(stuckStarted);
                    stop.set(null);
                    blockUntilInterrupted(new CountDownLatch(1));
                    return replica;
                },
                BatchOptions.timeout("read", TIMEOUT).cancelOn(stop));

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(race.winnerIndices()).isEmpty();
    }

    /** A source already complete before the race starts runs no candidate. */
    @Test
    void aPreCancelledSourceRunsNoCandidate() {
        Par replicas = par(2);
        AtomicInteger entered = new AtomicInteger();

        BatchRaceResult<String> race = replicas.raceK(
                1,
                Arrays.asList("a", "b"),
                replica -> {
                    entered.incrementAndGet();
                    return replica;
                },
                BatchOptions.timeout("read", TIMEOUT).cancelOn(Futures.immediateVoidFuture()));

        TerminationAssertions.assertScopeCancelled(race.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(entered).hasValue(0);
    }

    /** A rejected handoff is a miss; when every candidate is rejected the race fails as rejected. */
    @Test
    void rejectedCandidatesAreMisses() {
        runtime = ParRuntime.builder()
                .register(ParId.of("rejecting"), new TaskGroupTest.RejectingExecutor())
                .build();

        BatchRaceResult<String> race = runtime.par(ParId.of("rejecting"))
                .raceK(1, Arrays.asList("a", "b"), replica -> replica, BatchOptions.timeout("read", TIMEOUT));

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
            BatchRaceResult<String> race = replicas.raceK(
                    1,
                    Arrays.asList("fast", "stubborn"),
                    replica -> {
                        if (replica.equals("stubborn")) {
                            loserStarted.countDown();
                            awaitIgnoringInterrupts(release);
                            return "late";
                        }
                        SettleSignallingExecutor.await(loserStarted);
                        return "fast";
                    },
                    BatchOptions.timeout("read", TIMEOUT).closeGrace(Duration.ZERO));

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

        List<Integer> values = replicas.map(
                        Arrays.asList(1, 2),
                        value -> replicas.raceK(
                                        1,
                                        Collections.singletonList(value),
                                        item -> item + 1,
                                        BatchOptions.inheritTimeout("inner"))
                                .winnerValuesOrThrow()
                                .get(0),
                        BatchOptions.timeout("outer", TIMEOUT))
                .valuesOrThrow();

        assertThat(values).containsExactly(2, 3);
        assertThat(runtime.executorWaitReport().cyclicComponents()).hasSize(1);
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

        assertThatThrownBy(() -> replicas.raceK(0, two, counting, options))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.raceK(3, two, counting, options))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.raceK(1, Collections.emptyList(), counting, options))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.raceK(1, null, counting, options))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.raceK(1, two, counting, options.joinPolicy(JoinPolicy.AWAIT_ALL)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replicas.raceK(1, Arrays.asList("a", null), counting, options))
                .isInstanceOf(NullPointerException.class);
        assertThat(entered).hasValue(0);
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
}

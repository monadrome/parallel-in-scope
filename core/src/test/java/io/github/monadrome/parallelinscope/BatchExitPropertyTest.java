package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.QUORUM_REACHED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchExitPropertyTest {
    private static final ParId ID = ParId.of("worker");
    private static final Duration LIMIT = Duration.ofSeconds(20);

    enum Terminal {
        ALL,
        COMBINE,
        RACE
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void repeatedReadsPreserveTheFrozenDecisionAndTheCurrentInterruptFlag(Terminal terminal) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(ID, worker).build()) {
            Par par = runtime.par(ID);
            for (TaskTermination.Kind outcome : TaskTermination.Kind.values()) {
                for (boolean interrupted : new boolean[] {false, true}) {
                    AtomicInteger entries = new AtomicInteger();
                    SettableFuture<Void> stop = SettableFuture.create();
                    Exception failure = new Exception();
                    if (outcome == TaskTermination.Kind.CANCELLED) {
                        stop.set(null);
                    }
                    MappedBatch<Integer> mapped = par.batch("reads", LIMIT)
                            .cancelOn(stop)
                            .map(Collections.singleton(1), i -> {
                                entries.incrementAndGet();
                                if (outcome == TaskTermination.Kind.FAILED) {
                                    PreparedStates.throwUnchecked(failure);
                                }
                                return 7;
                            });
                    String input = "outcome=" + outcome + ", interrupted on entry=" + interrupted;
                    try {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        ScopeTermination scope;
                        Supplier<Integer> read;
                        if (terminal == Terminal.RACE) {
                            BatchRaceResult<Integer> result = mapped.raceK(1);
                            scope = result.termination();
                            read = () -> result.winnerValuesOrThrow().get(0);
                        } else if (terminal == Terminal.COMBINE) {
                            BatchCombinedResult<Integer, Integer> result = mapped.combine(par, values -> {
                                        entries.incrementAndGet();
                                        return 7;
                                    })
                                    .runAll();
                            scope = result.termination();
                            read = result::terminalValueOrThrow;
                        } else {
                            TaskBatchResult<Integer> result = mapped.runAll();
                            scope = result.termination();
                            read = () -> {
                                assertEquals(Map.of(outcome, 1), result.terminationKindCounts(), input);
                                return result.valuesOrThrow().get(0);
                            };
                        }
                        assertEquals(interrupted, Thread.currentThread().isInterrupted(), input);
                        for (boolean flag : new boolean[] {true, false, true}) {
                            if (flag) {
                                Thread.currentThread().interrupt();
                            } else {
                                Thread.interrupted();
                            }
                            if (outcome == TaskTermination.Kind.SUCCESS) {
                                assertTrue(scope.successful(), input);
                                assertEquals(7, read.get(), input);
                            } else if (outcome == TaskTermination.Kind.FAILED) {
                                assertSame(failure, scope.failure(), input);
                                assertSame(
                                        failure,
                                        assertThrows(CompletionException.class, read::get, input)
                                                .getCause(),
                                        input);
                            } else {
                                TerminationAssertions.assertScopeCancelled(scope, CANCELLED_BY_CALLER);
                                assertThrows(CancellationException.class, read::get, input);
                            }
                            assertEquals(flag, Thread.currentThread().isInterrupted(), input);
                        }
                        int expected = outcome == TaskTermination.Kind.CANCELLED ? 0 : 1;
                        if (terminal == Terminal.COMBINE && outcome == TaskTermination.Kind.SUCCESS) {
                            expected++;
                        }
                        assertEquals(expected, entries.get(), input);
                    } finally {
                        Thread.interrupted();
                    }
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static final class Blocked {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final SettableFuture<Void> stop = SettableFuture.create();

        int hold() {
            entered.countDown();
            try {
                if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                    throw new AssertionError("execution was not released");
                }
                return 1;
            } finally {
                exited.countDown();
            }
        }

        Runnable run(Par par, Terminal terminal, Duration grace) {
            BatchStart start = par.batch("blocked", LIMIT).cancelOn(stop).closeGrace(grace);
            if (terminal == Terminal.RACE) {
                BatchRaceResult<Integer> result = start.map(ImmutableList.of(0, 1), index -> {
                            if (index == 0) {
                                return hold();
                            }
                            if (!Uninterruptibles.awaitUninterruptibly(entered, 5, TimeUnit.SECONDS)) {
                                throw new AssertionError("loser did not enter");
                            }
                            return 7;
                        })
                        .raceK(1);
                return () -> {
                    assertEquals(Collections.singletonList(7), result.winnerValuesOrThrow());
                    TerminationAssertions.assertCancelled(
                            result.results().get(0).termination(), QUORUM_REACHED);
                    checkExit(
                            grace,
                            result.executionExitConfirmed(),
                            result.unexitedExecutions(),
                            result.completions().get(0));
                };
            }
            if (terminal == Terminal.COMBINE) {
                BatchCombinedResult<Integer, Integer> result = start.map(Collections.singleton(0), i -> i)
                        .combine(par, values -> hold())
                        .runAll();
                return () -> {
                    TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
                    assertEquals(
                            Collections.singletonList(0), result.batchResult().valuesOrThrow());
                    checkExit(grace, result.executionExitConfirmed(), result.unexitedExecutions(), result.terminal());
                };
            }
            TaskBatchResult<Integer> result =
                    start.map(Collections.singleton(0), i -> hold()).runAll();
            return () -> {
                TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
                checkExit(
                        grace,
                        result.executionExitConfirmed(),
                        result.unexitedExecutions(),
                        result.completions().get(0));
            };
        }

        private static void checkExit(
                Duration grace,
                boolean confirmed,
                Map<String, Integer> outstanding,
                @Nullable TaskExitObservation<Integer> observation) {
            if (grace.isZero()) {
                assertFalse(confirmed);
                assertEquals(Collections.singletonMap("blocked", 1), outstanding);
                assertNull(observation);
            } else {
                assertTrue(confirmed);
                assertTrue(outstanding.isEmpty());
                assertNotNull(observation);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void lateExecutionExitCannotRepairTheZeroGraceSnapshot(Terminal terminal) throws Exception {
        checkBlocked(terminal, Duration.ZERO);
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void anInterruptAtCleanupStillAllowsExecutionAndPublicationToDrain(Terminal terminal) throws Exception {
        checkBlocked(terminal, Duration.ofSeconds(10));
    }

    private static final class ExitWaitProbe {
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch retried = new CountDownLatch(1);
        private boolean installed;
        // The controller reads these only after the caller's Future.get.
        private long retryNanos;
        private boolean confirmed;

        AutoCloseable observe() {
            return mockStatic(ExecutionExitTracker.class, call -> {
                if (installed
                        || !call.getMethod().getName().equals("awaitSettledUninterruptibly")
                        || !"execution-exit signal".equals(call.getArgument(3))) {
                    return call.callRealMethod();
                }
                // Only wrap this wait. A later observation wait cannot count as an exit retry.
                installed = true;
                ListenableFuture<@Nullable Void> exit = call.getArgument(0);
                confirmed = ExecutionExitTracker.awaitSettledUninterruptibly(
                        watch(exit), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                return confirmed;
            });
        }

        private ListenableFuture<@Nullable Void> watch(ListenableFuture<@Nullable Void> exit) {
            return new SimpleForwardingListenableFuture<@Nullable Void>(exit) {
                private boolean interrupted;

                @Override
                public @Nullable Void get(long timeout, TimeUnit unit)
                        throws InterruptedException, ExecutionException, TimeoutException {
                    if (interrupted && !isDone() && retried.getCount() != 0) {
                        retryNanos = unit.toNanos(timeout);
                        retried.countDown();
                    }
                    waiting.countDown();
                    try {
                        return super.get(timeout, unit);
                    } catch (InterruptedException observed) {
                        interrupted = true;
                        throw observed;
                    }
                }
            };
        }
    }

    private static void checkBlocked(Terminal terminal, Duration grace) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Blocked blocked = new Blocked();
        CompletableFuture<Thread> owner = new CompletableFuture<>();
        CompletableFuture<Integer> cleanup = new CompletableFuture<>();
        ExitWaitProbe probe = new ExitWaitProbe();
        try (ParRuntime runtime = ParRuntime.builder().register(ID, workers).build()) {
            Future<Runnable> finished = caller.submit(() -> {
                owner.complete(Thread.currentThread());
                try (AutoCloseable ignored =
                        grace.isZero() ? PreparedStates.sampleAdmissionAtCleanup(runtime, cleanup) : probe.observe()) {
                    Runnable assertions = blocked.run(runtime.par(ID), terminal, grace);
                    assertEquals(!grace.isZero(), Thread.currentThread().isInterrupted());
                    return assertions;
                } finally {
                    Thread.interrupted();
                }
            });
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));
            if (terminal != Terminal.RACE) {
                assertTrue(blocked.stop.set(null));
            }
            if (grace.isZero()) {
                cleanup.get(5, TimeUnit.SECONDS);
            } else {
                assertTrue(probe.waiting.await(5, TimeUnit.SECONDS));
                owner.get(5, TimeUnit.SECONDS).interrupt();
                assertTrue(probe.retried.await(5, TimeUnit.SECONDS));
                assertEquals(1, blocked.exited.getCount());
                blocked.release.countDown();
            }
            Runnable verifyFrozen = finished.get(5, TimeUnit.SECONDS);
            if (grace.isZero()) {
                assertEquals(1, blocked.exited.getCount());
            } else {
                assertTrue(probe.retryNanos > 0, "the retry needs a positive remaining budget");
                assertTrue(probe.confirmed, "the exit wait must succeed before the observation wait");
            }
            verifyFrozen.run();
            blocked.release.countDown();
            assertTrue(blocked.exited.await(5, TimeUnit.SECONDS));
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            verifyFrozen.run();
        } finally {
            blocked.release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
        }
    }
}

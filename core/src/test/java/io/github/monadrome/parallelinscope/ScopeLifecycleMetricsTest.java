package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.ParRuntimeStats.Kind;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Counts;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Path;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.Stage;
import io.github.monadrome.parallelinscope.ScopeLifecycleMetrics.WaitOutcome;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScopeLifecycleMetricsTest {
    private static final Duration LIMIT = Duration.ofSeconds(5);
    private static final ParId IO = ParId.of("io");
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();

    @AfterEach
    void stop() {
        direct.shutdownNow();
    }

    @Test
    void optInIsPerRuntimeAndEnablesAllResultMeasurements() {
        ParRuntime.Builder builder = ParRuntime.builder().register(IO, direct);
        try (ParRuntime disabled = builder.build();
                ParRuntime timed = builder.recordTimings().build();
                ParRuntime first = builder.recordScopeLifecycleMetrics()
                        .recordStats("named")
                        .build();
                ParRuntime second = builder.build()) {
            assertThatThrownBy(disabled::scopeLifecycleMetrics).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(timed::scopeLifecycleMetrics).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(builder::recordScopeLifecycleMetrics).isInstanceOf(IllegalStateException.class);
            assertThat(first.stats().timingsEnabled()).isTrue();
            assertThat(first.stats().operations()).containsExactlyInAnyOrder("named", "other");
            assertThat(first.group("named", LIMIT).runAll().members()).isEmpty();
            assertThat(first.scopeLifecycleMetrics().scope(Kind.GROUP).started())
                    .isOne();
            assertThat(second.scopeLifecycleMetrics().scope(Kind.GROUP).started())
                    .isZero();
        }
        try (ParRuntime otherOrder = ParRuntime.builder()
                .recordStats()
                .recordScopeLifecycleMetrics()
                .recordTimings()
                .build()) {
            assertThat(otherOrder.stats().timingsEnabled()).isTrue();
        }
    }

    @Test
    void allKindsIncludeFallbackEmptyNestedAndFailedResults() {
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .recordStats("named")
                .recordScopeLifecycleMetrics()
                .build()) {
            Par par = runtime.par(IO);
            ScopeLifecycleMetrics metrics = runtime.scopeLifecycleMetrics();
            Counts plain = metrics.scope(Kind.BATCH);
            AtomicInteger startedInside = new AtomicInteger();
            assertThat(par.batch("named", LIMIT)
                            .map(List.of(1), i -> {
                                startedInside.set((int) plain.started());
                                assertThat(runtime.group("nested", LIMIT)
                                                .runAll()
                                                .members())
                                        .isEmpty();
                                return i;
                            })
                            .runAll()
                            .valuesOrThrow())
                    .containsExactly(1);
            assertThat(startedInside.get()).isOne();
            assertThat(par.batch("empty", LIMIT).map(List.of(), i -> i).runAll().results())
                    .isEmpty();
            assertThat(par.batch("bad", LIMIT)
                            .map(List.of(1), i -> {
                                throw new IllegalArgumentException();
                            })
                            .runAll()
                            .results())
                    .hasSize(1);
            assertThat(par.batch("race", LIMIT).map(List.of(1), i -> i).raceK(1).winnerValuesOrThrow())
                    .containsExactly(1);
            assertThat(par.batch("combine", LIMIT)
                            .map(List.of(1), i -> i)
                            .combine(par, List::size)
                            .runAll()
                            .terminalValueOrThrow())
                    .isOne();
            assertThat(runtime.stats().completedScopes()).isEqualTo(6);
            assertThat(runtime.stats().failedScopes()).isOne();
            assertThat(runtime.stats()
                            .scope("named", Kind.BATCH)
                            .timings()
                            .scopeDuration()
                            .count())
                    .isOne();
            for (Kind kind : Kind.values()) {
                long expected = kind == Kind.BATCH ? 3L : 1L;
                Counts counts = metrics.scope(kind);
                assertThat(counts.started()).isEqualTo(expected);
                assertThat(counts.delivered()).isEqualTo(expected);
                assertThat(counts.cleanupAttempts()).isZero();
                assertThat(counts.cleanupFailures()).isZero();
                assertThat(counts.cleanupWaits(Path.NORMAL, WaitOutcome.CONFIRMED))
                        .isEqualTo(expected);
                assertThat(counts.cleanupWaits(Path.RECOVERY, WaitOutcome.CONFIRMED))
                        .isZero();
                assertStage(counts, null);
            }
        }
    }

    @Test
    void refusalCountsOnlyRealRecoveryAndRemainsReadableAfterClose() {
        ParRuntime runtime = ParRuntime.builder().recordScopeLifecycleMetrics().build();
        SettableFuture<Integer> source = SettableFuture.create();
        var empty = runtime.group("empty", LIMIT);
        var owned = runtime.group("adopt", LIMIT).adopt(TaskKey.<Integer>named("input"), source);
        runtime.close();
        Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
        assertThatThrownBy(empty::runAll).isInstanceOf(IllegalStateException.class);
        assertThat(counts.cleanupAttempts()).isZero();
        assertThatThrownBy(owned::runAll).isInstanceOf(IllegalStateException.class);
        assertThat(source.isCancelled()).isTrue();
        assertThat(counts.started()).isEqualTo(2);
        assertThat(counts.delivered()).isZero();
        assertThat(counts.undelivered(Stage.ADMISSION)).isEqualTo(2);
        assertThat(counts.undeliveredDuration(Stage.ADMISSION).count()).isEqualTo(2);
        assertThat(counts.undeliveredDuration(Stage.ADMISSION).totalNanos()).isPositive();
        assertThat(counts.cleanupAttempts()).isOne();
        assertThat(counts.cleanupFailures()).isZero();
        assertNoWaits(counts);
    }

    @Test
    void admissionCancelsTheAdoptedSourceWhenObserverAllocationFails() {
        ParRuntime runtime = ParRuntime.builder().recordScopeLifecycleMetrics().build();
        var source = SettableFuture.<Integer>create();
        var group = runtime.group("adopt", LIMIT).adopt(TaskKey.<Integer>named("source"), source);
        runtime.close();

        // Isolate caller capture. Mocking construction also instruments the JDK's WeakReference.
        try (var observer = mockStatic(CancellationTarget.Recovery.class)) {
            observer.when(CancellationTarget.Recovery::captureCaller)
                    .thenThrow(new OutOfMemoryError("observer allocation failed"));
            assertThatThrownBy(group::runAll)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("ParRuntime is closed")
                    .hasNoSuppressedExceptions();
            observer.verify(CancellationTarget.Recovery::captureCaller);
        }
        assertThat(source).isCancelled();
    }

    @Test
    void rejectedAdoptedSourcesCountOneRecoveryFailureEvenIfCancellationOnlyLogs() {
        ParRuntime runtime = ParRuntime.builder().recordScopeLifecycleMetrics().build();
        AtomicInteger cancellations = new AtomicInteger();
        Supplier<AbstractFuture<Integer>> source = () -> new AbstractFuture<>() {
            @Override
            public boolean cancel(boolean interrupt) {
                cancellations.incrementAndGet();
                throw new IllegalArgumentException("broken cancellation");
            }
        };
        var group = runtime.group("adopt", LIMIT)
                .adopt(TaskKey.<Integer>named("first"), source.get())
                .adopt(TaskKey.<Integer>named("second"), source.get());
        runtime.close();
        assertThatThrownBy(group::runAll)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ParRuntime is closed")
                .hasNoSuppressedExceptions();
        assertThat(cancellations.get()).isEqualTo(2);
        Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
        assertStage(counts, Stage.ADMISSION);
        assertThat(counts.cleanupAttempts()).isOne();
        assertThat(counts.cleanupFailures()).isOne();
        assertNoWaits(counts);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preparedTaskRecoveryCountsSynchronousListenerDispatchFailures(boolean rejected) {
        try (var runtime = ParRuntime.builder().recordScopeLifecycleMetrics().build();
                var log = new FailureLog(AbstractFuture.class, FailurePreservingFuture.class)) {
            var counts = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            var attempt = new ScopeLifecycleMetrics.Attempt(counts, new ScopeTiming());
            var task = ExecutionPhaseHintFuture.create(() -> 1);
            var calls = new AtomicInteger();
            Executor executor = rejected
                    ? command -> {
                        throw new RejectedExecutionException("executor detail");
                    }
                    : MoreExecutors.directExecutor();
            task.addListener(
                    () -> {
                        calls.incrementAndGet();
                        throw new IllegalArgumentException("listener detail");
                    },
                    executor);

            new ParRuntime.Admission(attempt).cancelPrepared(task);
            attempt.finish(false);

            assertThat(task).isCancelled();
            assertThat(calls).hasValue(rejected ? 0 : 1);
            Class<?> type = rejected ? RejectedExecutionException.class : IllegalArgumentException.class;
            assertThat(log.messages()).containsExactly("Future listener dispatch failed with " + type.getName());
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void tokenRetirementIncludesFailuresAbsorbedByListeners(boolean deadline) {
        CancellationToken token = new CancellationToken(null, System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
        AtomicInteger calls = new AtomicInteger();
        if (deadline) {
            ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
            ScheduledFuture<?> handle = mock(ScheduledFuture.class);
            doAnswer(call -> handle)
                    .when(timer)
                    .schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(), any(TimeUnit.class));
            doAnswer(call -> {
                        calls.incrementAndGet();
                        throw new IllegalStateException("release");
                    })
                    .when(handle)
                    .cancel(false);
            ScopeJoin.bind(token, List.of(SettableFuture.create()), SettableFuture.create(), timer);
        } else {
            token.addStateListener(state -> {
                calls.incrementAndGet();
                throw new IllegalStateException("listener");
            });
        }
        try (ParRuntime runtime =
                ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            var attempt = new ScopeLifecycleMetrics.Attempt(counts, new ScopeTiming());
            new ParRuntime.Admission(attempt).retireStartup(token);
            attempt.finish(false);
            assertThat(calls).hasValue(1);
            assertThat(token.state()).isEqualTo(CancellationToken.State.CANCELLED);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        }
    }

    @Test
    void aLateAbortRunsOutsideTheTokenCommit() {
        CancellationToken token = CancellationToken.create();
        CancellationHooks hooks = new CancellationHooks(token, "late");
        token.cancel();
        try {
            var recovery = new CancellationTarget.Recovery();
            token.observeCancellation(recovery, () -> {
                hooks.addAbort(() -> {
                            throw new IllegalStateException("late abort");
                        })
                        .fire();
            });
            assertThat(hooks.abortRan()).isTrue();
            assertThat(recovery.failed).isFalse();
        } finally {
            hooks.close();
        }
    }

    private enum CancellationError {
        FUTURE_INTERRUPT,
        WAIT_WINDOW,
        ABORT,
        NESTED_ABORT
    }

    @ParameterizedTest
    @EnumSource(CancellationError.class)
    void startupRecoveryCountsErrorsInsideAChildTokenListener(CancellationError error) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                // Checkpoints has armed the window by the time it enters timed await.
                entered.countDown();
                return super.await(timeout, unit);
            }
        };
        AtomicInteger refused = new AtomicInteger();
        boolean nested = error == CancellationError.NESTED_ABORT;
        boolean failingAbort = error == CancellationError.ABORT || nested;
        ExecutorService worker = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (!failingAbort && release.getCount() != 0 && refused.get() == 0) {
                    refused.incrementAndGet();
                    throw new SecurityException("interrupt denied");
                }
                super.interrupt();
            }
        });
        AssertionError primary = new AssertionError("submission");
        ExecutorService rejecting = mock(ExecutorService.class);
        doAnswer(call -> {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    ListenableFuture<?> command = call.getArgument(0);
                    command.addListener(
                            () -> {
                                throw primary;
                            },
                            MoreExecutors.directExecutor());
                    throw new RejectedExecutionException();
                })
                .when(rejecting)
                .execute(any());
        ParId later = ParId.of("later");
        ParId inner = ParId.of("inner");
        ExecutorService outer = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, nested ? outer : worker)
                .register(inner, nested ? worker : outer)
                .register(later, rejecting)
                .recordScopeLifecycleMetrics()
                .build()) {
            Runnable hold = () -> {
                if (failingAbort) {
                    Checkpoints.onCancellation(() -> {
                        refused.incrementAndGet();
                        throw new IllegalStateException("abort failed");
                    });
                }
                if (error == CancellationError.WAIT_WINDOW) {
                    Checkpoints.checkAwait(release);
                } else {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException cancelled) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            var group = runtime.group("rollback", Duration.ofMinutes(5))
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .closeGrace(Duration.ZERO)
                    .par(
                            TaskKey.<Integer>named("hold"),
                            runtime.par(IO),
                            TaskOptions.timeout(Duration.ofMinutes(1)),
                            () -> {
                                if (nested) {
                                    var unused = runtime.par(inner)
                                            .batch("inner", Duration.ofSeconds(30))
                                            .map(List.of(1), item -> {
                                                hold.run();
                                                return item;
                                            })
                                            .runAll();
                                } else {
                                    hold.run();
                                }
                                return 1;
                            })
                    .par(TaskKey.<Integer>named("reject"), runtime.par(later), () -> 2);
            assertThatThrownBy(group::runAll).isSameAs(primary).hasNoSuppressedExceptions();
            assertThat(refused).hasValue(1);
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        } finally {
            release.countDown();
            outer.shutdown();
            worker.shutdown();
            assertThat(outer.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyCancellationDuringRecoveryCountsWhenAnotherSubmissionThrows(boolean earlierCancellation) {
        AtomicInteger cancelled = new AtomicInteger();
        AbstractFuture<Integer> source = new AbstractFuture<>() {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                if (earlierCancellation) {
                    throw new IllegalStateException("connection");
                }
                super.addListener(listener, executor);
            }

            @Override
            public boolean cancel(boolean interrupt) {
                cancelled.incrementAndGet();
                super.cancel(interrupt);
                throw new IllegalArgumentException("cancel");
            }
        };
        AssertionError primary = new AssertionError("submission");
        ExecutorService rejecting = mock(ExecutorService.class);
        doAnswer(call -> {
                    ListenableFuture<?> command = call.getArgument(0);
                    command.addListener(
                            () -> {
                                throw primary;
                            },
                            MoreExecutors.directExecutor());
                    throw new RejectedExecutionException();
                })
                .when(rejecting)
                .execute(any());
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, rejecting)
                .recordScopeLifecycleMetrics()
                .build()) {
            var group = runtime.group("handoff", LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .closeGrace(Duration.ZERO)
                    .adopt(TaskKey.<Integer>named("connected"), source)
                    .par(TaskKey.<Integer>named("later"), runtime.par(IO), () -> 1);
            assertThatThrownBy(group::runAll).isSameAs(primary).hasNoSuppressedExceptions();
            assertThat(cancelled).hasValue(1);
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isEqualTo(earlierCancellation ? 0L : 1L);
        }
    }

    @Test
    void aConnectionErrorBeforeThePrimaryShutdownFailureIsNotARecoveryError() throws Exception {
        ExecutorService pool = mock(ExecutorService.class);
        SecurityException shutdown = new SecurityException("shutdown");
        doThrow(shutdown).when(pool).shutdown();
        try (ParRuntime runtime =
                        ParRuntime.builder().recordScopeLifecycleMetrics().build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", pool)) {
            AbstractFuture<Integer> source = new AbstractFuture<>() {
                @Override
                public void addListener(Runnable listener, Executor executor) {
                    runtime.close();
                    throw new IllegalStateException("connection");
                }

                @Override
                public boolean cancel(boolean interrupt) {
                    super.cancel(interrupt);
                    throw new IllegalStateException("during connection");
                }
            };
            assertThatThrownBy(() -> runtime.group("closing", LIMIT)
                            .adopt(TaskKey.<Integer>named("source"), source)
                            .runAll())
                    .isSameAs(shutdown)
                    .hasNoSuppressedExceptions();
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void admissionRollbackCountsOnlyActualServiceRetirement(boolean shutdownFails) throws Exception {
        ExecutorService pool = mock(ExecutorService.class);
        SecurityException shutdown = new SecurityException("shutdown");
        if (shutdownFails) doThrow(shutdown).when(pool).shutdown();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(IO, direct)
                        .recordScopeLifecycleMetrics()
                        .build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", pool)) {
            Field field = ParRuntime.class.getDeclaredField("activeAdmissions");
            field.setAccessible(true);
            AtomicInteger admissions = spy((AtomicInteger) field.get(runtime));
            field.set(runtime, admissions);
            doAnswer(call -> {
                        int reserved = (int) call.callRealMethod();
                        runtime.close();
                        return reserved;
                    })
                    .when(admissions)
                    .incrementAndGet();
            var batch = runtime.par(IO).batch("closed", LIMIT).map(List.of(1), i -> i);
            if (shutdownFails) {
                assertThatThrownBy(batch::runAll).isSameAs(shutdown);
            } else {
                assertThatThrownBy(batch::runAll).isInstanceOf(IllegalStateException.class);
            }
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            assertStage(counts, Stage.ADMISSION);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isEqualTo(shutdownFails ? 1L : 0L);
            assertNoWaits(counts);
        }
    }

    @Test
    void aSecondShutdownErrorDuringRecoveryCountsWithoutChangingThePrimary() throws Exception {
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ExecutorService pool = mock(ExecutorService.class);
        SecurityException first = new SecurityException("timer");
        SecurityException second = new SecurityException("actions");
        doThrow(first).when(timer).shutdown();
        doThrow(second).when(pool).shutdown();
        try (ParRuntime runtime =
                        ParRuntime.builder().recordScopeLifecycleMetrics().build();
                AutoCloseable timerCleanup = PreparedStates.replaceRuntimeService(runtime, "timerService", timer);
                AutoCloseable actionsCleanup =
                        PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", pool)) {
            AbstractScope<Integer, Integer> scope = new AbstractScope<>(runtime, "last", Kind.GROUP) {
                @Override
                ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                    runtime.close();
                    return new ScopeExit<>(
                            "last",
                            null,
                            Duration.ZERO,
                            ExecutionExitTracker.empty(),
                            new BindingLifetime(),
                            () -> 1,
                            (budget, start) -> true,
                            Function.identity());
                }
            };
            try (var log = new FailureLog(ParRuntime.class)) {
                assertThatThrownBy(() -> scope.run((counts, value, timing) -> {}))
                        .isSameAs(first)
                        .hasNoSuppressedExceptions();
                assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.SecurityException");
            }
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        }
    }

    @Test
    void lastAdmissionReportsShutdownFailureWithoutReplacingTheStartupError() throws Exception {
        ExecutorService pool = mock(ExecutorService.class);
        SecurityException shutdown = new SecurityException("shutdown");
        doThrow(shutdown).when(pool).shutdown();
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(IO, direct)
                        .recordScopeLifecycleMetrics()
                        .build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", pool)) {
            IllegalStateException primary = new IllegalStateException("bind");
            AbstractFuture<Integer> request = new AbstractFuture<>() {
                @Override
                public void addListener(Runnable listener, Executor executor) {
                    runtime.close();
                    throw primary;
                }
            };
            try (var log = new FailureLog(ParRuntime.class)) {
                assertThatThrownBy(() -> runtime.par(IO)
                                .batch("last", LIMIT)
                                .cancelOn(request)
                                .map(List.of(1), i -> i)
                                .runAll())
                        .isSameAs(primary)
                        .hasNoSuppressedExceptions();
                assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.SecurityException");
            }
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
        }
    }

    @Test
    void retiringTheInputTokenCountsOnlyWhenTheCallThrows() {
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .recordScopeLifecycleMetrics()
                .build()) {
            Par par = runtime.par(IO);
            Collection<Integer> drained = new AbstractCollection<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Iterator<Integer> iterator() {
                    return List.<Integer>of().iterator();
                }
            };
            assertThat(par.batch("plain", LIMIT).map(drained, i -> i).runAll().results())
                    .isEmpty();
            assertThatThrownBy(() -> par.batch("combine", LIMIT)
                            .map(drained, i -> i)
                            .combine(par, List::size)
                            .runAll())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() ->
                            par.batch("drained", LIMIT).map(drained, i -> i).raceK(1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() ->
                            par.batch("quorum", LIMIT).map(List.of(1), i -> i).raceK(2))
                    .isInstanceOf(IllegalArgumentException.class);
            ScopeLifecycleMetrics metrics = runtime.scopeLifecycleMetrics();
            assertThat(metrics.scope(Kind.BATCH).cleanupAttempts()).isZero();
            assertThat(metrics.scope(Kind.RACE).cleanupAttempts()).isEqualTo(2);
            assertThat(metrics.scope(Kind.COMBINED_BATCH).cleanupAttempts()).isOne();
            assertThat(metrics.scope(Kind.RACE).cleanupFailures()).isZero();
            assertNoWaits(metrics.scope(Kind.RACE));
        }
    }

    @Test
    void failingInputCopyCountsTokenCancellationWithoutWaiting() {
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .recordScopeLifecycleMetrics()
                .build()) {
            IllegalArgumentException failure = new IllegalArgumentException("copy");
            List<Integer> elements = new AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Integer get(int index) {
                    throw failure;
                }
            };
            assertThatThrownBy(() -> runtime.par(IO)
                            .batch("copy", LIMIT)
                            .map(elements, i -> i)
                            .runAll())
                    .isSameAs(failure);
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.BATCH);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isZero();
            assertNoWaits(counts);
        }
    }

    @Test
    void failedBindingRetiresThePreparedCombineBeforeCheckingRecovery() {
        IllegalStateException primary = new IllegalStateException("registration refused");
        AbstractFuture<Integer> request = new AbstractFuture<>() {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                throw primary;
            }
        };
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .recordScopeLifecycleMetrics()
                .build()) {
            Par par = runtime.par(IO);
            var batch = par.batch("combined", LIMIT)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .map(List.of(1), i -> i)
                    .combine(par, List::size);
            assertThatThrownBy(batch::runAll).isSameAs(primary).hasNoSuppressedExceptions();
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.COMBINED_BATCH);
            assertStage(counts, Stage.STARTUP);
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isZero();
            assertThat(counts.cleanupWaits(Path.RECOVERY, WaitOutcome.CONFIRMED))
                    .isOne();
        }
    }

    @Test
    void failedBindingRetiresBothBatchAndGroupWithoutProducingResults() {
        try (ParRuntime runtime = ParRuntime.builder()
                .register(IO, direct)
                .recordScopeLifecycleMetrics()
                .build()) {
            Par par = runtime.par(IO);
            IllegalStateException broken = new IllegalStateException("refused");
            AbstractFuture<Integer> request = new AbstractFuture<>() {
                @Override
                public void addListener(Runnable listener, Executor executor) {
                    throw broken;
                }
            };
            assertThatThrownBy(() -> par.batch("batch", LIMIT)
                            .cancelOn(request)
                            .map(List.of(1), i -> i)
                            .runAll())
                    .isSameAs(broken);
            assertThatThrownBy(() -> runtime.group("group", LIMIT)
                            .cancelOn(request)
                            .par(TaskKey.<Integer>named("member"), par, () -> 1)
                            .runAll())
                    .isSameAs(broken);
            for (Kind kind : List.of(Kind.BATCH, Kind.GROUP)) {
                Counts counts = runtime.scopeLifecycleMetrics().scope(kind);
                assertThat(counts.started()).isOne();
                assertThat(counts.delivered()).isZero();
                assertStage(counts, Stage.STARTUP);
                assertThat(counts.cleanupAttempts()).isOne();
                assertThat(counts.cleanupFailures()).isZero();
            }
            assertThat(runtime.scopeLifecycleMetrics()
                            .scope(Kind.BATCH)
                            .cleanupWaits(Path.RECOVERY, WaitOutcome.CONFIRMED))
                    .isOne();
            assertNoWaits(runtime.scopeLifecycleMetrics().scope(Kind.GROUP));
            assertThat(runtime.stats().completedScopes()).isZero();
        }
    }

    @Test
    void nestedRecoveryDeduplicatesAndPreservesThePrimaryEvenIfSuppressionIsDisabled() {
        try (ParRuntime runtime =
                ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            RuntimeException primary = new RuntimeException("primary", null, false, false) {};
            AbstractScope<Integer, Integer> scope = new AbstractScope<>(runtime, "failed", Kind.RACE) {
                @Override
                ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                    admission.recover(() -> {
                        throw primary;
                    });
                    admission.afterFailure(() -> {
                        throw new AssertionError("cleanup");
                    });
                    throw primary;
                }
            };
            try (var log = new FailureLog(ParRuntime.class)) {
                assertThatThrownBy(() -> scope.run((counts, value, time) -> {})).isSameAs(primary);
                assertThat(log.messages())
                        .containsExactly(
                                "Scope cleanup failed with "
                                        + primary.getClass().getName(),
                                "Scope cleanup failed with java.lang.AssertionError");
            }
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.RACE);
            assertStage(counts, Stage.STARTUP);
            assertThat(primary.getSuppressed()).isEmpty();
            assertThat(counts.cleanupAttempts()).isOne();
            assertThat(counts.cleanupFailures()).isOne();
            assertNoWaits(counts);
        }
    }

    @ParameterizedTest
    @EnumSource(WaitOutcome.class)
    void bothPathsRecordTheOriginalChecksOnceEvenAtZeroBudget(WaitOutcome expected) {
        for (Path path : Path.values()) {
            try (ParRuntime runtime =
                    ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
                boolean exited = expected == WaitOutcome.CONFIRMED || expected == WaitOutcome.PUBLICATION_UNCONFIRMED;
                boolean published = expected == WaitOutcome.CONFIRMED || expected == WaitOutcome.EXIT_UNCONFIRMED;
                ExecutionExitTracker tracker = exited ? ExecutionExitTracker.empty() : ExecutionExitTracker.create(1);
                AtomicInteger checks = new AtomicInteger();
                RuntimeException decision = new RuntimeException("decision");
                var scope = scope(
                        runtime,
                        tracker,
                        () -> {
                            if (path == Path.RECOVERY) throw decision;
                            return 1;
                        },
                        (budget, start) -> {
                            assertThat(budget).isZero();
                            checks.incrementAndGet();
                            // Completion after the exit check cannot change the recorded outcome.
                            if (!exited) tracker.release();
                            return published;
                        },
                        Function.identity());
                if (path == Path.RECOVERY) {
                    assertThatThrownBy(() -> scope.run((counts, value, time) -> {}))
                            .isSameAs(decision);
                } else {
                    assertThat(scope.run((counts, value, time) -> {
                                throw new AssertionError("recorder");
                            }))
                            .isOne();
                }
                Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
                assertThat(checks.get()).isOne();
                assertThat(counts.cleanupFailures()).isZero();
                assertThat(counts.cleanupAttempts()).isEqualTo(path == Path.RECOVERY ? 1L : 0L);
                assertStage(counts, path == Path.RECOVERY ? Stage.DECISION : null);
                for (Path candidate : Path.values()) {
                    for (WaitOutcome outcome : WaitOutcome.values()) {
                        assertThat(counts.cleanupWaits(candidate, outcome))
                                .isEqualTo(path == candidate && expected == outcome ? 1L : 0L);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void freezeFailureKeepsCompletedChecksAndBrokenCleanupContributesNone(boolean freeze) {
        try (ParRuntime runtime =
                ParRuntime.builder().recordScopeLifecycleMetrics().build()) {
            IllegalStateException error = new IllegalStateException("same type");
            var scope = scope(
                    runtime,
                    ExecutionExitTracker.empty(),
                    () -> 1,
                    (budget, start) -> {
                        if (!freeze) throw error;
                        return true;
                    },
                    value -> {
                        throw error;
                    });
            assertThatThrownBy(() -> scope.run((counts, value, time) -> {})).isSameAs(error);
            Counts counts = runtime.scopeLifecycleMetrics().scope(Kind.GROUP);
            assertStage(counts, freeze ? Stage.FREEZE : Stage.CLEANUP);
            assertThat(counts.cleanupAttempts()).isZero();
            assertThat(counts.cleanupWaits(Path.NORMAL, WaitOutcome.CONFIRMED)).isEqualTo(freeze ? 1L : 0L);
            if (!freeze) assertNoWaits(counts);
        }
    }

    private static AbstractScope<Integer, Integer> scope(
            ParRuntime runtime,
            ExecutionExitTracker tracker,
            Supplier<Integer> decision,
            ScopeExit.Observations observations,
            Function<Integer, Integer> freeze) {
        return new AbstractScope<>(runtime, "scope", Kind.GROUP) {
            @Override
            ScopeExit<Integer, Integer> start(ParRuntime.Admission admission) {
                return new ScopeExit<>(
                        "scope", null, Duration.ZERO, tracker, new BindingLifetime(), decision, observations, freeze);
            }
        };
    }

    private static void assertNoWaits(Counts counts) {
        for (Path path : Path.values()) {
            for (WaitOutcome outcome : WaitOutcome.values()) {
                assertThat(counts.cleanupWaits(path, outcome)).isZero();
            }
        }
    }

    private static void assertStage(Counts counts, @org.jspecify.annotations.Nullable Stage expected) {
        for (Stage stage : Stage.values()) {
            long samples = expected == stage ? 1L : 0L;
            assertThat(counts.undelivered(stage)).isEqualTo(samples);
            assertThat(counts.undeliveredDuration(stage).count()).isEqualTo(samples);
            if (samples != 0) {
                assertThat(counts.undeliveredDuration(stage).totalNanos()).isPositive();
            }
        }
    }
}

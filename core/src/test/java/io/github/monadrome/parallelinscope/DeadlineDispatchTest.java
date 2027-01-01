package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.alibaba.ttl.TtlRunnable;
import com.alibaba.ttl.threadpool.TtlExecutors;
import com.alibaba.ttl.threadpool.agent.TtlAgent;
import com.google.common.base.Stopwatch;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DeadlineDispatchTest {
    @Test
    void startupDoesNotSubmitBuilderContextToAnInstrumentedTimer() throws Exception {
        var ttl = new TransmittableThreadLocal<String>();
        var observed = new CompletableFuture<String>();
        var timerFactory = new CompletableFuture<ThreadFactory>();
        ttl.set("builder");
        try (var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (timer, context) -> {
                    var factory = (ThreadFactory) context.arguments().get(1);
                    timerFactory.complete(factory);
                    doAnswer(invocation -> {
                                factory.newThread(() -> observed.complete(ttl.get()))
                                        .start();
                                return true;
                            })
                            .when(timer)
                            .prestartCoreThread();
                    doReturn(Futures.immediateVoidFuture()).when(timer).submit(any(Runnable.class));
                });
                var actions = mockConstruction(
                        ThreadPoolExecutor.class,
                        (pool, context) -> doReturn(true).when(pool).prestartCoreThread());
                var runtime = ParRuntime.builder().announcements(Runnable::run).build()) {
            var factory = timerFactory.get(1, SECONDS);
            assertThat(TtlExecutors.getDisableInheritableThreadFactory(factory)).isSameAs(factory);
            assertThat(TtlExecutors.unwrap(factory)).isNotNull().isNotSameAs(factory);
            var replacement = new CompletableFuture<String>();
            factory.newThread(() -> replacement.complete(ttl.get())).start();
            assertThat(replacement.get(5, SECONDS)).isNull();
            verify(timers.constructed().get(0), never()).submit(any(Runnable.class));
            verify(actions.constructed().get(0)).prestartCoreThread();
            verify(actions.constructed().get(0), never()).execute(any(Runnable.class));
            assertThat(observed.get(5, SECONDS)).isNull();
            assertThat(ttl.get()).isEqualTo("builder");
        } finally {
            ttl.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedDeadlineWorkerExitsWhileTheApplicationOwnsTheExceptionMonitor(boolean fallback) throws Exception {
        var refusal = new AssertionError("interrupt denied");
        try (var runtime = ParRuntime.builder().build();
                var workers = new PreparedStates.RefusingWorkers(refusal);
                var log = new FailureLog(ParRuntime.class)) {
            workers.start();
            if (fallback) {
                ((ThreadPoolExecutor) runtime.releases()).shutdown();
            }
            var task = workers.tasks.get(0);
            var started = new CompletableFuture<Thread>();
            var worker = CancellationFailureProbe.whileLocked(refusal, () -> {
                runtime.timeoutScheduler()
                        .schedule(
                                () -> {
                                    started.complete(Thread.currentThread());
                                    task.cancel(true);
                                },
                                0,
                                NANOSECONDS)
                        .get(5, SECONDS);
                var thread = started.get(5, SECONDS);
                thread.join(1000);
                assertThat(thread.isAlive()).isFalse();
                return thread;
            });
            assertThat(task).isCancelled();
            assertThat(log.messages()).containsExactly("Runtime service worker failed with java.lang.AssertionError");
            var report = log.records().get(0);
            assertThat(report.getLevel()).isEqualTo(Level.WARNING);
            assertThat(report.getThreadID()).isEqualTo((int) worker.getId());
        }
    }

    @Test
    void aCheckedDeadlineRefusalReachesTheLoggerBeforePoolWrapping() throws Exception {
        var checked = new java.io.IOException("private worker detail");
        try (var runtime = ParRuntime.builder().build();
                var workers = new PreparedStates.RefusingWorkers(checked);
                var log = new FailureLog(ParRuntime.class)) {
            workers.start();
            var task = workers.tasks.get(0);
            var pool = (ThreadPoolExecutor) runtime.releases();
            runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                task.cancel(true);
                            },
                            0,
                            NANOSECONDS)
                    .get(5, SECONDS);
            pool.shutdown();
            assertThat(pool.awaitTermination(5, SECONDS)).isTrue();
            assertThat(task).isCancelled();
            assertThat(log.messages()).containsExactly("Deadline action failed with java.io.IOException");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStartupHandoffShutsDownBothPools(boolean timeout) throws Exception {
        Exception cause = timeout ? new TimeoutException("startup") : new Exception("checked factory failure");
        try (var timers = mockConstruction(
                        ScheduledThreadPoolExecutor.class,
                        (timer, context) -> doReturn(true).when(timer).prestartCoreThread());
                var actions = mockConstruction(ThreadPoolExecutor.class);
                var probes = mockConstruction(
                        FutureTask.class,
                        (probe, context) -> doThrow(timeout ? cause : new ExecutionException(cause))
                                .when(probe)
                                .get(SECONDS.toNanos(10), NANOSECONDS))) {
            assertThatThrownBy(() -> ParRuntime.builder()
                            .announcements(Runnable::run)
                            .build()
                            .close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasCause(cause);
            if (timeout) {
                verify(probes.constructed().get(0)).cancel(false);
            }
            verify(timers.constructed().get(0)).shutdown();
            verify(timers.constructed().get(0), never()).shutdownNow();
            verify(actions.constructed().get(0)).shutdown();
        }
    }

    private enum Startup {
        INHERITANCE_FAILURE,
        WORKER_FAILURE,
        SUCCESS,
        TIMEOUT
    }

    @ParameterizedTest
    @CsvSource({
        "INHERITANCE_FAILURE, false", "INHERITANCE_FAILURE, true",
        "WORKER_FAILURE, false", "WORKER_FAILURE, true",
        "SUCCESS, false", "SUCCESS, true",
        "TIMEOUT, false", "TIMEOUT, true"
    })
    void interruptRestorationPreservesStartup(Startup result, boolean refuse) throws Exception {
        var finished = new CompletableFuture<Void>();
        var caller = new PreparedStates.StartupCaller(refuse) {
            @Override
            public void run() {
                try {
                    if (result == Startup.INHERITANCE_FAILURE) {
                        checkInterruptedInheritance(this::signal);
                    } else {
                        checkInterruptedWait(result, this::signal, () -> {
                            assertThat(restores).isOne();
                            assertThat(isInterrupted()).isEqualTo(!refuse);
                        });
                    }
                    // A successful close independently defers a pending flag through service locks.
                    assertThat(restores).isEqualTo(result == Startup.SUCCESS && !refuse ? 2 : 1);
                    assertThat(isInterrupted()).isEqualTo(!refuse);
                    finished.complete(null);
                } catch (Throwable failure) {
                    finished.completeExceptionally(failure);
                }
            }
        };
        caller.start();
        caller.join(15000);
        assertThat(caller.isAlive()).isFalse();
        finished.get(1, SECONDS);
    }

    private static void checkInterruptedInheritance(Runnable signal) {
        var failure = new IllegalStateException("timer refused");
        var local = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String parent) {
                assertThat(Thread.interrupted()).isTrue();
                throw failure;
            }
        };
        var builder = ParRuntime.builder().announcements(Runnable::run);
        local.set("builder");
        try {
            signal.run();
            assertThatThrownBy(() -> builder.build().close()).isSameAs(failure);
        } finally {
            local.remove();
        }
    }

    private static void checkInterruptedWait(Startup result, Runnable signal, Runnable checkBuild) throws Exception {
        var failure = new IllegalStateException("worker refused");
        var clock = new ManualClock();
        var budget = Stopwatch.createStarted(clock.ticker());
        var waits = new ArrayList<Long>();
        // Control when the real FutureTask completes. Each pending get consumes a real interrupt.
        var pending = new FutureTask<Throwable>(() -> result == Startup.WORKER_FAILURE ? failure : null);
        var borrowed = MoreExecutors.newDirectExecutorService();
        try (var watches = mockStatic(Stopwatch.class);
                var timers = mockConstruction(
                        ScheduledThreadPoolExecutor.class,
                        (timer, context) -> doReturn(true).when(timer).prestartCoreThread());
                var actions = mockConstruction(ThreadPoolExecutor.class);
                var probes = mockConstruction(
                        FutureTask.class,
                        (probe, context) -> doAnswer(invocation -> {
                                    long remaining = invocation.getArgument(0);
                                    waits.add(remaining);
                                    if (waits.size() == 1) {
                                        clock.advanceWithoutFiring(Duration.ofSeconds(3));
                                        signal.run();
                                    } else if (result != Startup.TIMEOUT) {
                                        pending.run();
                                    } else {
                                        assertThat(waits).hasSizeLessThanOrEqualTo(3);
                                        clock.advanceWithoutFiring(Duration.ofSeconds(7));
                                        signal.run();
                                    }
                                    return pending.get(remaining, NANOSECONDS);
                                })
                                .when(probe)
                                .get(anyLong(), eq(NANOSECONDS)))) {
            watches.when(() -> {
                        var unused = Stopwatch.createUnstarted();
                    })
                    .thenReturn(budget);
            var builder = ParRuntime.builder()
                    .register(ParId.of("borrowed"), borrowed)
                    .announcements(Runnable::run);
            if (result == Startup.SUCCESS) {
                try (var runtime = builder.build()) {
                    checkBuild.run();
                    assertThat(runtime.timeoutScheduler().isShutdown()).isFalse();
                }
            } else {
                var thrown = assertThatThrownBy(() -> builder.build().close());
                if (result == Startup.WORKER_FAILURE) {
                    thrown.isSameAs(failure);
                } else {
                    thrown.isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(TimeoutException.class);
                    verify(probes.constructed().get(0)).cancel(false);
                }
                verify(timers.constructed().get(0)).shutdown();
                verify(actions.constructed().get(0)).shutdown();
            }
            assertThat(borrowed.isShutdown()).isFalse();
            if (result == Startup.TIMEOUT) {
                assertThat(waits).containsExactly(SECONDS.toNanos(10), SECONDS.toNanos(7), 0L);
            } else {
                assertThat(waits).containsExactly(SECONDS.toNanos(10), SECONDS.toNanos(7));
            }
        } finally {
            borrowed.shutdownNow();
        }
    }

    @Test
    void aLateWorkerCannotPassWhenTheBuilderObservesAnAlreadyFinishedProbe() {
        var clock = new ManualClock();
        var budget = Stopwatch.createUnstarted(clock.ticker());
        try (var watches = mockStatic(Stopwatch.class);
                var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (timer, context) -> {
                    var factory = (ThreadFactory) context.arguments().get(1);
                    doAnswer(invocation -> {
                                var worker = factory.newThread(() -> {});
                                clock.advanceWithoutFiring(Duration.ofSeconds(11));
                                worker.start();
                                worker.join(5000);
                                assertThat(worker.isAlive()).isFalse();
                                return true;
                            })
                            .when(timer)
                            .prestartCoreThread();
                })) {
            watches.when(() -> {
                        var unused = Stopwatch.createUnstarted();
                    })
                    .thenReturn(budget);
            assertThatThrownBy(() -> ParRuntime.builder()
                            .announcements(Runnable::run)
                            .build()
                            .close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(TimeoutException.class);
            assertThat(budget.isRunning()).isTrue();
            verify(timers.constructed().get(0)).shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusingToStartEitherThreadPreventsAdmission(boolean timerStarts) {
        try (var timers = mockConstruction(
                        ScheduledThreadPoolExecutor.class,
                        (timer, context) -> doAnswer(invocation -> {
                                    if (timerStarts) {
                                        var factory = (ThreadFactory)
                                                context.arguments().get(1);
                                        factory.newThread(() -> {}).start();
                                    }
                                    return timerStarts;
                                })
                                .when(timer)
                                .prestartCoreThread());
                var actions = mockConstruction(
                        ThreadPoolExecutor.class,
                        (pool, context) -> doReturn(false).when(pool).prestartCoreThread())) {
            assertThatThrownBy(() -> ParRuntime.builder()
                            .announcements(Runnable::run)
                            .build()
                            .close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(timerStarts ? "worker did not start" : "timer did not start");
            verify(timers.constructed().get(0)).shutdown();
            verify(actions.constructed().get(0)).shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void workerStartupRecordsExpiryEvenBeforeTheBuilderChecks(long offset) {
        var clock = new ManualClock();
        var budget = Stopwatch.createStarted(clock.ticker());
        var actions = mock(ThreadPoolExecutor.class);
        doAnswer(invocation -> {
                    clock.advanceWithoutFiring(Duration.ofSeconds(10).plusNanos(offset));
                    return true;
                })
                .when(actions)
                .prestartCoreThread();

        Throwable failure = ParRuntimeDeadlines.startWorker(actions, budget);
        if (offset < 0) {
            assertThat(failure).isNull();
        } else {
            assertThat(failure).isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(TimeoutException.class);
        }
    }

    @Test
    void aPermanentRefusalToCreateActionWorkersFailsStartup() {
        var renderings = new AtomicInteger();
        var refused = new IllegalStateException("cannot inherit twice") {
            @Override
            public String getLocalizedMessage() {
                renderings.incrementAndGet();
                return "unexpected rendering";
            }
        };
        var hostile = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String parent) {
                if (parent.equals("timer")) {
                    throw refused;
                }
                return "timer";
            }
        };
        hostile.set("startup");
        try {
            assertThatThrownBy(() -> ParRuntime.builder().build().close()).isSameAs(refused);
            assertThat(renderings).hasValue(0);
        } finally {
            hostile.remove();
        }
    }

    @Test
    void aDisposableGroupIsRejectedBeforeAnyThreadReservation() throws Exception {
        var group = new ThreadGroup("disposable");
        group.setDaemon(true);
        var copies = new AtomicInteger();
        var failure = new CompletableFuture<Throwable>();
        var owner = new Thread(
                group,
                () -> {
                    var hostile = new InheritableThreadLocal<String>() {
                        @Override
                        protected String childValue(String parent) {
                            copies.incrementAndGet();
                            throw new IllegalStateException("reserved a thread");
                        }
                    };
                    hostile.set("startup");
                    try {
                        ParRuntime.builder().build().close();
                        failure.complete(null);
                    } catch (Throwable thrown) {
                        failure.complete(thrown);
                    } finally {
                        hostile.remove();
                    }
                },
                "owner");
        owner.start();
        owner.join(5000);
        assertThat(owner.isAlive()).isFalse();
        assertThat(copies).hasValue(0);
        assertThat(failure.get(1, SECONDS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("thread group");
    }

    @Test
    void refusedTimerStartupFailsConstructionAndLeavesBorrowedServicesAlone() {
        var refused = new IllegalStateException("timer refused");
        var hostile = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String parent) {
                throw refused;
            }
        };
        var borrowed = MoreExecutors.newDirectExecutorService();
        var builder =
                ParRuntime.builder().register(ParId.of("borrowed"), borrowed).announcements(Runnable::run);
        var clock = new ManualClock();
        hostile.set("startup");
        try {
            assertThatThrownBy(() -> builder.build().close()).isSameAs(refused);
            try (var injected = builder.timeoutScheduler(clock.scheduler()).build()) {
                assertThat(injected.timeoutScheduler()).isSameAs(clock.scheduler());
            }
            assertThat(clock.scheduler().isShutdown()).isFalse();
            assertThat(borrowed.isShutdown()).isFalse();
        } finally {
            hostile.remove();
            borrowed.shutdownNow();
        }
    }

    @Test
    void deadlineWorkersDoNotInheritTheFirstRequestOrStartupTtl() throws Exception {
        var request = new InheritableThreadLocal<String>();
        var ttl = new TransmittableThreadLocal<String>();
        ttl.set("startup");
        try (var runtime = ParRuntime.builder().build()) {
            assertThat(ttl.get()).isEqualTo("startup");
            request.set("first");
            ttl.set("first");
            runtime.group("first", Duration.ofHours(1))
                    .adopt(TaskKey.<String>named("ready"), Futures.immediateFuture("ready"))
                    .runAll()
                    .orThrow();
            // An agent can replay the submitting thread's TTL even on a prestarted worker.
            ttl.remove();
            assertThat(deadlineContext(runtime, request, ttl)).isEqualTo("null/null");
            request.set("second");
            ttl.set("second");
            assertThat(deadlineContext(runtime, request, ttl))
                    .isEqualTo(TtlAgent.isTtlAgentLoaded() ? "null/second" : "null/null");
            assertThat(request.get()).isEqualTo("second");
            assertThat(ttl.get()).isEqualTo("second");
        } finally {
            request.remove();
            ttl.remove();
        }
    }

    private static String deadlineContext(ParRuntime runtime, ThreadLocal<String> request, ThreadLocal<String> ttl)
            throws Exception {
        var observed = new CompletableFuture<String>();
        runtime.timeoutScheduler()
                .schedule(
                        () -> {
                            observed.complete(request.get() + "/" + ttl.get());
                        },
                        0,
                        NANOSECONDS)
                .get(5, SECONDS);
        return observed.get(5, SECONDS);
    }

    @Test
    void firstDeadlineNeverCopiesRequestStateAfterEnqueueing() throws Exception {
        var hostile = PreparedStates.nonInheritableRequest();
        try (var runtime = ParRuntime.builder().build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            hostile.set("request");
            try {
                runtime.group("first", Duration.ofHours(1))
                        .adopt(TaskKey.<String>named("ready"), Futures.immediateFuture("ready"))
                        .runAll()
                        .orThrow();
                assertThat(timer.getQueue()).isEmpty();
                runtime.close();
                assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
            } finally {
                hostile.remove();
                timer.shutdownNow();
            }
        }
    }

    @Test
    void aFailedHandleInstallationReleasesTheQueuedTimer() throws Exception {
        try (var runtime = ParRuntime.builder().build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            var failure = new OutOfMemoryError("timer handle allocation failed");
            try (var ignored = mockConstruction(DeadlineDispatch.class, (value, context) -> {
                throw failure;
            })) {
                assertThatThrownBy(() ->
                                runtime.timeoutScheduler().schedule(() -> {}, 1, java.util.concurrent.TimeUnit.DAYS))
                        .hasRootCause(failure);
            }
            runtime.close();
            assertThat(timer.getQueue()).isEmpty();
            assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void retryDeliversTheTimeoutAfterACheckpointBeatsTheAlarm(JoinPolicy policy) throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 1L, clock.ticker(), clock.scheduler());
        var first = SettableFuture.<String>create();
        var sibling = SettableFuture.<String>create();
        var joined = ScopeJoin.bind(
                token, List.of(first, sibling), Futures.immediateVoidFuture(), clock.scheduler(), policy);
        var aborts = new AtomicInteger();
        var hooks = new CancellationHooks(token, "sibling");
        hooks.addAbort(aborts::incrementAndGet);
        clock.advanceWithoutFiring(Duration.ofNanos(1));
        token.confirmDeadline();
        first.setException(new CancellationException("checkpoint"));
        assertThat(token.state()).isEqualTo(CancellationToken.State.TIMEOUT);
        assertThat(sibling.isDone()).isFalse();
        assertThat(aborts).hasValue(0);

        try (var runtime = ParRuntime.builder().build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            var detector = timer.submit(Thread::currentThread).get(5, SECONDS);
            var actions = PreparedStates.idleActionPool(runtime);
            var factory = actions.getThreadFactory();
            var attempts = new AtomicInteger();
            actions.setThreadFactory(worker -> {
                int attempt = attempts.incrementAndGet();
                if (attempt == 1) {
                    throw new OutOfMemoryError("unable to create native thread");
                }
                if (attempt == 2) {
                    throw new IllegalStateException("context copy failed");
                }
                return factory.newThread(worker);
            });
            var delivery = new CompletableFuture<Thread>();
            var calls = new AtomicInteger();
            // Release the already due alarm through the production dispatcher.
            var dispatch = runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                calls.incrementAndGet();
                                clock.advance(Duration.ZERO);
                                delivery.complete(Thread.currentThread());
                            },
                            0,
                            NANOSECONDS);
            dispatch.get(5, SECONDS);
            assertThat(delivery.get(5, SECONDS)).isNotSameAs(detector);
            assertThatThrownBy(() -> sibling.get(5, SECONDS)).isInstanceOf(CancellationException.class);
            assertThat(joined.isDone()).isTrue();
            assertThat(aborts).hasValue(1);
            assertThat(token.state()).isEqualTo(CancellationToken.State.TIMEOUT);
            runtime.close();
            assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
            assertThat(actions.awaitTermination(5, SECONDS)).isTrue();
            assertThat(calls).hasValue(1);
            assertThat(attempts).hasValue(3);
        } finally {
            hooks.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void pendingInterruptionStaysOutsideTheTimerQueue(boolean fail, boolean refuse) throws Exception {
        var timer = mock(ScheduledExecutorService.class);
        var entry = mock(ScheduledFuture.class);
        var failure = new IllegalStateException("timer refused");
        var flags = new ArrayList<Boolean>();
        doAnswer(call -> {
                    flags.add(Thread.currentThread().isInterrupted());
                    if (fail) {
                        throw failure;
                    }
                    return entry;
                })
                .when(timer)
                .scheduleWithFixedDelay(any(Runnable.class), eq(0L), anyLong(), eq(NANOSECONDS));
        doAnswer(call -> {
                    flags.add(Thread.currentThread().isInterrupted());
                    return true;
                })
                .when(entry)
                .cancel(false);
        var finished = new CompletableFuture<Void>();
        var caller = new PreparedStates.StartupCaller(refuse) {
            @Override
            public void run() {
                try (var announcements = new Announcements(Runnable::run)) {
                    signal();
                    if (fail) {
                        assertThatThrownBy(
                                        () -> DeadlineDispatch.schedule(timer, () -> {}, announcements, 0, NANOSECONDS))
                                .isSameAs(failure);
                        assertThat(flags).containsExactly(false);
                    } else {
                        var handle = DeadlineDispatch.schedule(timer, () -> {}, announcements, 0, NANOSECONDS);
                        assertThat(Thread.interrupted()).isEqualTo(!refuse);
                        assertThat(restores).isOne();
                        signal();
                        assertThat(handle.cancel(false)).isTrue();
                        assertThat(flags).containsExactly(false, false);
                    }
                    assertThat(restores).isEqualTo(fail ? 1 : 2);
                    assertThat(Thread.interrupted()).isEqualTo(!refuse);
                    finished.complete(null);
                } catch (Throwable problem) {
                    finished.completeExceptionally(problem);
                }
            }
        };
        caller.start();
        caller.join(5000);
        assertThat(caller.isAlive()).isFalse();
        finished.get(1, SECONDS);
    }

    @Test
    void agentCapturePrecedesTheLastTransferOfPendingInterruption() {
        var timer = mock(ScheduledExecutorService.class);
        var entry = mock(ScheduledFuture.class);
        var copies = new AtomicInteger();
        var pending = new ArrayList<Boolean>();
        var local = new TransmittableThreadLocal<String>() {
            @Override
            public String copy(String value) {
                copies.incrementAndGet();
                Thread.currentThread().interrupt();
                return value;
            }
        };
        doAnswer(call -> {
                    // The agent's idempotent decoration must reuse this capture.
                    Runnable task = call.getArgument(0);
                    assertThat(TtlRunnable.get(task, false, true)).isSameAs(task);
                    pending.add(Thread.currentThread().isInterrupted());
                    return entry;
                })
                .when(timer)
                .scheduleWithFixedDelay(any(Runnable.class), eq(0L), anyLong(), eq(NANOSECONDS));
        try (var agent = mockStatic(TtlAgent.class);
                var announcements = new Announcements(Runnable::run)) {
            agent.when(TtlAgent::isTtlAgentLoaded).thenReturn(true);
            local.set("request");
            var handle = DeadlineDispatch.schedule(timer, () -> {}, announcements, 0, NANOSECONDS);
            boolean restored = Thread.interrupted();
            assertThat(handle.cancel(false)).isTrue();
            assertThat(copies).hasValue(1);
            assertThat(pending).containsExactly(false);
            assertThat(restored).isTrue();
        } finally {
            local.remove();
            Thread.interrupted();
        }
    }

    @Test
    void aHandoffBeforeHandlePublicationStopsTheRetryAndWarnsOnlyOnce() throws Exception {
        var timer = mock(ScheduledExecutorService.class);
        var entry = mock(ScheduledFuture.class);
        var attempts = new AtomicInteger();
        var warnings = new AtomicInteger();
        doAnswer(invocation -> {
                    Runnable attempt = invocation.getArgument(0);
                    attempt.run();
                    attempt.run();
                    attempt.run();
                    return entry;
                })
                .when(timer)
                .scheduleWithFixedDelay(any(Runnable.class), eq(0L), anyLong(), eq(NANOSECONDS));
        try (var announcements = new Announcements(message -> warnings.incrementAndGet())) {
            var handle = DeadlineDispatch.schedule(
                    timer,
                    () -> {
                        if (attempts.incrementAndGet() < 3) {
                            throw new IllegalStateException("worker unavailable");
                        }
                    },
                    announcements,
                    0,
                    NANOSECONDS);
            handle.get(5, SECONDS);
            assertThat(warnings).hasValue(1);
            assertThat(attempts).hasValue(3);
            org.mockito.Mockito.verify(entry).cancel(false);
        }
    }

    @Test
    void aFailedInstallationCannotLeaveAnOrphanDispatching() {
        var timer = mock(ScheduledExecutorService.class);
        var queued = new AtomicReference<Runnable>();
        var failure = new IllegalStateException("timer worker creation failed after enqueue");
        doAnswer(invocation -> {
                    queued.set(invocation.getArgument(0));
                    throw failure;
                })
                .when(timer)
                .scheduleWithFixedDelay(any(Runnable.class), eq(0L), anyLong(), eq(NANOSECONDS));
        var calls = new AtomicInteger();
        try (var announcements = new Announcements(Runnable::run)) {
            assertThatThrownBy(() ->
                            DeadlineDispatch.schedule(timer, calls::incrementAndGet, announcements, 0, NANOSECONDS))
                    .isSameAs(failure);
            assertThatThrownBy(com.google.common.base.Verify.verifyNotNull(queued.get())::run)
                    .isInstanceOf(CancellationException.class);
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void theHandleRetainsTheScheduledDelayAndOrdering() throws Exception {
        try (var runtime = ParRuntime.builder().build()) {
            var scheduler = runtime.timeoutScheduler();
            var first = scheduler.schedule(() -> {}, 1, java.util.concurrent.TimeUnit.HOURS);
            var second = scheduler.schedule(() -> {}, 2, java.util.concurrent.TimeUnit.HOURS);
            var raw = PreparedStates.deadlineTimer(runtime).schedule(() -> {}, 3, java.util.concurrent.TimeUnit.HOURS);
            try {
                assertThat(first.getDelay(SECONDS)).isBetween(3000L, 3600L);
                assertThat(first.compareTo(second)).isNegative();
                assertThat(second.compareTo(raw)).isNegative();
                assertThat(second.compareTo(first)).isPositive();
            } finally {
                first.cancel(false);
                second.cancel(false);
                raw.cancel(false);
            }
        }
    }

    @Test
    void cancellingDuringRetryReleasesTheTimer() throws Exception {
        try (var runtime = ParRuntime.builder().build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            var failed = new CountDownLatch(1);
            var calls = new AtomicInteger();
            PreparedStates.idleActionPool(runtime).setThreadFactory(worker -> {
                failed.countDown();
                throw new IllegalStateException("worker unavailable");
            });
            var pending = runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                calls.incrementAndGet();
                            },
                            0,
                            NANOSECONDS);
            assertThat(failed.await(5, SECONDS)).isTrue();
            // A subsequent timer command must still run while this worker is unavailable.
            assertThat(timer.submit(() -> true).get(5, SECONDS)).isTrue();
            assertThat(pending.cancel(false)).isTrue();
            assertThat(pending.isCancelled()).isTrue();
            runtime.close();
            assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void anAcceptedAlarmCanRetryWorkerCreationAfterOwnerShutdown() throws Exception {
        var release = new CountDownLatch(1);
        var workerCreations = new AtomicInteger();
        InheritableThreadLocal<String> marker = new InheritableThreadLocal<>() {
            @Override
            protected String childValue(String parent) {
                if (workerCreations.getAndIncrement() == 0) {
                    throw new IllegalStateException("first fallback worker refused");
                }
                return parent;
            }
        };
        try (var owner = ParRuntime.builder().build()) {
            var timer = PreparedStates.deadlineTimer(owner);
            var ready = new CompletableFuture<Thread>();
            var occupied = timer.submit(() -> {
                // Only this timer thread passes the marker to the fallback worker.
                marker.set("timer");
                ready.complete(Thread.currentThread());
                return release.await(10, SECONDS);
            });
            var detector = ready.get(5, SECONDS);
            var ran = new CompletableFuture<Thread>();
            var accepted = owner.timeoutScheduler()
                    .schedule(
                            () -> {
                                ran.complete(Thread.currentThread());
                            },
                            0,
                            NANOSECONDS);
            owner.close();
            release.countDown();
            assertThat(occupied.get(5, SECONDS)).isTrue();
            accepted.get(5, SECONDS);
            assertThat(ran.get(5, SECONDS)).isNotSameAs(detector);
            assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
            assertThat(workerCreations).hasValue(2);
        } finally {
            release.countDown();
        }
    }
}

package io.github.monadrome.parallelinscope;

import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

import com.alibaba.ttl.TransmittableThreadLocal;
import io.github.monadrome.parallelinscope.PreparedStates.ServiceThreads;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RuntimeServiceThreadsTest {
    @Test
    void onlyDiagnosticsStartAtBuildByDefault() throws Exception {
        var factory = new ServiceThreads();
        try (var runtime = ParRuntime.builder().serviceThreadFactory(factory).build()) {
            assertThat(factory.threads).hasSize(1);
            var timer = PreparedStates.deadlineTimer(runtime);
            var actions = (ThreadPoolExecutor) runtime.releases();
            assertThat(timer.getPoolSize()).isZero();
            assertThat(actions.getPoolSize()).isZero();
            var scheduler = runtime.timeoutScheduler();
            var distant = scheduler.schedule(() -> {}, 1, DAYS);
            try {
                assertThat(timer.getPoolSize()).isOne();
                assertThat(actions.getPoolSize()).isZero();
                assertThat(factory.threads).hasSize(2);
                var worker = new CompletableFuture<Thread>();
                scheduler
                        .schedule(
                                () -> {
                                    worker.complete(Thread.currentThread());
                                },
                                0,
                                NANOSECONDS)
                        .get(5, SECONDS);
                assertThat(worker.get(5, SECONDS)).isSameAs(factory.threads.get(2));
                assertThat(factory.callers)
                        .containsExactly(Thread.currentThread(), Thread.currentThread(), factory.threads.get(1));
            } finally {
                distant.cancel(false);
            }
        }
        for (Thread worker : factory.threads) {
            worker.join(3000);
            assertThat(worker.isAlive()).isFalse();
        }
    }

    @Test
    void prestartUsesTheRealPoolsDirectlyOnTheBuildingThread() throws Exception {
        var factory = new ServiceThreads();
        var builder = ParRuntime.builder().serviceThreadFactory(factory).prestartDeadlineThreads(true);
        try (var runtime = builder.build()) {
            var caller = Thread.currentThread();
            assertThat(factory.callers).containsExactly(caller, caller, caller);
            var timer = PreparedStates.deadlineTimer(runtime);
            assertThat(timer.getPoolSize()).isOne();
            assertThat(timer.getQueue()).isEmpty();
            assertThat(timer.submit(Thread::currentThread).get(5, SECONDS)).isSameAs(factory.threads.get(1));
            var actions = (ThreadPoolExecutor) runtime.releases();
            assertThat(actions.getPoolSize()).isOne();
            assertThat(actions.allowsCoreThreadTimeOut()).isTrue();
            assertThat(factory.threads).allMatch(Thread::isAlive);
        }
        try (var lazy = builder.prestartDeadlineThreads(false).build()) {
            assertThat(factory.threads).hasSize(4);
            assertThat(PreparedStates.deadlineTimer(lazy).getPoolSize()).isZero();
        }
    }

    @Test
    void concurrentFirstSchedulesCannotQueueBehindAFailingStart() throws Exception {
        var factory = new PreparedStates.FirstTimerRefusal();
        var callers = Executors.newFixedThreadPool(2);
        try (var runtime = ParRuntime.builder()
                .announcements(Runnable::run)
                .serviceThreadFactory(factory)
                .build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            var scheduler = runtime.timeoutScheduler();
            var first = callers.submit(() -> scheduler.schedule(() -> {}, 1, DAYS));
            try {
                assertThat(factory.entered.await(5, SECONDS)).isTrue();
                var contender = new CompletableFuture<Thread>();
                var second = callers.submit(() -> {
                    contender.complete(Thread.currentThread());
                    return scheduler.schedule(() -> {}, 1, DAYS);
                });
                var waiting = contender.get(5, SECONDS);
                org.awaitility.Awaitility.await()
                        .pollInSameThread()
                        .atMost(5, SECONDS)
                        .until(() -> second.isDone()
                                || waiting.getState() == Thread.State.BLOCKED
                                || waiting.getState() == Thread.State.WAITING);
                assertThat(timer.getQueue()).isEmpty();
                assertThat(second.isDone()).isFalse();
                factory.release.countDown();
                assertThatThrownBy(() -> first.get(5, SECONDS)).hasCause(factory.refused);
                var alarm = second.get(5, SECONDS);
                assertThat(factory.attempts).hasValue(2);
                assertThat(timer.getQueue()).hasSize(1);
                assertThat(timer.getPoolSize()).isOne();
                assertThat(alarm.cancel(false)).isTrue();
                assertThat(timer.getQueue()).isEmpty();
            } finally {
                factory.release.countDown();
                timer.shutdownNow();
            }
        } finally {
            callers.shutdownNow();
            assertThat(callers.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @Test
    @SuppressWarnings("NullAway") // Exercise the public null guard.
    void rejectsANullFactory() {
        assertThatThrownBy(() -> ParRuntime.builder().serviceThreadFactory(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void factorySeesOrdinaryConstructionAndAFailedDiagnosticStartDoesNotBlockDeadlines() throws Exception {
        var ttl = new TransmittableThreadLocal<String>();
        var seen = new java.util.ArrayList<String>();
        var factory = new ServiceThreads();
        ttl.set("owner");
        try (var runtime = ParRuntime.builder()
                .prestartDeadlineThreads(true)
                .serviceThreadFactory(command -> {
                    seen.add(ttl.get());
                    return seen.size() == 1 ? null : factory.newThread(command);
                })
                .build()) {
            assertThat(seen).containsExactly("owner", "owner", "owner");
            assertThat(ttl.get()).isEqualTo("owner");
            var timer = PreparedStates.deadlineTimer(runtime);
            assertThat(timer.getPoolSize()).isOne();
            assertThat(((ThreadPoolExecutor) runtime.releases()).getPoolSize()).isOne();
        } finally {
            ttl.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedFirstStartLeavesNoAlarmAndCanBeRetried(boolean returnsNull) throws Exception {
        var factory = new ServiceThreads();
        var starts = new AtomicInteger();
        var refusal = new IllegalStateException("first start");
        ThreadFactory failOnce = command -> {
            if (starts.getAndIncrement() == 0) {
                if (returnsNull) return null;
                throw refusal;
            }
            return factory.newThread(command);
        };
        try (var runtime = ParRuntime.builder()
                .announcements(Runnable::run)
                .serviceThreadFactory(failOnce)
                .build()) {
            var scheduler = runtime.timeoutScheduler();
            var timer = PreparedStates.deadlineTimer(runtime);
            var failure = assertThatThrownBy(() -> scheduler.schedule(() -> {}, 1, DAYS));
            if (returnsNull) {
                failure.isInstanceOf(IllegalStateException.class).hasMessageContaining("factory");
            } else {
                failure.isSameAs(refusal);
            }
            assertThat(timer.getQueue()).isEmpty();
            assertThat(starts).hasValue(1);
            var retry = scheduler.schedule(() -> {}, 1, DAYS);
            assertThat(timer.getPoolSize()).isOne();
            assertThat(retry.cancel(false)).isTrue();
            assertThat(timer.getQueue()).isEmpty();
            runtime.close();
            assertThat(timer.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedActionPrestartRetiresBothServices(boolean returnsNull) throws Exception {
        var factory = new ServiceThreads();
        var refusal = new IllegalArgumentException("worker refused");
        ThreadFactory failThird = command -> {
            if (factory.threads.size() == 2) {
                if (returnsNull) return null;
                throw refusal;
            }
            return factory.newThread(command);
        };
        var failure = assertThatThrownBy(() -> ParRuntime.builder()
                .serviceThreadFactory(failThird)
                .prestartDeadlineThreads(true)
                .build()
                .close());
        if (returnsNull) {
            failure.isInstanceOf(IllegalStateException.class).hasMessageContaining("factory");
        } else {
            failure.isSameAs(refusal);
        }
        assertThat(factory.threads).hasSize(2);
        for (Thread thread : factory.threads) {
            thread.join(3000);
            assertThat(thread.isAlive()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusalFromEitherPoolRollsBackBoth(boolean timerStarts) {
        try (var timers = mockConstruction(
                        ScheduledThreadPoolExecutor.class,
                        (pool, context) -> doReturn(timerStarts).when(pool).prestartCoreThread());
                var actions = mockConstruction(ThreadPoolExecutor.class)) {
            assertThatThrownBy(() -> ParRuntime.builder()
                            .prestartDeadlineThreads(true)
                            .build()
                            .close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(timerStarts ? "worker" : "timer");
            verify(timers.constructed().get(0)).shutdown();
            verify(actions.constructed().get(0)).shutdown();
        }
    }

    @Test
    void aReservedWorkerDoesNotProveTimerStartup() {
        // During Thread.start on JDK 8 through 17 the pool already counts the worker.
        // A nested start sees this reservation even if the original start will fail.
        try (var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (pool, context) -> {
                    doReturn(1).when(pool).getPoolSize();
                    doReturn(false).when(pool).prestartCoreThread();
                });
                var runtime = ParRuntime.builder().announcements(Runnable::run).build()) {
            assertThatThrownBy(() -> runtime.timeoutScheduler().schedule(() -> {}, 1, DAYS))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("timer");
            verify(timers.constructed().get(0)).prestartCoreThread();
        }
    }

    @Test
    void aReentrantFirstStartCannotPoisonLaterSchedules() throws Exception {
        var scheduler = new AtomicReference<java.util.concurrent.ScheduledExecutorService>();
        var starts = new AtomicInteger();
        var factory = new ServiceThreads();
        ThreadFactory reentrant = command -> {
            if (starts.incrementAndGet() == 1) {
                // The JDK reserved its core worker, but the factory has not returned it yet.
                com.google.common.base.Verify.verifyNotNull(scheduler.get())
                        .schedule(() -> {}, 1, DAYS)
                        .cancel(false);
            }
            return factory.newThread(command);
        };
        try (var runtime = ParRuntime.builder()
                .announcements(Runnable::run)
                .serviceThreadFactory(reentrant)
                .build()) {
            var timer = PreparedStates.deadlineTimer(runtime);
            scheduler.set(runtime.timeoutScheduler());
            assertThatThrownBy(() -> runtime.timeoutScheduler().schedule(() -> {}, 1, DAYS))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(timer.getQueue()).isEmpty();
            var retry = runtime.timeoutScheduler().schedule(() -> {}, 1, DAYS);
            assertThat(retry.cancel(false)).isTrue();
            assertThat(starts).hasValue(2);
            assertThat(timer.getPoolSize()).isOne();
            assertThat(timer.getQueue()).isEmpty();
        }
    }

    @Test
    void refusingAReplacementPreservesTheActionFailureForTheCustomHandler() throws Exception {
        var starts = new AtomicInteger();
        var failure = new AssertionError("action failed");
        var uncaught = new CompletableFuture<Throwable>();
        var factory = new ServiceThreads();
        ThreadFactory refusingReplacement = command -> {
            if (starts.incrementAndGet() > 2) {
                return null;
            }
            Thread worker = factory.newThread(command);
            worker.setUncaughtExceptionHandler((thread, thrown) -> uncaught.complete(thrown));
            return worker;
        };
        try (var runtime = ParRuntime.builder()
                .announcements(Runnable::run)
                .serviceThreadFactory(refusingReplacement)
                .build()) {
            Runnable alarm = () -> {
                throw failure;
            };
            runtime.timeoutScheduler().schedule(alarm, 0, NANOSECONDS).get(5, SECONDS);
            assertThat(uncaught.get(5, SECONDS)).isSameAs(failure);
            assertThat(starts).hasValue(3);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void factoryRefusalDuringDispatchRetriesInsteadOfStartingAFallback(boolean nullAfterRejection) throws Exception {
        var starts = new AtomicInteger();
        var warnings = new AtomicInteger();
        var factory = new ServiceThreads();
        try (var runtime = ParRuntime.builder()
                .announcements(message -> warnings.incrementAndGet())
                .serviceThreadFactory(command -> {
                    int attempt = starts.incrementAndGet();
                    if (attempt == 2) {
                        throw new RejectedExecutionException("worker refused");
                    }
                    // Immediate success exposes an incorrect fallback on the first rejection.
                    if (attempt == 3 && nullAfterRejection) {
                        return null;
                    }
                    return factory.newThread(command);
                })
                .build()) {
            var fired = new CompletableFuture<Thread>();
            runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                fired.complete(Thread.currentThread());
                            },
                            0,
                            NANOSECONDS)
                    .get(5, SECONDS);
            assertThat(fired.get(5, SECONDS)).isSameAs(factory.threads.get(1));
            assertThat(warnings).hasValue(1);
            assertThat(starts).hasValue(nullAfterRejection ? 4 : 3);
            assertThat(((ThreadPoolExecutor) runtime.releases()).getPoolSize()).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ordinaryInterruptSurvivesBuildScheduleAndRemoval(boolean prestart) {
        var caller = Thread.currentThread();
        caller.interrupt();
        try (var runtime =
                ParRuntime.builder().prestartDeadlineThreads(prestart).build()) {
            boolean built = caller.isInterrupted();
            var alarm = runtime.timeoutScheduler().schedule(() -> {}, 1, DAYS);
            boolean scheduled = caller.isInterrupted();
            boolean cancelled = alarm.cancel(false);
            boolean removed = Thread.interrupted();
            assertThat(built).isTrue();
            assertThat(scheduled).isTrue();
            assertThat(cancelled).isTrue();
            assertThat(removed).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serviceFactoryLeavesBusinessExecutionAndTtlWithTheRegisteredExecutor(boolean prestart) throws Exception {
        var factory = new ServiceThreads();
        var id = ParId.of("business");
        var ttl = new TransmittableThreadLocal<String>();
        var business = Executors.newSingleThreadExecutor();
        try {
            var executorThread = business.submit(Thread::currentThread).get(5, SECONDS);
            ttl.set("builder");
            try (var runtime = ParRuntime.builder()
                    .register(id, business)
                    .serviceThreadFactory(factory)
                    .prestartDeadlineThreads(prestart)
                    .build()) {
                var key = TaskKey.<String>named("member");
                var group = runtime.group("context", Duration.ofSeconds(5)).par(key, runtime.par(id), () -> {
                    assertThat(Thread.currentThread()).isSameAs(executorThread);
                    return ttl.get();
                });
                ttl.set("admission");
                assertThat(group.runAll().valuesOrThrow().valueOf(key)).isEqualTo("admission");
                assertThat(ttl.get()).isEqualTo("admission");
                assertThat(factory.threads).doesNotContain(executorThread);
            }
            assertThat(business.isShutdown()).isFalse();
        } finally {
            ttl.remove();
            business.shutdownNow();
        }
    }
}

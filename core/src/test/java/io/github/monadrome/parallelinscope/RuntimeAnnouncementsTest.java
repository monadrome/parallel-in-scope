package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.alibaba.ttl.TransmittableThreadLocal.Transmitter;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.Terminal;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercise actual runtime workers, including the application code that thread creation can run. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RuntimeAnnouncementsTest {
    private static final Logger LOG = Logger.getLogger(ParRuntime.class.getName());

    /** A cancelled task may hold a resource needed by application code on the caller. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void zeroGraceReturnsBeforeTheCancelledWorkerReleasesTheCallersContext(boolean customThread) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        SettableFuture<Void> cancel = SettableFuture.create();
        CompletableFuture<Boolean> inheritedBeforeReturn = new CompletableFuture<>();
        InheritableThreadLocal<String> request = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                inheritedBeforeReturn.complete(true);
                assertThat(Uninterruptibles.awaitUninterruptibly(exited, 10, TimeUnit.SECONDS))
                        .isTrue();
                return value;
            }
        };
        ExecutorService caller = Executors.newSingleThreadExecutor(command -> new Thread(command) {
            @Override
            public boolean isInterrupted() {
                if (customThread && entered.getCount() == 0 && request.get() != null) {
                    inheritedBeforeReturn.complete(true);
                    assertThat(Uninterruptibles.awaitUninterruptibly(exited, 10, TimeUnit.SECONDS))
                            .isTrue();
                }
                return super.isInterrupted();
            }
        });
        ParId id = ParId.of("caller-context");
        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            // Only warning delivery would need a new worker during the terminal call.
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            runtime.timeoutScheduler().schedule(() -> {}, 1, TimeUnit.DAYS).cancel(false);
            Future<ScopeTermination> result = caller.submit(() -> {
                request.set("held");
                try {
                    return Terminal.BATCH.run(runtime.par(id), cancel, Duration.ZERO, () -> {
                        entered.countDown();
                        assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                                .isTrue();
                        exited.countDown();
                        return "late";
                    });
                } finally {
                    request.remove();
                    inheritedBeforeReturn.complete(false);
                }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cancel.set(null)).isTrue();
            assertThat(inheritedBeforeReturn.get(5, TimeUnit.SECONDS))
                    .as("a diagnostic must not call application hooks on the terminal caller")
                    .isFalse();
            assertThat(result.get(5, TimeUnit.SECONDS).kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(exited.getCount()).isOne();
        } finally {
            release.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastCompletionReportsShutdownFailureWhileTheChannelIsOpen(boolean timerFails) throws Exception {
        ExecutorService service = mock(ScheduledExecutorService.class);
        SecurityException failure = new SecurityException("service");
        ParRuntime owner = ParRuntime.builder().build();
        ExecutorService original = (ExecutorService) owner.releases();
        doAnswer(call -> {
                    if (!timerFails) {
                        original.shutdown();
                    }
                    throw failure;
                })
                .when(service)
                .shutdown();
        SettableFuture<Void> last = SettableFuture.create();
        Thread caller = Thread.currentThread();
        AtomicBoolean loggedOnCaller = new AtomicBoolean();
        CompletableFuture<LogRecord> seen = new CompletableFuture<>();
        var announcer = new CompletableFuture<Thread>();
        Handler handler = mock(Handler.class);
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("Runtime service shutdown failed")) {
                        loggedOnCaller.set(Thread.currentThread() == caller);
                        announcer.complete(Thread.currentThread());
                        seen.complete(record);
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        LOG.addHandler(handler);
        try (ParRuntime runtime = owner;
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(
                        runtime, timerFails ? "timerService" : "timeoutActionPool", service);
                var log = new FailureLog(ParRuntime.class)) {
            runtime.whileOpen(() -> {
                runtime.trackAdmission(last, ExecutionExitTracker.empty());
                return null;
            });
            runtime.close();
            assertThat(last.set(null)).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            LogRecord report = seen.get(3, TimeUnit.SECONDS);
            assertThat(loggedOnCaller).isFalse();
            Thread worker = announcer.get(3, TimeUnit.SECONDS);
            worker.join(3000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(log.messages()).containsExactly(report.getMessage());
            assertThat(report.getLevel()).isEqualTo(Level.WARNING);
            assertThat(report.getThrown()).isNull();
            assertThat(report.getMessage())
                    .isEqualTo("Runtime service shutdown failed with "
                            + failure.getClass().getName());
        } finally {
            LOG.removeHandler(handler);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastCompletionHandsOffBothShutdownFailuresBeforeRetiringTheWorker(boolean firstWarningFails) throws Exception {
        var timer = mock(ScheduledExecutorService.class);
        var actions = mock(ExecutorService.class);
        doThrow(new AssertionError("timer")).when(timer).shutdown();
        doThrow(new SecurityException("actions")).when(actions).shutdown();
        var last = SettableFuture.<Void>create();
        var notified = new AtomicBoolean();
        var worker = new CompletableFuture<Thread>();
        var release = new CountDownLatch(1);
        var handler = mock(Handler.class);
        var secondStartedClear = new AtomicBoolean();
        doAnswer(call -> {
                    Thread.currentThread().interrupt();
                    if (firstWarningFails) {
                        throw new AssertionError("first warning");
                    }
                    return null;
                })
                .doAnswer(call -> {
                    secondStartedClear.set(!Thread.currentThread().isInterrupted());
                    return null;
                })
                .when(handler)
                .publish(any());
        try (var channel = PreparedStates.delayedAnnouncements(worker, release);
                var selected = PreparedStates.useAnnouncements(channel);
                var runtime = ParRuntime.builder().build();
                var timerCleanup = PreparedStates.replaceRuntimeService(runtime, "timerService", timer);
                var actionsCleanup = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions);
                var log = new FailureLog(ParRuntime.class)) {
            LOG.addHandler(handler);
            runtime.whileOpen(() -> {
                runtime.trackAdmission(last, ExecutionExitTracker.empty());
                return null;
            });
            last.addListener(() -> notified.set(true), Runnable::run);
            runtime.close();
            assertThat(last.set(null)).isTrue();
            assertThat(notified).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            assertThat(log.records()).isEmpty();
            release.countDown();
            var thread = worker.get(3, TimeUnit.SECONDS);
            thread.join(3000);
            assertThat(thread.isAlive()).isFalse();
            assertThat(secondStartedClear).isTrue();
            assertThat(log.messages())
                    .containsExactly(
                            "Runtime service shutdown failed with java.lang.AssertionError",
                            "Timeout action pool shutdown failed with java.lang.SecurityException");
            assertThat(log.records()).allSatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.WARNING);
                assertThat(record.getThreadID()).isEqualTo((int) thread.getId());
            });
        } finally {
            release.countDown();
            LOG.removeHandler(handler);
        }
    }

    @Test
    void aWarningNeedsNoSecondGenerationOfInheritedState() throws Exception {
        AtomicInteger childCopies = new AtomicInteger();
        InheritableThreadLocal<String> hostile = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                if (childCopies.incrementAndGet() > 1) {
                    throw new SecurityException("descendant refused");
                }
                return value;
            }
        };
        ThreadFactory factory = new ThreadFactoryBuilder().setDaemon(true).build();
        CountDownLatch logged = new CountDownLatch(1);
        hostile.set("startup");
        try (Announcements channel = Announcements.isolated(factory)) {
            channel.deliver(logged::countDown);
            assertThat(logged.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(childCopies).hasValue(1);
        } finally {
            hostile.remove();
        }
    }

    /** Retirement and delivery use the same slot. A blocked handler keeps it until it exits. */
    @Test
    void retirementWhileBusyCannotReopenAWarningAfterTheHandlerReturns() throws Exception {
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        try (Announcements announcements = PreparedStates.recordingAnnouncements(worker)) {
            announcements.deliver(() -> {
                deliveries.incrementAndGet();
                entered.countDown();
                assertThat(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS))
                        .isTrue();
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            announcements.deliver(deliveries::incrementAndGet);
            announcements.close();
            release.countDown();
            Thread thread = worker.get(5, TimeUnit.SECONDS);
            thread.join(3000);
            assertThat(thread.isAlive()).isFalse();
            announcements.deliver(deliveries::incrementAndGet);
            assertThat(deliveries).hasValue(1);
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retirementPreservesOnlyTheFirstAcceptedRecord(boolean accepted) throws Exception {
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger delivered = new AtomicInteger();
        try (Announcements announcements = PreparedStates.delayedAnnouncements(worker, release)) {
            if (accepted) {
                announcements.deliver(delivered::incrementAndGet);
                announcements.deliver(() -> delivered.addAndGet(5));
            }
            announcements.close();
            announcements.deliver(() -> delivered.addAndGet(10));
            release.countDown();
            Thread thread = worker.get(3, TimeUnit.SECONDS);
            thread.join(3000);
            assertThat(thread.isAlive()).isFalse();
            assertThat(delivered).hasValue(accepted ? 1 : 0);
        } finally {
            release.countDown();
        }
    }

    @Test
    void blockedWarningsHaveBoundedConcurrencyAndLeaveDeadlinesFree() throws Exception {
        Handler handler = mock(Handler.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicBoolean handlerReturned = new AtomicBoolean();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("blocked-diagnostic")) {
                        deliveries.incrementAndGet();
                        entered.countDown();
                        boolean released = Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS);
                        handlerReturned.set(true);
                        assertThat(released).isTrue();
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        AtomicInteger children = new AtomicInteger();
        InheritableThreadLocal<String> countCreations = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                children.incrementAndGet();
                return value;
            }
        };
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            countCreations.set("probe");
            runtime.warnCleanupTimeout("blocked-diagnostic", false, false);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 8; i++) {
                runtime.warnCleanupTimeout("blocked-diagnostic", false, false);
            }
            countCreations.remove();
            CountDownLatch fired = new CountDownLatch(1);
            runtime.timeoutScheduler()
                    .schedule(fired::countDown, 0, TimeUnit.NANOSECONDS)
                    .get(5, TimeUnit.SECONDS);
            assertThat(fired.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(children).hasValue(0);
            assertThat(deliveries).hasValue(1);
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            assertThat(handlerReturned).isFalse();
        } finally {
            countCreations.remove();
            release.countDown();
            LOG.removeHandler(handler);
        }
    }

    @Test
    void diagnosticsCannotCarryRequestContextIntoLaterCallbacks() throws Exception {
        InheritableThreadLocal<String> request = new InheritableThreadLocal<>();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        Handler handler = mock(Handler.class);
        BlockingQueue<Thread> deliveries = new LinkedBlockingQueue<>();
        List<String> contexts = new ArrayList<>();
        doAnswer(call -> {
                    LogRecord record = call.getArgument(0);
                    if (record.getMessage().contains("request-diagnostic")) {
                        contexts.add(request.get() + "/" + ttl.get());
                        deliveries.add(Thread.currentThread());
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        LOG.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            // Start the timer with no request values and without starting a deadline action worker.
            runtime.timeoutScheduler().schedule(() -> {}, 1, TimeUnit.DAYS).cancel(false);
            request.set("first");
            ttl.set("first");
            runtime.warnCleanupTimeout("request-diagnostic", false, false);
            Thread first = verifyNotNull(deliveries.poll(5, TimeUnit.SECONDS));
            assertThat(ttl.get()).isEqualTo("first");
            request.remove();
            ttl.remove();
            org.awaitility.Awaitility.await()
                    .atMost(5, TimeUnit.SECONDS)
                    .until(() -> first.getState() == Thread.State.WAITING);
            CompletableFuture<String> deadline = new CompletableFuture<>();
            runtime.timeoutScheduler()
                    .schedule(
                            () -> {
                                deadline.complete(request.get() + "/" + ttl.get());
                            },
                            0,
                            TimeUnit.NANOSECONDS)
                    .get(5, TimeUnit.SECONDS);
            assertThat(deadline.get(5, TimeUnit.SECONDS)).isEqualTo("null/null");

            request.set("second");
            ttl.set("second");
            runtime.warnCleanupTimeout("request-diagnostic", false, false);
            Thread second = verifyNotNull(deliveries.poll(5, TimeUnit.SECONDS));
            assertThat(first.isAlive()).isTrue();
            assertThat(second).isSameAs(first);
            assertThat(first.isDaemon()).isTrue();
            assertThat(second.isDaemon()).isTrue();
            assertThat(second).isNotSameAs(Thread.currentThread());
            assertThat(contexts).containsExactly("null/null", "null/null");
            assertThat(ttl.get()).isEqualTo("second");
        } finally {
            request.remove();
            ttl.remove();
            LOG.removeHandler(handler);
        }
    }

    @Test
    void aFailedHandlerCannotPoisonLaterDelivery() throws Exception {
        CompletableFuture<Thread> worker = new CompletableFuture<>();
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        CountDownLatch failed = new CountDownLatch(1);
        try (Announcements channel = PreparedStates.recordingAnnouncements(worker)) {
            channel.deliver(() -> {
                Thread.currentThread().interrupt();
                failed.countDown();
                throw new AssertionError("handler");
            });
            assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> {
                channel.deliver(
                        () -> interrupted.complete(Thread.currentThread().isInterrupted()));
                return interrupted.isDone();
            });
            assertThat(interrupted.get(3, TimeUnit.SECONDS)).isFalse();
        }
    }

    @Test
    void diagnosticThreadDoesNotInheritStartupTtlOrRequestData() throws Exception {
        InheritableThreadLocal<String> request = new InheritableThreadLocal<>();
        TransmittableThreadLocal<String> startup = new TransmittableThreadLocal<>();
        CompletableFuture<String> seen = new CompletableFuture<>();
        startup.set("composition");
        try (Announcements channel = PreparedStates.recordingAnnouncements(new CompletableFuture<>())) {
            assertThat(startup.get()).isEqualTo("composition");
            request.set("request");
            channel.deliver(() -> seen.complete(request.get() + "/" + startup.get()));
            assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("null/null");
        } finally {
            request.remove();
            startup.remove();
        }
    }

    /** The worker belongs to the topology from construction until service shutdown. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void topologyRetiresTheWorkerEvenAfterAShutdownFailure(boolean fail) throws Exception {
        CompletableFuture<Thread> parent = new CompletableFuture<>();
        ThreadFactory daemons = new ThreadFactoryBuilder().setDaemon(true).build();
        ExecutorService actions = mock(ExecutorService.class);
        SecurityException denied = new SecurityException("actions");
        if (fail) {
            doThrow(denied).when(actions).shutdown();
        }
        try (Announcements delivery = Announcements.isolated(command -> {
                    Thread worker = daemons.newThread(command);
                    parent.complete(worker);
                    return worker;
                });
                AutoCloseable selected = PreparedStates.useAnnouncements(delivery);
                ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable replacement =
                        PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            Thread worker = parent.get(3, TimeUnit.SECONDS);
            CountDownLatch sent = new CountDownLatch(1);
            delivery.deliver(sent::countDown);
            assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.isAlive()).isTrue();
            if (fail) {
                assertThatThrownBy(runtime::close).isSameAs(denied);
            } else {
                runtime.close();
            }
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isEqualTo(!fail);
            worker.join(2000);
            assertThat(worker.isAlive()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startupSharesOneInterruptAcrossBothServiceCopies(boolean fail) throws Exception {
        var finished = new CompletableFuture<Void>();
        var caller = new PreparedStates.StartupCaller(false) {
            @Override
            public void run() {
                var owner = Thread.currentThread();
                var copies = new AtomicInteger();
                var consumed = new AtomicInteger();
                var refusal = new IllegalStateException("timer refused");
                var local = new InheritableThreadLocal<String>() {
                    @Override
                    protected String childValue(String value) {
                        if (Thread.currentThread() == owner) {
                            if (Thread.interrupted()) {
                                consumed.incrementAndGet();
                            }
                            if (copies.incrementAndGet() == 2 && fail) {
                                throw refusal;
                            }
                        }
                        return value;
                    }
                };
                try {
                    var builder = ParRuntime.builder();
                    local.set("startup");
                    signal();
                    ParRuntime runtime = null;
                    IllegalStateException thrown = null;
                    try {
                        runtime = builder.build();
                    } catch (IllegalStateException failure) {
                        thrown = failure;
                    }
                    // The JDK queue lock can restore an interrupt independently during close.
                    int attempts = restores;
                    boolean interrupted = Thread.interrupted();
                    try (var owned = runtime) {
                        assertThat(thrown).isSameAs(fail ? refusal : null);
                        assertThat(owned != null).isEqualTo(!fail);
                        assertThat(copies).hasValue(2);
                        assertThat(consumed).hasValue(1);
                        assertThat(attempts).isOne();
                        assertThat(interrupted).isTrue();
                    }
                    finished.complete(null);
                } catch (Throwable failure) {
                    finished.completeExceptionally(failure);
                } finally {
                    local.remove();
                }
            }
        };
        caller.start();
        caller.join(15000);
        assertThat(caller.isAlive()).isFalse();
        finished.get(1, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSignalAfterEntrySurvivesTheNextServiceCopy(boolean diagnostic) throws Exception {
        var owner = Thread.currentThread();
        var consumed = new AtomicBoolean();
        var local = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                if (Thread.currentThread() == owner && Thread.interrupted()) {
                    consumed.set(true);
                }
                return value;
            }
        };
        var borrowed = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            public RejectedExecutionHandler getRejectedExecutionHandler() {
                // Inspection runs after constructing the diagnostic thread and before the timer.
                owner.interrupt();
                return super.getRejectedExecutionHandler();
            }
        };
        local.set("startup");
        try (AutoCloseable service = diagnostic
                ? ParRuntimeInterrupt.preserve(caller -> {
                    owner.interrupt();
                    return Announcements.isolated(caller);
                })
                : ParRuntime.builder().register(ParId.of("borrowed"), borrowed).build()) {
            boolean restored = Thread.interrupted();
            assertThat(consumed).isTrue();
            assertThat(restored).isTrue();
        } finally {
            Thread.interrupted();
            local.remove();
            borrowed.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyTheBuilderRestoresPendingInterruptsDuringStartupCleanup(boolean atEntry) throws Exception {
        var finished = new CompletableFuture<Void>();
        var caller = new PreparedStates.StartupCaller(true) {
            @Override
            public void run() {
                var flags = new ArrayList<Boolean>();
                var original = new IllegalStateException("timer refused");
                try (var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (timer, context) -> {
                            doAnswer(call -> {
                                        if (!atEntry) {
                                            signal();
                                        }
                                        throw original;
                                    })
                                    .when(timer)
                                    .prestartCoreThread();
                            doAnswer(call -> {
                                        flags.add(isInterrupted());
                                        signal();
                                        return null;
                                    })
                                    .when(timer)
                                    .shutdown();
                        });
                        var actions = mockConstruction(
                                ThreadPoolExecutor.class,
                                (pool, context) -> doAnswer(call -> {
                                            flags.add(isInterrupted());
                                            return null;
                                        })
                                        .when(pool)
                                        .shutdown())) {
                    var builder = ParRuntime.builder().announcements(Runnable::run);
                    if (atEntry) {
                        signal();
                    }
                    assertThatThrownBy(() -> builder.build().close()).isSameAs(original);
                    assertThat(flags).containsExactly(false, false);
                    assertThat(restores).isOne();
                    assertThat(isInterrupted()).isFalse();
                    finished.complete(null);
                } catch (Throwable failure) {
                    finished.completeExceptionally(failure);
                }
            }
        };
        caller.start();
        caller.join(15000);
        assertThat(caller.isAlive()).isFalse();
        finished.get(1, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void startupObservesBothSidesOfOrdinaryInheritance(boolean diagnostic, boolean duringCopy) throws Exception {
        var owner = Thread.currentThread();
        var consumed = new AtomicBoolean();
        var local = new InheritableThreadLocal<String>() {
            @Override
            protected String childValue(String value) {
                if (Thread.currentThread() == owner) {
                    if (duringCopy) {
                        owner.interrupt();
                    } else {
                        consumed.set(Thread.interrupted());
                    }
                }
                return value;
            }
        };
        var source = new Transmitter.Transmittee<Integer, Integer>() {
            @Override
            public Integer capture() {
                return 0;
            }

            @Override
            public Integer replay(Integer value) {
                return 0;
            }

            @Override
            public Integer clear() {
                if (!duringCopy && Thread.currentThread() == owner) {
                    owner.interrupt();
                }
                return 0;
            }

            @Override
            public void restore(Integer value) {
                if (duringCopy && Thread.currentThread() == owner) {
                    consumed.set(Thread.interrupted());
                }
            }
        };
        local.set("startup");
        Transmitter.registerTransmittee(source);
        try (AutoCloseable service = diagnostic
                ? Announcements.isolated()
                : ParRuntime.builder().announcements(Runnable::run).build()) {
            boolean restored = Thread.interrupted();
            assertThat(consumed).isTrue();
            assertThat(restored).isTrue();
        } finally {
            Transmitter.unregisterTransmittee(source);
            local.remove();
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false"})
    void shutdownDefersInterruptsUntilItsLastLock(boolean timerFails, boolean actionsFail) throws Exception {
        var owner = Thread.currentThread();
        var timer = mock(ScheduledExecutorService.class);
        var actions = mock(ExecutorService.class);
        var flags = new ArrayList<Boolean>();
        var refusal = new IllegalStateException("shutdown");
        doAnswer(call -> {
                    flags.add(owner.isInterrupted());
                    owner.interrupt();
                    if (timerFails) {
                        throw refusal;
                    }
                    return null;
                })
                .when(timer)
                .shutdown();
        doAnswer(call -> {
                    flags.add(owner.isInterrupted());
                    if (actionsFail) {
                        throw refusal;
                    }
                    return null;
                })
                .when(actions)
                .shutdown();
        try (var runtime = ParRuntime.builder().build();
                var timerCleanup = PreparedStates.replaceRuntimeService(runtime, "timerService", timer);
                var actionsCleanup = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            owner.interrupt();
            IllegalStateException thrown = null;
            try {
                runtime.close();
            } catch (IllegalStateException failure) {
                thrown = failure;
            }
            boolean restored = Thread.interrupted();
            assertThat(thrown).isSameAs(timerFails || actionsFail ? refusal : null);
            assertThat(flags).containsExactly(false, false);
            assertThat(restored).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isEqualTo(!timerFails && !actionsFail);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void shutdownDefersASignalFromTheLastPoolThroughQuiescencePublication() throws Exception {
        var restored = new AtomicBoolean();
        var actions = mock(ExecutorService.class);
        try (var owned = ParRuntime.builder().build();
                var cleanup = PreparedStates.replaceRuntimeService(owned, "timeoutActionPool", actions)) {
            var owner = new PreparedStates.StartupCaller(false) {
                @Override
                public void run() {
                    owned.close();
                    restored.set(isInterrupted());
                }
            };
            doAnswer(call -> {
                        owner.signal();
                        return null;
                    })
                    .when(actions)
                    .shutdown();
            owner.start();
            owner.join(5000);
            assertThat(owner.isAlive()).isFalse();
            assertThat(owned.awaitQuiescence(Duration.ZERO)).isTrue();
            assertThat(owner.restores).isOne();
            assertThat(restored).isTrue();
        }
    }

    @Test
    void executorInspectionCannotLoseASignalFromDiagnosticRestore() {
        var owner = Thread.currentThread();
        var consumed = new AtomicBoolean();
        var source = new Transmitter.Transmittee<Integer, Integer>() {
            private int restores;

            @Override
            public Integer capture() {
                return 0;
            }

            @Override
            public Integer replay(Integer value) {
                return 0;
            }

            @Override
            public Integer clear() {
                return 0;
            }

            @Override
            public void restore(Integer value) {
                if (Thread.currentThread() == owner && ++restores == 1) {
                    owner.interrupt();
                }
            }
        };
        var borrowed = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            public RejectedExecutionHandler getRejectedExecutionHandler() {
                consumed.set(Thread.interrupted());
                return super.getRejectedExecutionHandler();
            }
        };
        Transmitter.registerTransmittee(source);
        try (var runtime =
                ParRuntime.builder().register(ParId.of("borrowed"), borrowed).build()) {
            boolean restored = Thread.interrupted();
            assertThat(consumed).isTrue();
            assertThat(restored).isTrue();
        } finally {
            Transmitter.unregisterTransmittee(source);
            Thread.interrupted();
            borrowed.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checkedInterruptionInEitherRollbackStopPreservesTheStartupFailure(boolean timerFails) {
        var original = new IllegalStateException("prestart failed");
        try (var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (timer, context) -> {
                    doThrow(original).when(timer).prestartCoreThread();
                    if (timerFails) {
                        interruptShutdown(timer);
                    }
                });
                var actions = mockConstruction(ThreadPoolExecutor.class, (pool, context) -> {
                    if (!timerFails) {
                        interruptShutdown(pool);
                    }
                })) {
            assertThatThrownBy(() -> ParRuntime.builder().build().close()).isSameAs(original);
            boolean restored = Thread.interrupted();
            verify(timers.constructed().get(0)).shutdown();
            verify(actions.constructed().get(0)).shutdown();
            assertThat(restored).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static void interruptShutdown(ExecutorService pool) {
        doAnswer(call -> {
                    Thread.currentThread().interrupt();
                    new CountDownLatch(1).await(1, TimeUnit.SECONDS);
                    throw new AssertionError("interruption was lost");
                })
                .when(pool)
                .shutdown();
    }

    @Test
    void anInterruptedDiagnosticStartDisablesDeliveryAndRestoresTheFlag() {
        var ran = new AtomicBoolean();
        try (var delivery = Announcements.isolated(command -> {
            PreparedStates.throwUnchecked(new InterruptedException("factory interrupted"));
            throw new AssertionError();
        })) {
            assertThat(Thread.interrupted()).isTrue();
            delivery.deliver(() -> ran.set(true));
            assertThat(ran).isFalse();
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true"})
    void startupRollbackFinishesWhileItsWarningIsBlocked(boolean failTimer, boolean failActions) throws Exception {
        var original = new IllegalStateException("timer start refused");
        var release = new CountDownLatch(1);
        var worker = new CompletableFuture<Thread>();
        var handler = mock(Handler.class);
        var stalled = new AtomicBoolean();
        doAnswer(call -> {
                    worker.complete(Thread.currentThread());
                    if (!Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS)) {
                        stalled.set(true);
                    }
                    return null;
                })
                .when(handler)
                .publish(any());
        var owner = Executors.newSingleThreadExecutor();
        LOG.addHandler(handler);
        try (var log = new FailureLog(ParRuntime.class)) {
            var finished = owner.submit(() -> {
                try (var timers = mockConstruction(ScheduledThreadPoolExecutor.class, (timer, context) -> {
                            doThrow(original).when(timer).prestartCoreThread();
                            if (failTimer) {
                                doThrow(new SecurityException("timer"))
                                        .when(timer)
                                        .shutdown();
                            }
                        });
                        var actions = mockConstruction(ThreadPoolExecutor.class, (pool, context) -> {
                            if (failActions) {
                                doThrow(new AssertionError("actions"))
                                        .when(pool)
                                        .shutdown();
                            }
                        })) {
                    assertThatThrownBy(() -> ParRuntime.builder().build().close())
                            .isSameAs(original);
                    verify(timers.constructed().get(0)).shutdown();
                    verify(actions.constructed().get(0)).shutdown();
                    return Thread.currentThread();
                }
            });
            Thread announcer = worker.get(5, TimeUnit.SECONDS);
            assertThat(finished.get(3, TimeUnit.SECONDS)).isNotSameAs(announcer);
            assertThat(stalled).isFalse();
            release.countDown();
            announcer.join(3000);
            assertThat(announcer.isAlive()).isFalse();
            String firstType = failTimer ? "java.lang.SecurityException" : "java.lang.AssertionError";
            var expected = new ArrayList<String>();
            expected.add("Runtime service shutdown failed with " + firstType);
            if (failTimer && failActions) {
                expected.add("Timeout action pool shutdown failed with java.lang.AssertionError");
            }
            assertThat(log.messages()).containsExactlyElementsOf(expected);
        } finally {
            release.countDown();
            LOG.removeHandler(handler);
            owner.shutdownNow();
            assertThat(owner.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aRefusedRegistrationStillClosesTheWorker() throws Exception {
        ThreadPoolExecutor invalid = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.NANOSECONDS, new LinkedBlockingQueue<>(), new ThreadPoolExecutor.DiscardPolicy());
        Announcements delivery = mock(Announcements.class);
        try (AutoCloseable selected = PreparedStates.useAnnouncements(delivery)) {
            assertThatThrownBy(() -> ParRuntime.builder()
                            .register(ParId.of("discard"), invalid)
                            .build())
                    .isInstanceOf(IllegalArgumentException.class);
            org.mockito.Mockito.verify(delivery).close();
        } finally {
            invalid.shutdownNow();
        }
    }

    @Test
    void refusedDiagnosticShutdownCannotPublishQuiescence() throws Exception {
        Announcements delivery = mock(Announcements.class);
        SecurityException failure = new SecurityException("diagnostics");
        doThrow(failure).when(delivery).close();
        try (AutoCloseable selected = PreparedStates.useAnnouncements(delivery);
                ParRuntime runtime = ParRuntime.builder().build()) {
            assertThatThrownBy(runtime::close).isSameAs(failure);
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            runtime.close();
            org.mockito.Mockito.verify(delivery).close();
        }
    }

    @Test
    void failedWorkerStartCannotRebuildTheThreadOnARequest() throws Exception {
        // A terminated thread cannot be started by any supported executor implementation.
        Thread used = new ThreadFactoryBuilder().setDaemon(true).build().newThread(() -> {});
        used.start();
        used.join(3000);
        assertThat(used.getState()).isEqualTo(Thread.State.TERMINATED);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        ThreadFactory denied = command -> {
            created.incrementAndGet();
            return used;
        };
        try (Announcements channel = Announcements.isolated(denied)) {
            assertThat(created).hasValue(1);
            channel.deliver(deliveries::incrementAndGet);
            channel.deliver(deliveries::incrementAndGet);
            assertThat(created).hasValue(1);
            assertThat(deliveries).hasValue(0);
        }
    }

    @Test
    void disposableThreadGroupSkipsEvenTheFirstWorkerConstruction() throws Exception {
        ThreadGroup group = new ThreadGroup("disposable");
        group.setDaemon(true);
        ExecutorService owner = Executors.newSingleThreadExecutor(command -> new Thread(group, command, "owner"));
        AtomicInteger copied = new AtomicInteger();
        try {
            owner.submit(() -> {
                        InheritableThreadLocal<String> marker = new InheritableThreadLocal<String>() {
                            @Override
                            protected String childValue(String parent) {
                                copied.incrementAndGet();
                                return parent;
                            }
                        };
                        marker.set("startup");
                        try (Announcements announcements = Announcements.isolated()) {
                            WeakReference<Runnable> offered = offerDiagnostic(announcements, copied);
                            WeakReference<Object> control = new WeakReference<>(new Object());
                            org.awaitility.Awaitility.await()
                                    .pollInSameThread()
                                    .atMost(5, TimeUnit.SECONDS)
                                    .untilAsserted(() -> {
                                        System.gc();
                                        assertThat(control.get())
                                                .as("unbound control")
                                                .isNull();
                                        assertThat(offered.get())
                                                .as("disabled channel retained the record")
                                                .isNull();
                                    });
                            java.lang.ref.Reference.reachabilityFence(announcements);
                        } finally {
                            marker.remove();
                        }
                    })
                    .get(10, TimeUnit.SECONDS);
            assertThat(copied).hasValue(0);
        } finally {
            owner.shutdownNow();
        }
    }

    private static WeakReference<Runnable> offerDiagnostic(Announcements channel, AtomicInteger deliveries) {
        Runnable message = deliveries::incrementAndGet;
        channel.deliver(message);
        return new WeakReference<>(message);
    }

    @Test
    void refusedWorkerNeverRetriesThreadCreationOnARequest() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        CompletableFuture<Runnable> launch = new CompletableFuture<>();
        ThreadFactory refused = command -> {
            launch.complete(command);
            starts.incrementAndGet();
            throw new SecurityException("worker refused");
        };
        try (Announcements channel = Announcements.isolated(refused)) {
            channel.deliver(deliveries::incrementAndGet);
            assertThat(starts).hasValue(1);
            // Inspect the captured loop only after retirement. A disabled channel cannot
            // retain even its first message for later delivery.
            channel.close();
            ExecutorService probe = Executors.newSingleThreadExecutor(
                    new ThreadFactoryBuilder().setDaemon(true).build());
            try {
                probe.submit(launch.get(3, TimeUnit.SECONDS)).get(3, TimeUnit.SECONDS);
            } finally {
                probe.shutdownNow();
            }
            assertThat(deliveries).hasValue(0);
        }
    }
}

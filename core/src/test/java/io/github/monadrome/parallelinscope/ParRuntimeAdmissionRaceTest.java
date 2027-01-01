package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.Monitor;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Deterministic cover for the admission/close race (registry claim
 * {@code runtime-admission-vs-close}): the entire startup is one admission, so a close that races
 * it cannot retire the framework services — including the deadline scheduler — while the admission
 * is still setting up. The test holds one admission open across {@code close()} and asserts
 * quiescence stays unreached until the admission exits; dropping the {@code activeAdmissions}
 * check in {@code shutdownServicesWhenAdmissionsComplete} retires the services under the
 * in-flight admission and fails the first assertion.
 */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParRuntimeAdmissionRaceTest {

    @Test
    void closeWithAnAdmissionInFlightDoesNotRetireServicesUntilTheAdmissionExits() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService admissionThread = Executors.newSingleThreadExecutor();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), pool)
                .defaultPar(ParId.of("io"))
                .build();
        CountDownLatch admissionEntered = new CountDownLatch(1);
        CountDownLatch releaseAdmission = new CountDownLatch(1);
        try {
            Future<?> admission = admissionThread.submit(() -> runtime.whileOpen(() -> {
                admissionEntered.countDown();
                await(releaseAdmission);
                return null;
            }));
            assertThat(admissionEntered.await(5, TimeUnit.SECONDS))
                    .as("the admission is in flight")
                    .isTrue();
            assertThat(runtime.closed()).isFalse();
            assertThat(runtime.inFlight())
                    .as("the open admission counts as in-flight work")
                    .isOne();

            runtime.close();

            assertThat(runtime.awaitQuiescence(Duration.ofMillis(100)))
                    .as("an in-flight admission pins the framework services across close()")
                    .isFalse();

            releaseAdmission.countDown();
            admission.get(5, TimeUnit.SECONDS);

            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5)))
                    .as("the last admission's exit lets close() retire the services")
                    .isTrue();
            assertThat(runtime.inFlight()).isZero();
        } finally {
            releaseAdmission.countDown();
            admissionThread.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    void closeBetweenTheTwoAdmissionChecksRollsBackTheReservation() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), pool).build()) {
            // No application callback separates the two reads of closed. Pause at the real increment.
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

            assertThatThrownBy(() -> runtime.whileOpen(() -> {
                        throw new AssertionError("closed runtime admitted work");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThat(runtime.inFlight()).isZero();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lastAdmissionRetiresServicesEvenWhenStartupThrows() throws Exception {
        IllegalStateException startup = new IllegalStateException("startup");
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            assertThatThrownBy(() -> runtime.whileOpen(() -> {
                        runtime.close();
                        assertThat(runtime.snapshot().activeAdmissions()).isOne();
                        throw startup;
                    }))
                    .isSameAs(startup);
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(1))).isTrue();
        }
    }

    /** A busy monitor is not evidence that an already drained runtime has work left. */
    @Test
    void aZeroBudgetProbeReportsTheStateAndReleasesItForAnotherCaller() throws Exception {
        ExecutorService caller = Executors.newSingleThreadExecutor(
                new ThreadFactoryBuilder().setDaemon(true).build());
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            Field field = ParRuntime.class.getDeclaredField("quiescenceMonitor");
            field.setAccessible(true);
            Monitor monitor = (Monitor) field.get(runtime);
            try {
                runtime.close();
                assertThat(monitor.isOccupiedByCurrentThread()).isFalse();
            } finally {
                // A broken shutdown can leave a reentrant hold that shutdownNow cannot release.
                while (monitor.isOccupiedByCurrentThread()) {
                    monitor.leave();
                }
            }
            // Hold the monitor across the probe's first check.
            Future<Boolean> probe;
            monitor.enter();
            try {
                probe = caller.submit(() -> runtime.awaitQuiescence(Duration.ZERO));
                org.awaitility.Awaitility.await()
                        .atMost(5, TimeUnit.SECONDS)
                        .until(() -> monitor.hasQueuedThreads() || probe.isDone());
            } finally {
                monitor.leave();
            }
            assertThat(probe.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(1))).isTrue();
        } finally {
            caller.shutdownNow();
            assertThat(caller.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** The last executed task can publish drain on a different thread from the closing caller. */
    @Test
    void anotherCallerCanConfirmDrainAfterTheLastExecutionListenerReturns() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
            ExecutionRecord slot = tracker.register(PreparedStates.singleTaskScope("last"));
            runtime.whileOpen(() -> {
                runtime.trackAdmission(Futures.immediateVoidFuture(), tracker);
                return tracker;
            });
            assertThat(slot.claim()).isTrue();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofMillis(1))).isFalse();
            worker.submit(slot::exited).get(5, TimeUnit.SECONDS);
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(1))).isTrue();
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void timerCompletionMustDispatchTheDeadlineAction() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            runtime.timeoutScheduler()
                    .schedule(ran::countDown, 0, TimeUnit.NANOSECONDS)
                    .get(5, TimeUnit.SECONDS);
            assertThat(ran.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void quiescenceWaitsForBothServiceShutdownCallsToReturn() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        ExecutorService actions = mock(ExecutorService.class);
        doAnswer(invocation -> {
                    entered.countDown();
                    assertThat(release.await(10, TimeUnit.SECONDS))
                            .as("the controller must release shutdown")
                            .isTrue();
                    return null;
                })
                .when(actions)
                .shutdown();
        try (ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            Future<?> shutdown = callers.submit(runtime::close);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(runtime.closed()).isTrue();
                // The controller must remain able to release shutdown even if the probe blocks.
                Future<Boolean> probe = callers.submit(() -> {
                    boolean quiescent = runtime.awaitQuiescence(Duration.ZERO);
                    runtime.close();
                    return quiescent;
                });
                assertThat(probe.get(5, TimeUnit.SECONDS)).isFalse();
            } finally {
                release.countDown();
            }
            shutdown.get(5, TimeUnit.SECONDS);
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            verify(actions).shutdown();
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void failedShutdownAttemptsBothServicesAndNeverPublishesQuiescence() throws Exception {
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ExecutorService actions = mock(ExecutorService.class);
        SecurityException first = new SecurityException("timer");
        SecurityException second = new SecurityException("actions");
        doThrow(first).when(timer).shutdown();
        doThrow(second).when(actions).shutdown();
        try (ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable timerCleanup = PreparedStates.replaceRuntimeService(runtime, "timerService", timer);
                AutoCloseable actionsCleanup =
                        PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            try (var log = new FailureLog(ParRuntime.class)) {
                assertThatThrownBy(runtime::close).isSameAs(first);
                assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.SecurityException");
            }
            assertThat(first.getSuppressed()).isEmpty();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            verify(timer).shutdown();
            verify(actions).shutdown();
            verifyNoMoreInteractions(timer, actions);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shutdownFailureInCompletionListenerCannotStopRemainingListeners(boolean launcherFails) throws Exception {
        ExecutorService actions = mock(ExecutorService.class);
        Announcements channel = mock(Announcements.class);
        if (launcherFails) {
            doThrow(new AssertionError("launcher")).when(channel).close();
        } else {
            doThrow(new AssertionError("actions")).when(actions).shutdown();
        }
        SettableFuture<Void> last = SettableFuture.create();
        CountDownLatch notified = new CountDownLatch(1);
        try (AutoCloseable selected = PreparedStates.useAnnouncements(channel);
                ParRuntime runtime = ParRuntime.builder().build();
                AutoCloseable ignored = PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", actions)) {
            runtime.whileOpen(() -> {
                runtime.trackAdmission(last, ExecutionExitTracker.empty());
                return null;
            });
            last.addListener(notified::countDown, MoreExecutors.directExecutor());
            runtime.close();
            assertThat(last.set(null)).isTrue();
            assertThat(notified.getCount()).isZero();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            verify(actions).shutdown();
            verify(channel).close();
            verify(channel).deliver(org.mockito.ArgumentMatchers.any());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}

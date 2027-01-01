package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Failed admission preserves the startup failure, runs no tasks and drains all prepared work. */
class TaskGroupStartupFailureTest {

    private static final ParId WORKER = ParId.of("worker");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private ExecutorService executor;
    private ParRuntime runtime;

    /** A caller-owned future that rejects listener registration. */
    private static final class RefusingFuture extends AbstractFuture<Object> {
        private final IllegalStateException failure = new IllegalStateException("addListener refused");

        private Runnable beforeRefusal = () -> {};

        @Override
        public void addListener(Runnable listener, Executor executor) {
            beforeRefusal.run();
            throw failure;
        }
    }

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(2);
        runtime = ParRuntime.builder().register(WORKER, executor).build();
    }

    @AfterEach
    void tearDown() {
        runtime.close();
        executor.shutdownNow();
    }

    /** Both a late preparation failure and a failed bind own the complete, unsubmitted registry. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPreparedTerminalAndItsGrantsCannotSurviveFailedStartup(boolean failDuringBind) throws Exception {
        Par par = runtime.par(WORKER);
        RefusingFuture request = new RefusingFuture();
        ScopeLocal<String> key = ScopeLocal.named("tenant");
        AssertionError registration = new AssertionError("registration refused");
        List<ExecutionPhaseHintFuture<?>> prepared = new ArrayList<>();
        List<ResolvedBindings> grants = new ArrayList<>();
        try (AutoCloseable ignored = PreparedStates.capturePreparations(prepared, grants, null);
                AutoCloseable retention = mockStatic(ScopeJoin.class, call -> {
                    // The runtime builds its retention aggregate after the entire group has been prepared.
                    if (!failDuringBind && call.getMethod().getName().equals("allSettled")) {
                        throw registration;
                    }
                    return call.callRealMethod();
                })) {
            assertThatThrownBy(() -> runtime.group("prepared", TIMEOUT)
                            .binding(key, "value")
                            .revokeBindingsOnClose()
                            .cancelOn(request)
                            .par(TaskKey.<Integer>named("member"), par, () -> 1)
                            .combine(TaskKey.named("terminal"), par, values -> 2)
                            .runAll())
                    .isSameAs(failDuringBind ? request.failure : registration);
        }
        assertThat(prepared)
                .hasSize(2)
                .allSatisfy(task -> assertThat(task.isCancelled()).isTrue());
        assertThat(grants)
                .hasSize(2)
                .allSatisfy(inputs -> assertThatThrownBy(() -> inputs.find(key))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("closed"));
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preparationRollbackTracksOnlyAttachedSourcesAsOneRun(boolean failRetention) throws Exception {
        SettableFuture<Integer> first = SettableFuture.create();
        SettableFuture<Integer> second = SettableFuture.create();
        List<Integer> registrations = new ArrayList<>();
        AssertionError failure = new AssertionError("preparation");
        Par par = runtime.par(WORKER);
        Par later = spy(par);
        if (!failRetention) {
            doThrow(failure).when(later).executorRuntime();
        }
        try (AutoCloseable retention = mockStatic(ScopeJoin.class, call -> {
            if (failRetention && call.getMethod().getName().equals("allSettled")) {
                throw failure;
            }
            return call.callRealMethod();
        })) {
            assertThatThrownBy(() -> runtime.group("prefix", TIMEOUT)
                            .adopt(TaskKey.named("first"), refusesCancellation(first, registrations))
                            .adopt(TaskKey.named("second"), refusesCancellation(second, registrations))
                            .par(TaskKey.named("later"), later, () -> 1)
                            .par(TaskKey.named("suffix"), par, () -> 2)
                            .runAll())
                    .isSameAs(failure);
        }
        // The outer draft also discards payloads. Only the inner rollback still owns admission.
        assertThat(registrations).containsExactly(1, 1);
        runtime.close();
        assertThat(runtime.snapshot().unexitedExecutionSignals()).isOne();
        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
        first.set(1);
        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
        second.set(2);
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    private ListenableFuture<Integer> refusesCancellation(
            SettableFuture<Integer> delegate, List<Integer> registrations) {
        return new SimpleForwardingListenableFuture<Integer>(delegate) {
            @Override
            public void addListener(Runnable listener, Executor executor) {
                registrations.add(runtime.snapshot().activeAdmissions());
                super.addListener(listener, executor);
            }

            @Override
            public boolean cancel(boolean interrupt) {
                return false;
            }
        };
    }

    @Test
    void preparationFailureCancelsTheAlreadyPreparedPrefix() {
        IllegalStateException failure = new IllegalStateException("second member failed preparation");
        Par second = spy(runtime.par(WORKER));
        doThrow(failure).when(second).executorRuntime();
        SettableFuture<Integer> source = SettableFuture.create();
        AdoptedSource first = new AdoptedSource("first", source);
        TaskGroupDefinition definition = new TaskGroupDefinition(
                "prepare",
                TIMEOUT,
                ScopeSettings.DEFAULTS.closeGrace(Duration.ZERO).joinPolicy(JoinPolicy.AWAIT_ALL),
                Arrays.asList(
                        TaskGroupDefinition.Slot.adopted(TaskKey.named("first"), null),
                        new TaskGroupDefinition.Slot(TaskKey.named("second"), second, TaskOptions.inheritTimeout())),
                null);
        TaskGroupPreparation.RunBindings bindings = new TaskGroupPreparation.RunBindings(
                new Callable<?>[] {null, () -> 2}, new AdoptedSource[] {first, null}, null);

        // Check the preparation boundary before the draft discards the remaining payloads.
        try {
            assertThatThrownBy(
                            () -> runtime.whileOpen(() -> TaskGroupPreparation.prepare(runtime, definition, bindings)))
                    .isSameAs(failure);
            assertThat(first.mirror().isCancelled()).isTrue();
            assertThat(source.isCancelled()).isTrue();
        } finally {
            bindings.discard();
        }
        assertThat(bindings.taskSlotCleared(1)).isTrue();
    }

    @Test
    void failedStartupRunsNoExecutionAndLetsTheRuntimeQuiesce() throws Exception {
        AtomicBoolean ran = new AtomicBoolean();

        assertThatThrownBy(() -> runtime.group("refused", TIMEOUT)
                        .cancelOn(new RefusingFuture())
                        .par(TaskKey.<Integer>named("only"), runtime.par(WORKER), () -> {
                            ran.set(true);
                            return 1;
                        })
                        .runAll())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("addListener refused");

        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        assertThat(ran).isFalse();
    }

    @Test
    void failedStartupCancelsAnAdoptedSourceAndLetsTheRuntimeQuiesce() throws Exception {
        SettableFuture<Integer> source = SettableFuture.create();

        assertThatThrownBy(() -> runtime.group("refused-adopted", TIMEOUT)
                        .cancelOn(new RefusingFuture())
                        .adopt(TaskKey.<Integer>named("adopted"), source)
                        .runAll())
                .hasMessage("addListener refused");

        assertThat(source.isCancelled()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void rejectedAdmissionPreservesTheCallerInterruptThroughAdoptedSourceDiagnostics() {
        var calls = new AtomicInteger();
        var source = new AbstractFuture<Integer>() {
            @Override
            public boolean cancel(boolean interrupt) {
                calls.incrementAndGet();
                super.cancel(interrupt);
                throw new SecurityException("cancel");
            }
        };
        var group = runtime.group("closed", TIMEOUT).adopt(TaskKey.named("source"), source);
        runtime.close();
        Logger logger = Logger.getLogger(AdoptedSource.class.getName());
        var previous = logger.getFilter();
        try (var log = new FailureLog(AdoptedSource.class)) {
            logger.setFilter(record -> {
                Thread.interrupted();
                return true;
            });
            Thread.currentThread().interrupt();
            assertThatThrownBy(group::runAll)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("ParRuntime is closed");
            assertThat(Thread.interrupted()).isTrue();
            assertThat(log.messages()).hasSize(1);
            assertThat(source).isCancelled();
            assertThat(calls).hasValue(1);
        } finally {
            Thread.interrupted();
            logger.setFilter(previous);
        }
    }

    @Test
    void closedRuntimeStillCancelsEverySourceWithoutConnectingIt() {
        RefusingFuture first = new RefusingFuture();
        SettableFuture<Integer> second = SettableFuture.create();
        GroupStep step = runtime.group("closed", TIMEOUT)
                .adopt(TaskKey.named("first"), first)
                .adopt(TaskKey.named("second"), second);
        runtime.close();

        assertThatThrownBy(step::runAll)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
        assertThat(first.isCancelled()).isTrue();
        assertThat(second.isCancelled()).isTrue();
    }

    @Test
    void failedStartupReleasesSettledSourcesEvenWhenTheyRejectListeners() throws Exception {
        RefusingFuture signal = new RefusingFuture();
        RefusingFuture first = new RefusingFuture();
        SettableFuture<Integer> second = SettableFuture.create();

        assertThatThrownBy(() -> runtime.group("refused", TIMEOUT)
                        .cancelOn(signal)
                        .adopt(TaskKey.named("first"), first)
                        .adopt(TaskKey.named("second"), second)
                        .runAll())
                .isSameAs(signal.failure);
        assertThat(first.isCancelled()).isTrue();
        assertThat(second.isCancelled()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    /** Two adopted sources can use the same dependency and rethrow the same error. */
    @Test
    @DisplayName("Each cleanup attempt reports its failure and preserves the startup error")
    void repeatedCleanupErrorsAreSuppressedOnlyOnceAcrossSources() throws Exception {
        RefusingFuture signal = new RefusingFuture();
        AssertionError shared = new AssertionError("unavailable");
        LinkageError other = new LinkageError("unavailable");
        SettableFuture<Integer> first = SettableFuture.create();
        SettableFuture<Integer> second = SettableFuture.create();
        try (var log = new FailureLog(ParRuntime.class)) {
            assertThatThrownBy(() -> runtime.group("shared", TIMEOUT)
                            .cancelOn(signal)
                            .adopt(TaskKey.named("a"), refusingRegistration(first, shared, shared))
                            .adopt(TaskKey.named("b"), refusingRegistration(second, other, shared))
                            .runAll())
                    .isSameAs(signal.failure);
            String repeated = "Scope cleanup failed with java.lang.AssertionError";
            assertThat(log.messages())
                    .containsExactly(repeated, repeated, "Scope cleanup failed with java.lang.LinkageError", repeated);
        }
        assertThat(signal.failure.getSuppressed()).isEmpty();
        assertThat(shared.getSuppressed()).isEmpty();
        runtime.close();
        first.set(1);
        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
        second.set(2);
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    private static ListenableFuture<Integer> refusingRegistration(
            SettableFuture<Integer> delegate, Error initial, Error retry) {
        return new SimpleForwardingListenableFuture<Integer>(delegate) {
            private boolean first = true;

            @Override
            public boolean cancel(boolean interrupt) {
                return false;
            }

            @Override
            public void addListener(Runnable listener, Executor executor) {
                super.addListener(listener, executor);
                if (first) {
                    first = false;
                    throw initial;
                }
                throw retry;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cleanupWarningPreservesTheCallersInterruptWhenAHandlerConsumesIt(boolean handlerFails) {
        Logger logger = Logger.getLogger(ParRuntime.class.getName());
        var previous = logger.getFilter();
        var called = new AtomicBoolean();
        try (var ignored = new FailureLog(ParRuntime.class)) {
            logger.setFilter(record -> {
                called.set(true);
                Thread.interrupted();
                if (handlerFails) {
                    throw new AssertionError("handler failed");
                }
                return true;
            });
            Thread.currentThread().interrupt();
            ParRuntime.cleanupAfterFailure(() -> {
                throw new IllegalStateException("cleanup failed");
            });
            assertThat(Thread.interrupted()).isTrue();
            assertThat(called).isTrue();
        } finally {
            Thread.interrupted();
            logger.setFilter(previous);
        }
    }

    enum Registration {
        ACCEPT,
        REJECT_FIRST,
        RETAIN_THEN_THROW,
        RETRY_RETHROWS_STARTUP,
        RETRY_THROWS_DISTINCT
    }

    @ParameterizedTest
    @EnumSource(Registration.class)
    void failedStartupTracksPendingSourcesAndContinuesAfterListenerFailure(Registration registration) throws Exception {
        RefusingFuture signal = new RefusingFuture();
        AssertionError cleanup = new AssertionError("listener registration failed");
        LinkageError retry = new LinkageError("exit listener failed");
        SettableFuture<Integer> pending = SettableFuture.create();
        List<Boolean> interrupts = new ArrayList<>();
        ListenableFuture<Integer> source = new SimpleForwardingListenableFuture<Integer>(pending) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                interrupts.add(mayInterruptIfRunning);
                return false;
            }

            private boolean first = true;

            @Override
            public void addListener(Runnable listener, Executor executor) {
                if (first && registration != Registration.ACCEPT && registration != Registration.RETAIN_THEN_THROW) {
                    first = false;
                    throw cleanup;
                }
                super.addListener(listener, executor);
                if (registration == Registration.RETRY_RETHROWS_STARTUP) {
                    throw signal.failure;
                }
                if (registration == Registration.RETRY_THROWS_DISTINCT) {
                    throw retry;
                }
                if (registration == Registration.RETAIN_THEN_THROW) {
                    throw cleanup;
                }
            }
        };
        SettableFuture<Integer> next = SettableFuture.create();

        try (var log = new FailureLog(ParRuntime.class)) {
            assertThatThrownBy(() -> runtime.group("pending", TIMEOUT)
                            .cancelOn(signal)
                            .adopt(TaskKey.named("pending"), source)
                            .adopt(TaskKey.named("next"), next)
                            .runAll())
                    .isSameAs(signal.failure);
            String refused = "Scope cleanup failed with java.lang.AssertionError";
            switch (registration) {
                case ACCEPT:
                    assertThat(log.messages()).isEmpty();
                    break;
                case REJECT_FIRST:
                    assertThat(log.messages()).containsExactly(refused);
                    break;
                case RETAIN_THEN_THROW:
                    assertThat(log.messages()).containsExactly(refused, refused);
                    break;
                case RETRY_RETHROWS_STARTUP:
                    assertThat(log.messages())
                            .containsExactly(refused, "Scope cleanup failed with java.lang.IllegalStateException");
                    break;
                case RETRY_THROWS_DISTINCT:
                    assertThat(log.messages())
                            .containsExactly(refused, "Scope cleanup failed with java.lang.LinkageError");
                    break;
            }
        }
        assertThat(signal.failure.getSuppressed()).isEmpty();
        assertThat(cleanup.getSuppressed()).isEmpty();
        assertThat(interrupts).containsExactly(true);
        assertThat(next.isCancelled()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
        pending.set(1);
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void aSourceSettlingDuringFailedListenerRegistrationStillReleasesItsSlot() throws Exception {
        RefusingFuture signal = new RefusingFuture();
        IllegalStateException cleanup = new IllegalStateException("listener rejected");
        SettableFuture<Integer> pending = SettableFuture.create();
        ListenableFuture<Integer> source = new SimpleForwardingListenableFuture<Integer>(pending) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }

            @Override
            public void addListener(Runnable listener, Executor executor) {
                pending.set(1);
                throw cleanup;
            }
        };

        try (var log = new FailureLog(ParRuntime.class)) {
            assertThatThrownBy(() -> runtime.group("settled", TIMEOUT)
                            .cancelOn(signal)
                            .adopt(TaskKey.named("settled"), source)
                            .runAll())
                    .isSameAs(signal.failure);
            assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.IllegalStateException");
        }
        assertThat(signal.failure.getSuppressed()).isEmpty();
        assertThat(pending.isDone()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void aCheckedFailureEscapingTheSignalStillAbandonsPreparedWork() throws Exception {
        Exception failure = new Exception("signal registration failed");
        ListenableFuture<Void> signal = PreparedStates.failingSignal(SettableFuture.create(), failure);
        SettableFuture<Integer> source = SettableFuture.create();

        assertThatThrownBy(() -> runtime.group("checked", TIMEOUT)
                        .cancelOn(signal)
                        .adopt(TaskKey.named("adopted"), source)
                        .par(TaskKey.<Integer>named("later"), runtime.par(WORKER), () -> 1)
                        .runAll())
                .isSameAs(failure);
        assertThat(source.isCancelled()).isTrue();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void failedStartupCommitsCancellationBeforeRetiringMembersAndKeepsCleanupFailures() throws Exception {
        RefusingFuture signal = new RefusingFuture();
        AssertionError cleanup = new AssertionError("member listener failed");
        Par par = runtime.par(WORKER);
        TaskGroupDefinition definition = new TaskGroupDefinition(
                "refused",
                TIMEOUT,
                ScopeSettings.DEFAULTS
                        .closeGrace(Duration.ZERO)
                        .cancelOn(signal)
                        .joinPolicy(JoinPolicy.AWAIT_ALL),
                Arrays.asList(
                        new TaskGroupDefinition.Slot(TaskKey.named("first"), par, TaskOptions.inheritTimeout()),
                        new TaskGroupDefinition.Slot(TaskKey.named("second"), par, TaskOptions.inheritTimeout())),
                null);
        TaskGroupPreparation.RunBindings bindings =
                new TaskGroupPreparation.RunBindings(new Callable<?>[] {() -> 1, () -> 2}, new AdoptedSource[2], null);
        TaskGroup<?> group = runtime.whileOpen(() -> {
            TaskGroup<?> prepared = TaskGroupPreparation.prepare(runtime, definition, bindings);
            // Register after the group's own observers so the first member can still be classified.
            signal.beforeRefusal = () -> prepared.futureAt(0)
                    .addListener(
                            () -> {
                                throw cleanup;
                            },
                            Runnable::run);
            try (var log = new FailureLog(ParRuntime.class)) {
                assertThatThrownBy(() -> prepared.start(runtime, definition)).isSameAs(signal.failure);
                assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.AssertionError");
            }
            return prepared;
        });

        assertThat(signal.failure.getSuppressed()).isEmpty();
        assertThat(group.futureAt(0).isCancelled()).isTrue();
        assertThat(group.futureAt(1).isCancelled()).isTrue();
        TaskGroupReport report = group.convergenceFuture().get(2, TimeUnit.SECONDS);
        TerminationAssertions.assertScopeCancelled(
                report.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailingTimerCleanupPreservesTheStartupFailureAndRetiresAllMembers(boolean sameFailure) throws Exception {
        AssertionError startup = new AssertionError("member timer failed");
        AssertionError cleanup = sameFailure ? startup : new AssertionError("group timer cleanup failed");
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> groupTimer = mock(ScheduledFuture.class);
        when(scheduler.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(ignored -> groupTimer)
                .thenThrow(startup);
        when(groupTimer.cancel(false)).thenThrow(cleanup);
        runtime.close();
        runtime = ParRuntime.builder()
                .register(WORKER, executor)
                .timeoutScheduler(scheduler)
                .build();
        AtomicBoolean ran = new AtomicBoolean();
        Par par = runtime.par(WORKER);

        assertThatThrownBy(() -> runtime.group("timers", TIMEOUT)
                        .par(TaskKey.<Integer>named("short"), par, TaskOptions.timeout(Duration.ofSeconds(1)), () -> {
                            ran.set(true);
                            return 1;
                        })
                        .par(TaskKey.<Integer>named("other"), par, () -> 2)
                        .runAll())
                .isSameAs(startup);
        assertThat(startup.getSuppressed()).isEmpty();
        org.mockito.Mockito.verify(groupTimer).cancel(false);
        assertThat(ran).isFalse();
        runtime.close();
        assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
    }
}

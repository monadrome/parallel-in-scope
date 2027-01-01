package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.Terminal;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ScopeBindingLifetimeTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("pool");
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final ScopeLocal<String> REGION = ScopeLocal.named("region");
    private static final TaskKey<String> READ = TaskKey.named("read");

    /** A result can settle while the execution ignores interruption. Observe both sides of return. */
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void terminalCloseRevokesItsOwnGrantsEvenInAnUnfinishedTask(Terminal terminal) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Probe probe = new Probe();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            ScopeContext captured = ScopeContext.empty().with(TRACE, "request");
            TaskOptions task = TaskOptions.inheritTimeout().binding(TENANT, "override");
            if (terminal == Terminal.GROUP || terminal == Terminal.GROUP_COMBINE) {
                GroupStart start = runtime.group("request", LIMIT)
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ZERO)
                        .binding(TENANT, "original")
                        .baseContext(captured)
                        .cancelOn(probe.signal);
                TaskGroupResult<?> result = terminal == Terminal.GROUP
                        ? start.par(READ, par, task, probe::observe).runAll()
                        : start.par(READ, par, TENANT::get)
                                .combine(TaskKey.named("combine"), par, task, values -> probe.observe())
                                .runAll();
                assertThat(result.executionExitConfirmed()).isFalse();
            } else {
                BatchOptions options = BatchOptions.timeout("request", LIMIT)
                        .revokeBindingsOnClose()
                        .binding(TENANT, "override")
                        .closeGrace(Duration.ZERO)
                        .baseContext(captured);
                if (terminal == Terminal.RACE) {
                    BatchRaceResult<String> race = par.batch(options)
                            .map(Arrays.asList(1, 2), i -> i == 1 ? probe.observe() : probe.win())
                            .raceK(1);
                    assertThat(race.winnerValuesOrThrow()).containsExactly("winner");
                    assertThat(race.executionExitConfirmed()).isFalse();
                } else {
                    BatchStart start = par.batch(options).cancelOn(probe.signal);
                    boolean exited = terminal == Terminal.BATCH
                            ? start.map(Collections.singleton(1), i -> probe.observe())
                                    .runAll()
                                    .executionExitConfirmed()
                            : start.map(Collections.singleton(1), i -> TRACE.get())
                                    .combine(par, values -> probe.observe())
                                    .runAll()
                                    .executionExitConfirmed();
                    assertThat(exited).isFalse();
                }
                // A second invocation of the same options owns a fresh grant.
                assertThat(par.batch(options)
                                .map(Collections.singleton(1), i -> TENANT.get())
                                .runAll()
                                .valuesOrThrow())
                        .containsExactly("override");
            }
            probe.returned.countDown();
            ScopeContext before = probe.checked.get(5, TimeUnit.SECONDS);
            assertThat(before.get(TENANT)).isEqualTo("override");
            assertThat(before.get(TRACE)).isEqualTo("request");
        } finally {
            probe.returned.countDown();
            pool.shutdownNow();
        }
    }

    /** A listener can fail after publishing rejection. The earlier member still owns its cleanup. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialSubmissionWaitsForSiblingCleanupBeforeRethrowingTheListenerError(boolean brokenCancel) {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(8), () -> checkPartialSubmission(brokenCancel));
    }

    private static void checkPartialSubmission(boolean brokenCancel) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService rejecting = mock(ExecutorService.class);
        ParId queued = ParId.of("queued");
        ExecutorService pending = mock(ExecutorService.class);
        AssertionError secondary = new AssertionError("cancellation callback");
        AtomicInteger cancellations = new AtomicInteger();
        CountDownLatch aborted = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        doAnswer(invocation -> {
                    ListenableFuture<?> command = invocation.getArgument(0);
                    command.addListener(
                            () -> {
                                cancellations.incrementAndGet();
                                throw secondary;
                            },
                            MoreExecutors.directExecutor());
                    return null;
                })
                .when(pending)
                .execute(any());
        ParId other = ParId.of("reject");
        AssertionError failure = new AssertionError("listener");
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<String> cleanup = new CompletableFuture<>();
        doAnswer(invocation -> {
                    await(entered);
                    ListenableFuture<?> command = invocation.getArgument(0);
                    command.addListener(
                            () -> {
                                throw failure;
                            },
                            MoreExecutors.directExecutor());
                    throw new RejectedExecutionException();
                })
                .when(rejecting)
                .execute(any());
        ManualClock clock = new ManualClock();
        try (ParRuntime runtime = ParRuntime.builder()
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .register(POOL, pool)
                .register(other, rejecting)
                .register(queued, pending)
                .build()) {
            Future<?> outcome = caller.submit(() -> {
                GroupStart start = runtime.group("handoff", Duration.ofMinutes(1))
                        .joinPolicy(JoinPolicy.AWAIT_ALL)
                        .binding(TENANT, "cleanup")
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ofSeconds(30));
                java.util.concurrent.Callable<String> reader = () -> {
                    try (Checkpoints.Registration ignored = Checkpoints.onCancellation(aborted::countDown)) {
                        entered.countDown();
                        await(aborted);
                        await(allowExit);
                        cleanup.complete(TENANT.get());
                        return "finished";
                    }
                };
                GroupStep plan = brokenCancel
                        ? start.par(
                                        TaskKey.named("queued"),
                                        runtime.par(queued),
                                        TaskOptions.timeout(LIMIT),
                                        () -> "queued")
                                .par(READ, runtime.par(POOL), reader)
                        : start.par(READ, runtime.par(POOL), reader);
                plan = plan.par(TaskKey.named("reject"), runtime.par(other), () -> "unused");
                plan = brokenCancel
                        ? plan.par(TaskKey.named("tail"), runtime.par(POOL), () -> "unsent")
                        : plan.adopt(
                                TaskKey.named("tail"),
                                com.google.common.util.concurrent.Futures.immediateFuture("settled"));
                return plan.runAll();
            });
            await(aborted);
            try {
                assertThatThrownBy(() -> outcome.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
            } finally {
                allowExit.countDown();
            }
            assertThatThrownBy(() -> outcome.get(2, TimeUnit.SECONDS)).hasCauseReference(failure);
            assertThat(cancellations).hasValue(brokenCancel ? 1 : 0);
            assertThat(failure.getSuppressed()).isEmpty();
            assertThat(cleanup).isCompletedWithValue("cleanup");
            assertThat(clock.pendingHandles()).isZero();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            aborted.countDown();
            allowExit.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }

    static Stream<Arguments> teardownCases() {
        return Arrays.stream(Terminal.values())
                .flatMap(terminal -> Stream.of(Arguments.of(terminal, false), Arguments.of(terminal, true)));
    }

    /** Force service shutdown to fail between settlement and delivery of the handle to the caller. */
    @ParameterizedTest
    @MethodSource("teardownCases")
    void admissionTeardownCannotSkipRevocation(Terminal terminal, boolean runtimeWorker) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService handoff = mock(ExecutorService.class);
        Probe probe = new Probe();
        SecurityException failure = new SecurityException("shutdown");
        Duration grace = Duration.ofMillis(100);
        Logger log = Logger.getLogger(ParRuntime.class.getName());
        Handler handler = mock(Handler.class);
        java.util.Queue<Runnable> announcements = new java.util.concurrent.ConcurrentLinkedQueue<>();
        ParRuntime.Builder builder = ParRuntime.builder().register(POOL, handoff);
        if (!runtimeWorker) {
            builder.announcements(message -> {
                // Observe revocation before even the enqueue operation has returned.
                probe.returned.countDown();
                probe.checked.orTimeout(3, TimeUnit.SECONDS).join();
                announcements.add(message);
            });
        }
        log.addHandler(handler);
        try (ParRuntime runtime = builder.build()) {
            try (AutoCloseable ignored = refuseShutdown(runtime, failure)) {
                CompletableFuture<Long> shutdown = new CompletableFuture<>();
                doAnswer(invocation -> {
                            pool.execute(invocation.getArgument(0));
                            await(probe.entered);
                            runtime.close();
                            shutdown.complete(System.nanoTime());
                            probe.signal.set(null);
                            return null;
                        })
                        .when(handoff)
                        .execute(any());
                Par par = runtime.par(POOL);
                if (terminal == Terminal.GROUP || terminal == Terminal.GROUP_COMBINE) {
                    GroupStep step = runtime.group("shutdown", LIMIT)
                            .cancelOn(probe.signal)
                            .revokeBindingsOnClose()
                            .closeGrace(grace)
                            .binding(TENANT, "A")
                            .binding(TRACE, "B")
                            .par(READ, par, () -> probe.observe(false));
                    if (terminal == Terminal.GROUP_COMBINE) {
                        assertThatThrownBy(() -> step.combine(TaskKey.named("combine"), par, values -> "unused")
                                        .runAll())
                                .isSameAs(failure);
                    } else {
                        assertThatThrownBy(step::runAll).isSameAs(failure);
                    }
                } else {
                    MappedBatch<String> step = par.batch("shutdown", LIMIT)
                            .cancelOn(probe.signal)
                            .revokeBindingsOnClose()
                            .closeGrace(grace)
                            .binding(TENANT, "A")
                            .binding(TRACE, "B")
                            .map(Collections.singleton(1), i -> probe.observe(false));
                    if (terminal == Terminal.BATCH_COMBINE) {
                        assertThatThrownBy(() ->
                                        step.combine(par, values -> "unused").runAll())
                                .isSameAs(failure);
                    } else if (terminal == Terminal.RACE) {
                        assertThatThrownBy(() -> step.raceK(1)).isSameAs(failure);
                    } else {
                        assertThatThrownBy(step::runAll).isSameAs(failure);
                    }
                }
                // A held task makes a skipped wait observable even if the handoff itself was slow.
                assertThat(System.nanoTime() - shutdown.get(2, TimeUnit.SECONDS))
                        .isGreaterThanOrEqualTo(grace.toNanos());
                if (runtimeWorker) {
                    probe.returned.countDown();
                } else {
                    // Holding the logging backend cannot hold a binding open or strand admission.
                    assertThat(announcements).hasSize(1);
                    announcements.remove().run();
                }
                assertThat(probe.checked.get(5, TimeUnit.SECONDS).get(TENANT)).isEqualTo("A");
                verify(handler, org.mockito.Mockito.timeout(3000))
                        .publish(argThat(record -> record.getLevel() == Level.WARNING
                                && record.getMessage().contains("failed handoff for 'shutdown'")
                                && record.getMessage().contains("exit confirmed=false, observations ready=false")
                                && record.getMessage().contains("Unconfirmed executions")
                                && record.getMessage().contains("=1")));
            }
        } finally {
            log.removeHandler(handler);
            probe.returned.countDown();
            pool.shutdownNow();
        }
    }

    /** Inline execution finishes before the last admission attempts service shutdown. */
    @ParameterizedTest
    @EnumSource(
            value = Terminal.class,
            names = {"BATCH", "GROUP"})
    void failedShutdownDoesNotWarnWhenCleanupIsComplete(Terminal terminal) throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SecurityException failure = new SecurityException("shutdown");
        java.util.Queue<Runnable> announcements = new java.util.concurrent.ConcurrentLinkedQueue<>();
        try (ParRuntime runtime = ParRuntime.builder()
                        .announcements(announcements::add)
                        .register(POOL, direct)
                        .build();
                AutoCloseable ignored = refuseShutdown(runtime, failure)) {
            Par par = runtime.par(POOL);
            Supplier<String> task = () -> {
                String value = TENANT.get();
                runtime.close();
                return value;
            };
            if (terminal == Terminal.GROUP) {
                GroupStep step = runtime.group("shutdown", LIMIT)
                        .revokeBindingsOnClose()
                        .binding(TENANT, "A")
                        .closeGrace(Duration.ZERO)
                        .par(READ, par, task::get);
                assertThatThrownBy(step::runAll).isSameAs(failure).hasNoSuppressedExceptions();
            } else {
                MappedBatch<String> step = par.batch("shutdown", LIMIT)
                        .revokeBindingsOnClose()
                        .binding(TENANT, "A")
                        .closeGrace(Duration.ZERO)
                        .map(Collections.singleton(1), i -> task.get());
                assertThatThrownBy(step::runAll).isSameAs(failure).hasNoSuppressedExceptions();
            }
            assertThat(runtime.inFlight()).isZero();
            assertThat(announcements).isEmpty();
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void failedShutdownRevokesGrantsBeforeThrowingFromLiveGroupSubmission() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SecurityException failure = new SecurityException("shutdown");
        CompletableFuture<ResolvedBindings> captured = new CompletableFuture<>();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build();
                AutoCloseable ignored = refuseShutdown(runtime, failure)) {
            var group = runtime.groupDraft("shutdown", LIMIT)
                    .revokeBindingsOnClose()
                    .binding(TENANT, "A")
                    .par(TaskKey.<String>named("source"), runtime.par(POOL), () -> {
                        captured.complete(ResolvedBindings.current());
                        runtime.close();
                        return TENANT.get();
                    });
            assertThatThrownBy(group::submitAll).isSameAs(failure).hasNoSuppressedExceptions();
            ResolvedBindings grants = captured.get(1, TimeUnit.SECONDS);
            assertThatThrownBy(() -> grants.find(TENANT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThat(runtime.inFlight()).isZero();
        } finally {
            direct.shutdownNow();
        }
    }

    /** The internal live batch has no caller to close its grants if delivery fails. */
    @Test
    void failedShutdownRevokesGrantsBeforeThrowingFromLiveBatchSubmission() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SecurityException failure = new SecurityException("shutdown");
        CompletableFuture<ResolvedBindings> captured = new CompletableFuture<>();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build();
                AutoCloseable ignored = refuseShutdown(runtime, failure)) {
            Par par = runtime.par(POOL);
            BatchOptions options = BatchOptions.timeout("shutdown", LIMIT)
                    .revokeBindingsOnClose()
                    .binding(TENANT, "A");
            assertThatThrownBy(() -> par.submitBatch(
                            Collections.singleton(1),
                            i -> {
                                String value = TENANT.get();
                                captured.complete(ResolvedBindings.current());
                                runtime.close();
                                return value;
                            },
                            options))
                    .isSameAs(failure)
                    .hasNoSuppressedExceptions();

            ResolvedBindings grants = captured.get(1, TimeUnit.SECONDS);
            assertThatThrownBy(() -> grants.find(TENANT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThat(runtime.inFlight()).isZero();
        } finally {
            direct.shutdownNow();
        }
    }

    /** Refuse the runtime's shutdown attempt and retain the real service for test cleanup. */
    private static AutoCloseable refuseShutdown(ParRuntime runtime, SecurityException failure)
            throws ReflectiveOperationException {
        ExecutorService refused = mock(ExecutorService.class);
        doThrow(failure).when(refused).shutdown();
        return PreparedStates.replaceRuntimeService(runtime, "timeoutActionPool", refused);
    }

    /** Reusing the same declaration can produce identical value maps with different owners. */
    @Test
    void reusingAnExplicitOnlyDeclarationGivesTheChildItsOwnGrant() {
        BindingSpec reusable = BindingSpec.INHERIT.inheritOnly().binding(TENANT, "shop");
        BindingLifetime outer = new BindingLifetime();
        BindingLifetime inner = new BindingLifetime();
        ResolvedBindings parent = reusable.resolveContext(ResolvedBindings.EMPTY, outer);
        ResolvedBindings child = reusable.resolveContext(parent, inner);
        outer.close();
        assertThatThrownBy(() -> parent.find(TENANT)).isInstanceOf(IllegalStateException.class);
        assertThat(child.find(TENANT)).isEqualTo("shop");
        inner.close();
        assertThatThrownBy(() -> child.find(TENANT)).isInstanceOf(IllegalStateException.class);
    }

    /** Internal handles own the same grants when their caller closes instead of freezing a result. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingAnUnfinishedHandleRevokesItsBindings(boolean group) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Probe probe = new Probe();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            if (group) {
                try (TaskGroup<Void> ignored = runtime.groupDraft("handle", LIMIT)
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ZERO)
                        .binding(TENANT, "A")
                        .binding(TRACE, "B")
                        .par(READ, par, () -> probe.observe(false))
                        .submitAll()) {
                    await(probe.entered);
                }
            } else {
                BatchOptions options = BatchOptions.timeout("handle", LIMIT)
                        .revokeBindingsOnClose()
                        .closeGrace(Duration.ZERO)
                        .binding(TENANT, "A")
                        .binding(TRACE, "B");
                try (TaskBatch<String> ignored =
                        par.submitBatch(Collections.singleton(1), i -> probe.observe(false), options)) {
                    await(probe.entered);
                }
            }
            probe.returned.countDown();
            assertThat(probe.checked.get(5, TimeUnit.SECONDS).get(TENANT)).isEqualTo("A");
        } finally {
            probe.returned.countDown();
            pool.shutdownNow();
        }
    }

    private static final class Probe {
        final SettableFuture<Void> signal = SettableFuture.create();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch returned = new CountDownLatch(1);
        final CompletableFuture<ScopeContext> checked = new CompletableFuture<>();

        String win() {
            await(entered);
            return "winner";
        }

        String observe() {
            return observe(true);
        }

        String observe(boolean cancel) {
            try {
                ScopeContext before = ScopeContext.capture();
                entered.countDown();
                if (cancel) {
                    signal.set(null);
                }
                await(returned);
                assertRevoked(TENANT);
                assertRevoked(TRACE);
                ScopeContext after = ScopeContext.capture();
                assertThat(after.contains(TENANT)).isFalse();
                assertThatThrownBy(() -> after.get(TRACE)).isInstanceOf(NoSuchElementException.class);
                checked.complete(before);
            } catch (Throwable failure) {
                // The cancelled future can no longer transport the execution's assertions.
                checked.completeExceptionally(failure);
                throw failure;
            }
            return "late";
        }
    }

    @Test
    void cancellationLeavesBindingsReadableDuringCleanup() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        SettableFuture<Void> signal = SettableFuture.create();
        CompletableFuture<String> read = new CompletableFuture<>();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            TaskBatchResult<String> result = runtime.par(POOL)
                    .batch("cleanup", LIMIT)
                    .cancelOn(signal)
                    .binding(TRACE, "cleanup")
                    .closeGrace(LIMIT)
                    .revokeBindingsOnClose()
                    .map(Collections.singleton(1), i -> {
                        try {
                            signal.set(null);
                            return "ignored";
                        } finally {
                            read.complete(TRACE.get());
                        }
                    })
                    .runAll();
            assertThat(result.executionExitConfirmed()).isTrue();
            assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo("cleanup");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void survivingChildKeepsItsOwnGrantsAndNeverFallsBackToAHiddenParentValue() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId inline = ParId.of("inline");
        CountDownLatch returned = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ScopeContext> observed = new CompletableFuture<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(POOL, pool)
                .register(inline, direct)
                .build()) {
            Par par = runtime.par(POOL);
            Par local = runtime.par(inline);
            runtime.group("outer", LIMIT)
                    .binding(TENANT, "outer")
                    .par(READ, local, () -> {
                        local.batchInheriting("parent")
                                .revokeBindingsOnClose()
                                .binding(TENANT, "inner")
                                .binding(TRACE, "trace")
                                .map(Collections.singleton(1), i -> {
                                    TaskOptions child = TaskOptions.inheritTimeout()
                                            .inheritOnly(TENANT, TRACE)
                                            .binding(TRACE, TRACE.get())
                                            .binding(REGION, "Tokyo");
                                    TaskFuture<String> running = par.submit(
                                            "child",
                                            () -> {
                                                entered.countDown();
                                                await(returned);
                                                try {
                                                    assertRevoked(TENANT);
                                                    assertThat(TRACE.get()).isEqualTo("trace");
                                                    assertThat(REGION.find()).contains("Tokyo");
                                                    observed.complete(ScopeContext.capture());
                                                } catch (Throwable failure) {
                                                    observed.completeExceptionally(failure);
                                                    throw failure;
                                                }
                                                return "done";
                                            },
                                            child);
                                    await(entered);
                                    return running;
                                })
                                .runAll()
                                .orThrow();
                        returned.countDown();
                        return TENANT.get();
                    })
                    .runAll()
                    .orThrow();
            ScopeContext snapshot = observed.get(5, TimeUnit.SECONDS);
            assertThat(snapshot.contains(TENANT)).isFalse();
            assertThat(snapshot.get(TRACE)).isEqualTo("trace");
            assertThat(snapshot.get(REGION)).isEqualTo("Tokyo");
        } finally {
            returned.countDown();
            pool.shutdownNow();
            direct.shutdownNow();
        }
    }

    @Test
    void aSnapshotCannotIncludeAnEarlierOwnerAndOmitOneThatClosedLater() {
        BindingLifetime earlier = new BindingLifetime();
        BindingLifetime later = mock(BindingLifetime.class);
        // The second owner closes after the first, in the middle of a capture.
        when(later.closed()).thenAnswer(call -> {
            earlier.close();
            return true;
        });
        ResolvedBindings inherited =
                BindingSpec.INHERIT.binding(TENANT, "A").resolveContext(ResolvedBindings.EMPTY, earlier);
        ResolvedBindings child = BindingSpec.INHERIT.binding(TRACE, "B").resolveContext(inherited, later);
        ScopeContext captured = child.snapshot();
        assertThat(captured.contains(TRACE)).isFalse();
        assertThat(captured.contains(TENANT)).isFalse();
    }

    @Test
    void aNewGrantNeverInheritsTheOldObjectsLifetime() {
        BindingLifetime parent = new BindingLifetime();
        BindingLifetime child = new BindingLifetime();
        ResolvedBindings inputs = BindingSpec.INHERIT
                .binding(TENANT, "A")
                .binding(TRACE, "X")
                .resolveContext(ResolvedBindings.EMPTY, parent);
        ScopeContext copy = inputs.snapshot();
        ResolvedBindings overrides =
                BindingSpec.INHERIT.binding(TENANT, copy.get(TENANT)).resolveContext(inputs, child);
        ResolvedBindings imported = BindingSpec.INHERIT.baseContext(copy).resolveContext(inputs, child);
        child.close();
        assertThatThrownBy(() -> overrides.find(TENANT)).isInstanceOf(IllegalStateException.class);
        assertThat(overrides.find(TRACE)).isEqualTo("X");
        assertThat(overrides.snapshot().get(TRACE)).isEqualTo("X");
        assertThat(imported.snapshot().contains(TRACE)).isFalse();
        assertThat(inputs.find(TENANT)).isEqualTo("A");
        parent.close();
        ResolvedBindings late =
                BindingSpec.INHERIT.inheritExcept(TENANT).resolveContext(overrides, BindingLifetime.DEFAULT);
        assertThatThrownBy(() -> late.find(TRACE)).isInstanceOf(IllegalStateException.class);
        assertThat(late.find(TENANT)).isNull();
        assertThat(copy.get(TENANT)).isEqualTo("A");
    }

    private static void assertRevoked(ScopeLocal<String> key) {
        assertThatThrownBy(key::get).isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
        assertThatThrownBy(() -> key.find().orElse("fallback")).isInstanceOf(IllegalStateException.class);
    }

    private static void await(CountDownLatch gate) {
        assertThat(Uninterruptibles.awaitUninterruptibly(gate, 5, TimeUnit.SECONDS))
                .isTrue();
    }
}

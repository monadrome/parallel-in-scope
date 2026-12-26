package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ScopeBindingLifetimeTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ParId POOL = ParId.of("pool");
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final ScopeLocal<String> REGION = ScopeLocal.named("region");
    private static final TaskKey<String> READ = TaskKey.named("read");

    enum Terminal {
        BATCH,
        BATCH_COMBINE,
        GROUP,
        GROUP_COMBINE,
        RACE
    }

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
    @Test
    void partialSubmissionWaitsForSiblingCleanupBeforeRethrowingTheListenerError() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService rejecting = org.mockito.Mockito.mock(ExecutorService.class);
        ParId other = ParId.of("reject");
        AssertionError failure = new AssertionError("listener");
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<String> cleanup = new CompletableFuture<>();
        org.mockito.Mockito.doAnswer(invocation -> {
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
                .execute(org.mockito.ArgumentMatchers.any());
        try (ParRuntime runtime = ParRuntime.builder()
                .register(POOL, pool)
                .register(other, rejecting)
                .build()) {
            GroupStep plan = runtime.group("handoff", LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .binding(TENANT, "cleanup")
                    .revokeBindingsOnClose()
                    .closeGrace(Duration.ofSeconds(3))
                    .par(READ, runtime.par(POOL), () -> {
                        entered.countDown();
                        try {
                            new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException cancelled) {
                            cleanup.complete(TENANT.get());
                        }
                        return "finished";
                    })
                    .par(TaskKey.named("reject"), runtime.par(other), () -> "unused")
                    .par(TaskKey.named("tail"), runtime.par(POOL), () -> "unsent");
            assertThatThrownBy(plan::runAll).isSameAs(failure);
            assertThat(cleanup).isCompletedWithValue("cleanup");
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    /** Force service shutdown to fail between settlement and delivery of the handle to the caller. */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void admissionTeardownCannotSkipRevocation(boolean group) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService handoff = org.mockito.Mockito.mock(ExecutorService.class);
        Probe probe = new Probe();
        SecurityException failure = new SecurityException("shutdown");
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, handoff).build()) {
            java.lang.reflect.Field field = ParRuntime.class.getDeclaredField("timeoutActionPool");
            field.setAccessible(true);
            ExecutorService services = (ExecutorService) field.get(runtime);
            try {
                ExecutorService refused = org.mockito.Mockito.mock(ExecutorService.class);
                org.mockito.Mockito.doThrow(failure).when(refused).shutdown();
                field.set(runtime, refused);
                org.mockito.Mockito.doAnswer(invocation -> {
                            pool.execute(invocation.getArgument(0));
                            await(probe.entered);
                            runtime.close();
                            probe.signal.set(null);
                            return null;
                        })
                        .when(handoff)
                        .execute(org.mockito.ArgumentMatchers.any());
                Par par = runtime.par(POOL);
                if (group) {
                    GroupStep step = runtime.group("shutdown", LIMIT)
                            .cancelOn(probe.signal)
                            .revokeBindingsOnClose()
                            .closeGrace(Duration.ZERO)
                            .binding(TENANT, "A")
                            .binding(TRACE, "B")
                            .par(READ, par, () -> probe.observe(false));
                    assertThatThrownBy(step::runAll).isSameAs(failure);
                } else {
                    MappedBatch<String> step = par.batch("shutdown", LIMIT)
                            .cancelOn(probe.signal)
                            .revokeBindingsOnClose()
                            .closeGrace(Duration.ZERO)
                            .binding(TENANT, "A")
                            .binding(TRACE, "B")
                            .map(Collections.singleton(1), i -> probe.observe(false));
                    assertThatThrownBy(step::runAll).isSameAs(failure);
                }
                probe.returned.countDown();
                assertThat(probe.checked.get(5, TimeUnit.SECONDS).get(TENANT)).isEqualTo("A");
            } finally {
                services.shutdownNow();
            }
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
                ScopeContext before = ScopeContext.current();
                entered.countDown();
                if (cancel) {
                    signal.set(null);
                }
                await(returned);
                assertRevoked(TENANT);
                assertRevoked(TRACE);
                ScopeContext after = ScopeContext.current();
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
                                                    observed.complete(ScopeContext.current());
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
        BindingLifetime later = org.mockito.Mockito.mock(BindingLifetime.class);
        // The second owner closes after the first, in the middle of a capture.
        org.mockito.Mockito.when(later.closed()).thenAnswer(call -> {
            earlier.close();
            return true;
        });
        ActiveBindings inherited =
                ScopeBindings.INHERIT.binding(TENANT, "A").resolveContext(ActiveBindings.EMPTY, earlier);
        ActiveBindings child = ScopeBindings.INHERIT.binding(TRACE, "B").resolveContext(inherited, later);
        ScopeContext captured = child.snapshot();
        assertThat(captured.contains(TRACE)).isFalse();
        assertThat(captured.contains(TENANT)).isFalse();
    }

    @Test
    void aNewGrantNeverInheritsTheOldObjectsLifetime() {
        BindingLifetime parent = new BindingLifetime();
        BindingLifetime child = new BindingLifetime();
        ActiveBindings inputs = ScopeBindings.INHERIT
                .binding(TENANT, "A")
                .binding(TRACE, "X")
                .resolveContext(ActiveBindings.EMPTY, parent);
        ScopeContext copy = inputs.snapshot();
        ActiveBindings overrides =
                ScopeBindings.INHERIT.binding(TENANT, copy.get(TENANT)).resolveContext(inputs, child);
        ActiveBindings imported = ScopeBindings.INHERIT.baseContext(copy).resolveContext(inputs, child);
        child.close();
        assertThatThrownBy(() -> overrides.find(TENANT)).isInstanceOf(IllegalStateException.class);
        assertThat(overrides.find(TRACE)).isEqualTo("X");
        assertThat(overrides.snapshot().get(TRACE)).isEqualTo("X");
        assertThat(imported.snapshot().contains(TRACE)).isFalse();
        assertThat(inputs.find(TENANT)).isEqualTo("A");
        parent.close();
        ActiveBindings late =
                ScopeBindings.INHERIT.inheritExcept(TENANT).resolveContext(overrides, BindingLifetime.DEFAULT);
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

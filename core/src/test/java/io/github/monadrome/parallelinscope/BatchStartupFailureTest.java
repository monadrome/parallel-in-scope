package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Separate rollback before the registry is complete from cleanup after an executor accepted work. */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchStartupFailureTest {
    private static final ParId POOL = ParId.of("worker");
    private static final ScopeLocal<String> KEY = ScopeLocal.named("tenant");
    private static final Duration LIMIT = Duration.ofMinutes(1);

    @ParameterizedTest
    @EnumSource(BatchAdmissionFixture.Terminal.class)
    void rollbackDeliversTheCheckpointTimeoutBeforeRetiringItsAlarm(BatchAdmissionFixture.Terminal terminal)
            throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var confirmed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        var failure = new AssertionError("late assembly failure");
        try (var fixture = new BatchCombineFixture();
                AutoCloseable ignored = PreparedStates.failBatchAssembly(confirmed, failure)) {
            fixture.mapper.action = worker::execute;
            var combine = new AtomicInteger();
            MappedBatch<Integer> batch = fixture.map
                    .batch("assembly", LIMIT)
                    .closeGrace(Duration.ofSeconds(2))
                    .map(List.of(1), value -> {
                        try (var registration = Checkpoints.onCancellation(() -> events.add("abort"))) {
                            fixture.clock.advanceWithoutFiring(LIMIT);
                            var timeout = assertThrows(CancellationException.class, Checkpoints::checkpoint);
                            confirmed.countDown();
                            assertThrows(InterruptedException.class, () -> release.await(10, TimeUnit.SECONDS));
                            events.add("interrupted");
                            throw timeout;
                        }
                    });

            assertThatThrownBy(() -> terminal.run(fixture.combine, batch, combine))
                    .isSameAs(failure);
            assertThat(confirmed.getCount()).isZero();
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
            assertThat(fixture.clock.pendingHandles()).isZero();
            assertThat(combine.get()).isZero();
            assertThat(events).containsExactly("abort", "interrupted");
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void failedAssemblyDrainsSubmissionWhileAnotherThreadOwnsCancellation() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var request = SettableFuture.<Void>create();
        var claimed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var resumed = new CompletableFuture<Boolean>();
        var failure = new AssertionError("batch assembly");
        try (var fixture = new BatchCombineFixture();
                AutoCloseable ignored = PreparedStates.failBatchAssembly(claimed, failure)) {
            fixture.mapper.action = worker::execute;
            var batch = fixture.map
                    .batch("assembly", LIMIT)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .cancelOn(request)
                    .closeGrace(Duration.ZERO)
                    .map(List.of(1), value -> {
                        try (var registration = Checkpoints.onCancellation(() -> {
                            claimed.countDown();
                            resumed.complete(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS));
                        })) {
                            request.set(null);
                            return value;
                        }
                    });

            assertThatThrownBy(batch::runAll).isSameAs(failure);
            // The broadcaster has yet to reach the submission signal. Recovery must settle it independently.
            assertThat(fixture.runtime.inFlight()).isZero();
            assertThat(resumed.isDone()).isFalse();
            release.countDown();
            assertThat(resumed.get(2, TimeUnit.SECONDS)).isTrue();
            fixture.runtime.close();
            assertThat(fixture.runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void incompletePreparationCancelsThePrefixAndRevokesItsInputs() throws Exception {
        ExecutorService pool = MoreExecutors.newDirectExecutorService();
        List<ExecutionPhaseHintFuture<?>> prepared = new ArrayList<>();
        List<ResolvedBindings> grants = new ArrayList<>();
        AtomicBoolean started = new AtomicBoolean();
        AssertionError failure = new AssertionError("second preparation");
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build();
                AutoCloseable ignored = PreparedStates.capturePreparations(prepared, grants, failure)) {
            assertThatThrownBy(() -> runtime.par(POOL)
                            .batch("partial", LIMIT)
                            .binding(KEY, "one")
                            .revokeBindingsOnClose()
                            .map(Arrays.asList(1, 2, 3), value -> {
                                started.set(true);
                                return value;
                            })
                            .runAll())
                    .isSameAs(failure);
            assertThat(started).isFalse();
            assertThat(prepared).hasSize(1);
            assertThat(prepared.get(0).isCancelled()).isTrue();
            assertThatThrownBy(() -> grants.get(0).find(KEY))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    /** A completed mapper cannot settle the still-unconnected submission signal on its own. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedAssemblyDrainsSubmissionAndDiagnosesOnlyOutstandingWork(boolean held) throws Exception {
        ExecutorService pool = held ? Executors.newSingleThreadExecutor() : MoreExecutors.newDirectExecutorService();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(held ? 1 : 0);
        CompletableFuture<ResolvedBindings> grants = new CompletableFuture<>();
        CompletableFuture<Integer> active = new CompletableFuture<>();
        AssertionError failure = new AssertionError("batch assembly");
        List<Runnable> messages = new ArrayList<>();
        Logger log = Logger.getLogger(ParRuntime.class.getName());
        Handler handler = mock(Handler.class);
        log.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder()
                        .register(POOL, pool)
                        .announcements(messages::add)
                        .build();
                AutoCloseable sample = PreparedStates.sampleAdmissionAtCleanup(runtime, active);
                AutoCloseable ignored = PreparedStates.failBatchAssembly(entered, failure)) {
            assertThatThrownBy(() -> runtime.par(POOL)
                            .batch("assembly", LIMIT)
                            .binding(KEY, "one")
                            .revokeBindingsOnClose()
                            .closeGrace(Duration.ZERO)
                            .map(Collections.singleton(1), value -> {
                                grants.complete(ResolvedBindings.current());
                                entered.countDown();
                                Uninterruptibles.awaitUninterruptibly(release);
                                return value;
                            })
                            .runAll())
                    .isSameAs(failure);
            assertThat(active.get(3, TimeUnit.SECONDS)).isZero();
            ResolvedBindings captured = grants.get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> captured.find(KEY))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThat(runtime.inFlight()).isZero();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isEqualTo(!held);
            release.countDown();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
            if (held) {
                assertThat(messages).hasSize(1);
                messages.get(0).run();
                verify(handler)
                        .publish(argThat(record -> Level.WARNING.equals(record.getLevel())
                                && record.getMessage().contains("failed handoff for 'assembly'")
                                && record.getMessage().contains("exit confirmed=false, observations ready=false")
                                && record.getMessage().contains("assembly=1")));
            } else {
                assertThat(messages).isEmpty();
            }
        } finally {
            log.removeHandler(handler);
            release.countDown();
            pool.shutdownNow();
        }
    }
}

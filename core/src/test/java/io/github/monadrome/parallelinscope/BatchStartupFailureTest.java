package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Separate rollback before the registry is complete from cleanup after an executor accepted work. */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchStartupFailureTest {
    private static final ParId POOL = ParId.of("worker");
    private static final ScopeLocal<String> KEY = ScopeLocal.named("tenant");
    private static final Duration LIMIT = Duration.ofMinutes(1);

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

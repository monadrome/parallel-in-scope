package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.PreparedStates.Terminal;
import java.time.Duration;
import java.util.Collections;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Cross-check public terminals where the runtime and the synchronous caller have different duties. */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScopeLifecycleTest {
    private static final ParId POOL = ParId.of("worker");

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void refusingRequestSourcePreservesFailureAndStartsNoWork(Terminal terminal) throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        SettableFuture<Void> source = SettableFuture.create();
        Exception failure = new Exception("registration failed");
        ListenableFuture<Void> refused = PreparedStates.failingSignal(source, failure);
        AtomicBoolean entered = new AtomicBoolean();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            assertThatThrownBy(() -> terminal.run(runtime.par(POOL), refused, Duration.ZERO, () -> {
                        entered.set(true);
                        return "unexpected";
                    }))
                    .isSameAs(failure);
            assertThat(entered).isFalse();
            assertThat(source.set(null)).isTrue();
            assertThat(runtime.inFlight()).isZero();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(2))).isTrue();
        } finally {
            direct.shutdownNow();
        }
    }

    /** Hold a worker after admission. The task and the run each have their own release condition. */
    @ParameterizedTest
    @EnumSource(Terminal.class)
    void admissionEndsBeforeLogicalWaiting(Terminal terminal) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Future<ScopeTermination> result = caller.submit(
                    () -> terminal.run(runtime.par(POOL), SettableFuture.create(), Duration.ofSeconds(1), () -> {
                        entered.countDown();
                        Uninterruptibles.awaitUninterruptibly(release);
                        return "ready";
                    }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // execute() may still be returning on the caller. Once released, admission stays at zero.
            org.awaitility.Awaitility.await()
                    .atMost(3, TimeUnit.SECONDS)
                    .until(() -> runtime.snapshot().activeAdmissions() == 0);
            assertThat(result.isDone()).isFalse();
            assertThat(runtime.inFlight()).isOne();
            assertThat(runtime.snapshot().undrainedBatches()).isOne();
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isOne();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            release.countDown();
            assertThat(result.get(5, TimeUnit.SECONDS).successful()).isTrue();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
        } finally {
            release.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void runtimeTracksTheExecutionPastSynchronousReturn(Terminal terminal) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        SettableFuture<Void> stop = SettableFuture.create();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Queue<Runnable> announcements = new ConcurrentLinkedQueue<>();
        Logger log = Logger.getLogger(ParRuntime.class.getName());
        Handler handler = mock(Handler.class);
        log.addHandler(handler);
        try (ParRuntime runtime = ParRuntime.builder()
                .register(POOL, pool)
                .announcements(announcements::add)
                .build()) {
            Future<ScopeTermination> result =
                    caller.submit(() -> terminal.run(runtime.par(POOL), stop, Duration.ZERO, () -> {
                        entered.countDown();
                        Uninterruptibles.awaitUninterruptibly(release);
                        return "late";
                    }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            stop.set(null);
            ScopeTermination outcome = result.get(5, TimeUnit.SECONDS);
            assertThat(outcome.kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(verifyNotNull(outcome.cancellationReason()).kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            runtime.close();
            assertThat(runtime.snapshot().unexitedExecutionSignals()).isOne();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isFalse();
            release.countDown();
            assertThat(runtime.awaitQuiescence(Duration.ofSeconds(5))).isTrue();
            assertThat(pool.isShutdown()).isFalse();

            // Delivery can lag actual execution exit. The timeout must still be reported once.
            assertThat(announcements).hasSize(1);
            announcements.remove().run();
            verify(handler)
                    .publish(argThat(record -> Level.WARNING.equals(record.getLevel())
                            && record.getMessage().contains("Cleanup budget exhausted for 'scope'")));
        } finally {
            log.removeHandler(handler);
            release.countDown();
            caller.shutdownNow();
            pool.shutdownNow();
        }
    }

    /** Empty scopes have no exit slot to release. They cannot spend a cleanup budget or need a warning. */
    @Test
    void emptyScopesAreAlreadyDrainedEvenAtZeroGrace() throws Exception {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        Queue<Runnable> messages = new ConcurrentLinkedQueue<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(POOL, direct)
                .announcements(messages::add)
                .build()) {
            TaskBatchResult<Integer> batch = runtime.par(POOL)
                    .batch("empty", Duration.ofSeconds(5))
                    .closeGrace(Duration.ZERO)
                    .map(Collections.<Integer>emptyList(), value -> value)
                    .runAll();
            assertThat(batch.executionExitConfirmed()).isTrue();
            assertThat(batch.cleanupTimedOut()).isFalse();
            assertThat(runtime.group("empty", Duration.ofSeconds(5))
                            .closeGrace(Duration.ZERO)
                            .runAll()
                            .executionExitConfirmed())
                    .isTrue();
            assertThat(messages).isEmpty();
            runtime.close();
            assertThat(runtime.awaitQuiescence(Duration.ZERO)).isTrue();
        } finally {
            direct.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void zeroGraceWithCompleteObservationsDoesNotWarn(Terminal terminal) {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        Queue<Runnable> announcements = new ConcurrentLinkedQueue<>();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(POOL, direct)
                .announcements(announcements::add)
                .build()) {
            assertThat(terminal.run(runtime.par(POOL), SettableFuture.create(), Duration.ZERO, () -> "ok")
                            .successful())
                    .isTrue();
            assertThat(announcements).isEmpty();
        } finally {
            direct.shutdownNow();
        }
    }
}

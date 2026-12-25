package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Controls cancellation before handoff, during execution and after the terminal command returns. */
class BatchCombineCancellationTest {
    private final SettleSignallingExecutor mapper =
            new SettleSignallingExecutor(MoreExecutors.newDirectExecutorService(), 1);
    private final SettleSignallingExecutor terminal =
            new SettleSignallingExecutor(MoreExecutors.newDirectExecutorService(), 1);
    private final ExecutorService canceller = Executors.newSingleThreadExecutor();
    private final ParRuntime runtime = ParRuntime.builder()
            .register(ParId.of("io"), mapper)
            .register(ParId.of("cpu"), terminal)
            .recordStats()
            .build();
    private final Par io = runtime.par(ParId.of("io"));
    private final Par cpu = runtime.par(ParId.of("cpu"));
    private final SettableFuture<Void> disconnect = SettableFuture.create();
    private final CountDownLatch committed = new CountDownLatch(1);

    @AfterEach
    void close() throws InterruptedException {
        runtime.close();
        canceller.shutdown();
        mapper.shutdownNow();
        terminal.shutdownNow();
        assertThat(canceller.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private BatchOptions options(JoinPolicy policy) {
        return BatchOptions.timeout("prices", Duration.ofSeconds(30))
                .joinPolicy(policy)
                .cancelOn(disconnect);
    }

    private void holdCascadeUntilReturn(SettleSignallingExecutor executor) {
        Objects.requireNonNull(TaskExecutionContext.current())
                .multiTaskContext()
                .cancellationToken()
                .addStateListener(state -> {
                    committed.countDown();
                    SettleSignallingExecutor.await(executor.markedRunReturned());
                });
    }

    private void disconnectDuring(SettleSignallingExecutor executor) {
        executor.markCurrentRun();
        canceller.execute(() -> disconnect.set(null));
        SettleSignallingExecutor.await(committed);
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void committedRequestCancellationPreventsHandoffEvenWithSuccessfulElements(JoinPolicy policy) {
        BatchCombinedResult<Integer, Integer> result = io.mapAndCombine(
                Collections.singletonList(5),
                price -> {
                    holdCascadeUntilReturn(mapper);
                    disconnectDuring(mapper);
                    return price;
                },
                options(policy),
                cpu,
                values -> 42);
        assertThat(result.batchResult().valuesOrThrow()).containsExactly(5);
        assertThat(terminal.handedOff().getCount()).isEqualTo(1);
        TerminationAssertions.assertCancelled(
                result.terminalResult().termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void abortReturningPartialDataCannotTriggerCombine(JoinPolicy policy) {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        BatchCombinedResult<String, String> result = io.mapAndCombine(
                Collections.singletonList(1),
                index -> {
                    try (Checkpoints.Registration registration = Checkpoints.onCancellation(closed::incrementAndGet)) {
                        holdCascadeUntilReturn(mapper);
                        disconnectDuring(mapper);
                        return "truncated";
                    }
                },
                options(policy),
                cpu,
                values -> {
                    calls.incrementAndGet();
                    return "report";
                });
        assertThat(closed).hasValue(1);
        assertThat(result.batchResult().results().get(0).termination().kind())
                .isEqualTo(TaskTermination.Kind.CANCELLED);
        assertThat(calls).hasValue(0);
        assertThat(terminal.handedOff().getCount()).isEqualTo(1);
        assertThat(result.terminalResult().termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void recordedCombineFailureOutranksRequestCancellation(JoinPolicy policy) {
        IllegalStateException failure = new IllegalStateException("report failed");
        BatchCombinedResult<Integer, String> result = io.mapAndCombine(
                Collections.singletonList(5),
                price -> {
                    holdCascadeUntilReturn(terminal);
                    return price;
                },
                options(policy),
                cpu,
                values -> {
                    disconnectDuring(terminal);
                    throw failure;
                });
        assertThat(result.batchResult().valuesOrThrow()).containsExactly(5);
        assertThat(result.batchResult().termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
        assertThat(result.terminalResult().throwable()).isSameAs(failure);
        assertThatThrownBy(result::orThrow).isSameAs(failure);
        assertThatThrownBy(result::terminalValueOrThrow).isSameAs(failure);
        assertThat(result.termination().failure()).isSameAs(failure);
        assertThat(runtime.stats().failedScopes()).isEqualTo(1);
        assertThat(runtime.stats().cancelledScopes()).isZero();
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void cancellationAfterInlineCombineReturnsCannotUndoSuccess(JoinPolicy policy) {
        ExecutorService disconnecting = new ForwardingExecutorService() {
            @Override
            protected ExecutorService delegate() {
                return terminal;
            }

            @Override
            public void execute(Runnable command) {
                super.execute(command);
                disconnect.set(null);
            }
        };
        try (ParRuntime local = ParRuntime.builder()
                .register(ParId.of("mapper"), mapper)
                .register(ParId.of("report"), disconnecting)
                .recordStats()
                .build()) {
            BatchCombinedResult<Integer, Integer> result = local.par(ParId.of("mapper"))
                    .mapAndCombine(
                            Collections.singletonList(5),
                            price -> price,
                            options(policy),
                            local.par(ParId.of("report")),
                            values -> 42);
            assertThat(disconnect.isDone()).isTrue();
            assertThat(result.terminalValueOrThrow()).isEqualTo(42);
            assertThat(result.termination().successful()).isTrue();
            assertThat(local.stats().successfulScopes()).isOne();
        }
    }

    @Test
    void lingeringMapperReleasesOtherInputsAfterCancellation() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch release = new CountDownLatch(1);
        try (ParRuntime local =
                ParRuntime.builder().register(ParId.of("pool"), pool).build()) {
            try {
                // Keep control of release even if a regression strands the synchronous caller.
                WeakReference<byte[]> first = canceller
                        .submit(() -> cancelDuringSecondMapper(local.par(ParId.of("pool")), release))
                        .get(10, TimeUnit.SECONDS);
                Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
                    System.gc();
                    return first.get() == null;
                });
            } finally {
                release.countDown();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private WeakReference<byte[]> cancelDuringSecondMapper(Par par, CountDownLatch release) {
        byte[] first = new byte[1];
        TaskBatchResult<Integer> result = par.map(
                Arrays.asList(first, new byte[2]),
                bytes -> {
                    if (bytes.length == 2) {
                        disconnect.set(null);
                        Uninterruptibles.awaitUninterruptibly(release);
                    }
                    return bytes.length;
                },
                options(JoinPolicy.AWAIT_ALL).closeGrace(Duration.ZERO));
        assertThat(result.executionExitConfirmed()).isFalse();
        assertThat(result.results().get(0).successful()).isTrue();
        return new WeakReference<>(first);
    }
}

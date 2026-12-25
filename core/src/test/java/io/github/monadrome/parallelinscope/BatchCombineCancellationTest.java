package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Holds the cancellation cascade after commit so the running task can publish its own result. */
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
    void close() {
        runtime.close();
        canceller.shutdownNow();
        mapper.shutdownNow();
        terminal.shutdownNow();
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
}

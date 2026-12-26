package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.CANCELLED;
import static io.github.monadrome.parallelinscope.TaskTermination.Kind.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0023")
class C0023CombinedCancellationBeforeQuiescenceContractTest {
    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final ParId DIRECT = ParId.of("direct");
    private static final ParId WORKERS = ParId.of("workers");
    private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ParRuntime runtime = ParRuntime.builder()
            .register(DIRECT, direct)
            .register(WORKERS, workers)
            .build();
    private final Par par = runtime.par(DIRECT);
    private final Par async = runtime.par(WORKERS);
    private final BatchOptions options = BatchOptions.timeout("batch", BUDGET);

    @AfterEach
    void close() {
        runtime.close();
        workers.shutdownNow();
        direct.shutdownNow();
    }

    // CONTRACT-TDD-008
    @Test
    void callerCancellationDuringCombineLeavesEverySuccessfulElementReadable() throws Exception {
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger combines = new AtomicInteger();
        try {
            BatchCombinedResult<String, String> result = par.batch(
                            options.cancelOn(signal).closeGrace(Duration.ZERO))
                    .map(List.of("one", "two"), s -> s.equals("one") ? null : s)
                    .<String>combine(async, values -> {
                        combines.incrementAndGet();
                        signal.set(null);
                        try {
                            Checkpoints.checkAwait(new CountDownLatch(1));
                            throw new AssertionError("cancellation did not interrupt the combine");
                        } finally {
                            holdUntilReleased(release);
                        }
                    })
                    .runAll();
            TaskBatchResult<String> batch = result.batchResult();
            assertThat(batch.termination().kind()).isEqualTo(ScopeTermination.Kind.CANCELLED);
            assertThat(batch.termination().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(batch.orThrow()).isSameAs(batch);
            assertThat(batch.results()).hasSize(2);
            assertThat(batch.results().get(0).valueOrThrow()).isNull();
            assertThat(batch.results().get(1).valueOrThrow()).isEqualTo("two");
            assertThat(batch.valuesOrThrow()).containsExactly(null, "two");
            assertThat(batch.failedTaskResult()).isEmpty();
            assertThat(batch.terminationKindCounts()).isEqualTo(Map.of(SUCCESS, 2));
            assertThat(result.terminalResult().termination().kind()).isEqualTo(CANCELLED);
            assertThat(result.terminalResult().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThatThrownBy(result::orThrow).isInstanceOf(CancellationException.class);
            assertThatThrownBy(result::terminalValueOrThrow).isInstanceOf(CancellationException.class);
            assertThat(combines.get()).isEqualTo(1);
            assertThat(result.executionExitConfirmed()).isFalse();
            assertThat(result.unexitedExecutions().values()).containsExactly(1);
            assertThat(result.terminal()).isNull();
            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(BUDGET)).isTrue();
            assertThat(result.executionExitConfirmed()).isFalse();
            assertThat(result.terminal()).isNull();
        } finally {
            release.countDown();
        }
    }

    private static void holdUntilReleased(CountDownLatch release) {
        if (!Uninterruptibles.awaitUninterruptibly(release, 45, TimeUnit.SECONDS)) {
            throw new AssertionError("fixture release did not arrive");
        }
    }
}

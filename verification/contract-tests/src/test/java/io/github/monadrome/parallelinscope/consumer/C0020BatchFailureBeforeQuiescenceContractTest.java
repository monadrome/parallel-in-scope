package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.CANCELLED;
import static io.github.monadrome.parallelinscope.TaskTermination.Kind.FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0020")
class C0020BatchFailureBeforeQuiescenceContractTest {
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

    // CONTRACT-TDD-003
    @Test
    void laterErrorOutranksEarlierCancellationAndSnapshotSurvivesExit() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AssertionError boom = new AssertionError("failure");
        AtomicInteger combines = new AtomicInteger();
        try {
            BatchCombinedResult<Integer, Integer> result = async.batch(
                            options.parallelism(2).closeGrace(Duration.ZERO))
                    .map(List.of(0, 1), i -> {
                        if (i == 0) {
                            started.countDown();
                            holdUntilReleased(release);
                            return i;
                        }
                        Checkpoints.checkAwait(started);
                        throw boom;
                    })
                    .combine(par, values -> combines.incrementAndGet())
                    .runAll();
            TaskBatchResult<Integer> batch = result.batchResult();
            assertThat(batch.results().get(0).termination().kind()).isEqualTo(CANCELLED);
            assertThat(batch.failedTaskResult().orElseThrow())
                    .isSameAs(batch.results().get(1));
            assertThatThrownBy(batch::orThrow).isSameAs(boom);
            assertThatThrownBy(batch::valuesOrThrow).isSameAs(boom);
            assertThatThrownBy(result::orThrow).isSameAs(boom);
            assertThatThrownBy(result::terminalValueOrThrow).isSameAs(boom);
            assertThat(result.terminalResult().cancellationReason().kind())
                    .isEqualTo(CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(combines.get()).isZero();
            assertThat(batch.terminationKindCounts()).isEqualTo(Map.of(CANCELLED, 1, FAILED, 1));
            assertThat(batch.executionExitConfirmed()).isFalse();
            assertThat(batch.unexitedExecutions()).isNotEmpty();
            assertThat(batch.completions()).hasSize(2);
            assertThat(batch.completions().get(0)).isNull();

            release.countDown();
            runtime.close();
            assertThat(runtime.awaitQuiescence(BUDGET)).isTrue();
            assertThat(batch.executionExitConfirmed()).isFalse();
            assertThat(batch.completions().get(0)).isNull();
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

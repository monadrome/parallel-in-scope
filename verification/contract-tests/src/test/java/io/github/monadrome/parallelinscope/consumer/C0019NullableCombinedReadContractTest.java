package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0019")
class C0019NullableCombinedReadContractTest {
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
    private final BatchOptions options = BatchOptions.timeout("batch", BUDGET);

    @AfterEach
    void close() {
        runtime.close();
        workers.shutdownNow();
        direct.shutdownNow();
    }

    // CONTRACT-TDD-002
    @Test
    void successfulBatchAndCombineRetainNullsOrderAndReaderInterrupt() throws Exception {
        AtomicInteger maps = new AtomicInteger();
        AtomicInteger combines = new AtomicInteger();
        BatchCombinedResult<String, String> result = par.mapAndCombine(
                List.of("a", "b", "c"),
                s -> {
                    maps.incrementAndGet();
                    return s.equals("b") ? s : null;
                },
                options,
                par,
                values -> {
                    combines.incrementAndGet();
                    assertThat(values).containsExactly(null, "b", null);
                    return null;
                });
        TaskBatchResult<String> batch = result.batchResult();
        Thread.currentThread().interrupt();
        try {
            assertThat(result.orThrow()).isSameAs(result);
            assertThat(result.terminalValueOrThrow()).isNull();
            assertThat(result.terminalResult().successful()).isTrue();
            assertThat(batch.orThrow()).isSameAs(batch);
            assertThat(batch.valuesOrThrow()).containsExactly(null, "b", null);
            assertThat(batch.results()).hasSize(3);
            assertThat(batch.results().get(0).valueOrThrow()).isNull();
            assertThat(batch.results().get(1).valueOrThrow()).isEqualTo("b");
            assertThat(batch.results().get(2).valueOrThrow()).isNull();
            assertThat(batch.failedTaskResult()).isEmpty();
            assertThat(batch.terminationKindCounts()).isEqualTo(Map.of(SUCCESS, 3));
            assertThat(result.executionExitConfirmed()).isTrue();
            assertThat(result.unexitedExecutions()).isEmpty();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(maps.get()).isEqualTo(3);
        assertThat(combines.get()).isEqualTo(1);
    }
}

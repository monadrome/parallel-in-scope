package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.TaskTermination.Kind.CANCELLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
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
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0022")
class C0022PrecancelledCombinedReadContractTest {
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

    // CONTRACT-TDD-005
    @Test
    void precancelledElementsSelectFirstCancellationAndSkipCombine() {
        AtomicInteger calls = new AtomicInteger();
        BatchCombinedResult<Integer, Integer> result = par.mapAndCombine(
                List.of(0, 1),
                i -> calls.incrementAndGet(),
                options.cancelOn(Futures.immediateFuture(true)),
                par,
                values -> calls.incrementAndGet());
        TaskBatchResult<Integer> batch = result.batchResult();
        Throwable first = batch.results().get(0).throwable();
        assertThat(first).isInstanceOf(CancellationException.class);
        assertThat(batch.failedTaskResult()).isEmpty();
        assertThat(batch.terminationKindCounts()).isEqualTo(Map.of(CANCELLED, 2));
        assertThatThrownBy(batch::orThrow).isSameAs(first);
        assertThatThrownBy(batch::valuesOrThrow).isSameAs(first);
        assertThatThrownBy(result::orThrow).isSameAs(first);
        assertThatThrownBy(result::terminalValueOrThrow).isSameAs(first);
        assertThat(result.terminalResult().termination().kind()).isEqualTo(CANCELLED);
        assertThat(calls.get()).isZero();
    }
}

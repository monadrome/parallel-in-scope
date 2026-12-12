package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Cancellation during finally can leave an element observation missing even after the worker returns.
 */
@Tag("C-0036")
class C0036FrozenBatchExitContractTest extends ExecutionContextFixture {

    @Test
    void batchFreezesBeforeCancelledFinallyExits() throws Exception {
        HeldExit held = new HeldExit();
        AtomicInteger terminals = new AtomicInteger();
        try (ParRuntime rt = runtime(worker, direct)) {
            Future<?> cancellation = caller.submit(held::cancel);
            BatchCombinedResult<Integer, Integer> result;
            try {
                result = rt.defaultPar()
                        .mapAndCombine(
                                List.of(0),
                                i -> held.run(),
                                options(1).closeGrace(Duration.ZERO).cancelOn(held.signal),
                                rt.par(INLINE),
                                values -> terminals.incrementAndGet());
                cancellation.get(WAIT, SECONDS);
                cancelled(result.batchResult().results().get(0), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
                cancelled(result.terminalResult(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
                assertThat(result.executionExitConfirmed()).isFalse();
                assertThat(result.unexitedExecutions()).containsEntry("batch", 1);
                assertThat(result.batchResult().completions()).hasSize(1);
                assertThat(result.batchResult().completions().get(0)).isNull();
            } finally {
                held.release.countDown();
            }
            worker.submit(() -> {}).get(WAIT, SECONDS);
            assertThat(result.batchResult().completions().get(0)).isNull();
            assertThat(result.executionExitConfirmed()).isFalse();
            assertThat(terminals.get()).isZero();
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Each element and the terminal combine mutate separate copies. Both may succeed with null.
 */
@Tag("C-0031")
class C0031BatchTerminalContextContractTest extends ExecutionContextFixture {

    @Test
    void batchTerminalHasItsOwnCopyAndPreservesNulls() throws Exception {
        worker.submit(() -> context.set(new StringBuilder("worker"))).get(WAIT, SECONDS);
        context.set(new StringBuilder("batch"));
        AtomicInteger calls = new AtomicInteger();
        List<String> stamps = new CopyOnWriteArrayList<>();
        try (ParRuntime rt = runtime(worker, direct)) {
            BatchCombinedResult<String, String> result = rt.defaultPar()
                    .mapAndCombine(
                            List.of(0, 1, 2),
                            i -> {
                                String value = stamp(i);
                                stamps.add(value);
                                return i == 1 ? null : value;
                            },
                            options(1),
                            rt.par(INLINE),
                            values -> {
                                calls.incrementAndGet();
                                assertThat(values).containsExactly("batch0", null, "batch2");
                                assertThat(stamp(3)).isEqualTo("batch3");
                                return null;
                            });
            assertThat(result.terminalValueOrThrow()).isNull();
            assertThat(calls.get()).isEqualTo(1);
            assertThat(stamps).containsExactly("batch0", "batch1", "batch2");
            successfulBatch(result.batchResult(), "batch0", null, "batch2");
            assertThat(result.terminalResult().successful()).isTrue();
            assertThat(result.terminal().successful()).isTrue();
            assertThat(result.terminal().result()).isNull();
            assertThat(result.executionExitConfirmed()).isTrue();
            assertThat(context.get().toString()).isEqualTo("batch");
            assertThat(worker.submit(() -> context.get().toString()).get(WAIT, SECONDS))
                    .isEqualTo("worker");
        }
    }
}

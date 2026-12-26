package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.CombinedBatch;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0140")
class C0140BatchInputFailureContractTest extends ScopedBatchFixture {
    @Test
    void aNullElementConsumesTheBatchAndEmptyInputsNeverRunCallbacks() throws Exception {
        runInRuntime((p, child, pool) -> emptyAndNull(p));
    }

    private static void emptyAndNull(Par p) {
        AtomicInteger calls = new AtomicInteger();
        java.util.function.Function<Integer, Integer> count = n -> calls.incrementAndGet();
        MappedBatch<Integer> invalid = p.batch("nulls", LIMIT).map(Arrays.asList(4, null), count);
        expect(NullPointerException.class, invalid::runAll);
        eq(0, calls.get());
        expect(IllegalStateException.class, invalid::runAll);
        List<Integer> empty = Collections.emptyList();
        TaskBatchResult<Integer> result =
                p.batch("empty", LIMIT).map(empty, count).runAll();
        check(result.termination().successful(), "empty plain batch");
        eq(empty, result.valuesOrThrow());
        CombinedBatch<Integer, Integer> combined =
                p.batch("noValues", LIMIT).map(empty, count).combine(p, values -> calls.incrementAndGet());
        expect(IllegalArgumentException.class, combined::runAll);
        eq(0, calls.get());
    }
}

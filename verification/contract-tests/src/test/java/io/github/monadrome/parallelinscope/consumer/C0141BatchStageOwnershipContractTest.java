package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.BatchStart;
import io.github.monadrome.parallelinscope.CombinedBatch;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.Par;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0141")
class C0141BatchStageOwnershipContractTest extends ScopedBatchFixture {
    @Test
    void onlyTheOwnerCanAdvanceAndAdmissionConsumesEvenAnOrphan() throws Exception {
        runInRuntime((p, child, pool) -> stages(p, pool));
    }

    private static void stages(Par p, ExecutorService pool) throws Exception {
        List<Integer> one = Collections.singletonList(1);
        BatchStart start = p.batch("ownership", LIMIT);
        pool.submit(() -> {
                    expect(IllegalStateException.class, () -> start.map(one, n -> n));
                })
                .get(10, TimeUnit.SECONDS);
        MappedBatch<Integer> mapped = start.map(one, n -> n);
        expect(IllegalStateException.class, () -> start.map(one, n -> n));
        pool.submit(() -> {
                    expect(IllegalStateException.class, mapped::runAll);
                })
                .get(10, TimeUnit.SECONDS);
        CombinedBatch<Integer, Integer> combined = mapped.combine(p, values -> values.get(0));
        expect(IllegalStateException.class, mapped::runAll);
        eq(1, combined.runAll().terminalValueOrThrow());
        expect(IllegalStateException.class, combined::runAll);
        MappedBatch<Integer> orphan = p.batchInheriting("orphan").map(Collections.<Integer>emptyList(), n -> n);
        expect(IllegalArgumentException.class, orphan::runAll);
        expect(IllegalStateException.class, orphan::runAll);
    }
}

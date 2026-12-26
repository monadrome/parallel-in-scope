package io.github.monadrome.parallelinscope.consumer;

import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.Par;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0142")
class C0142DeferredBatchQuorumContractTest extends ScopedBatchFixture {
    @Test
    void invalidQuorumsAllowRetryAndWinnersCountDistinctPositions() throws Exception {
        runInRuntime((p, child, pool) -> quorum(p));
    }

    private static void quorum(Par p) {
        Inputs input = new Inputs();
        MappedBatch<Integer> mapped = p.batch("quorum", LIMIT).map(input, n -> n == 0 ? null : Integer.valueOf(7));
        expect(IllegalArgumentException.class, () -> mapped.raceK(0));
        expect(IllegalArgumentException.class, () -> mapped.raceK(-1));
        input.data.add(0);
        BatchRaceResult<Integer> result = mapped.raceK(3);
        eq(3, result.winnerIndices().size());
        eq(3, new HashSet<>(result.winnerIndices()).size());
        List<Integer> values = result.winnerValuesOrThrow();
        eq(3, values.size());
        eq(2, Collections.frequency(values, 7));
        eq(1, Collections.frequency(values, null));
        expect(IllegalStateException.class, mapped::runAll);

        List<Integer> one = Collections.singletonList(1);
        MappedBatch<Integer> all =
                p.batch("await", LIMIT).joinPolicy(JoinPolicy.AWAIT_ALL).map(one, n -> n);
        expect(IllegalArgumentException.class, () -> all.raceK(1));
        eq(one, all.runAll().valuesOrThrow());
        MappedBatch<Integer> shortBatch = p.batch("shortBatch", LIMIT).map(one, n -> n);
        expect(IllegalArgumentException.class, () -> shortBatch.raceK(2));
        expect(IllegalStateException.class, shortBatch::runAll);
    }
}

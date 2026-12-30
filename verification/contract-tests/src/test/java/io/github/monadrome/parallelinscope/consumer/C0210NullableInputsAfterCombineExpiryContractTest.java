package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.Checkpoints;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0210")
class C0210NullableInputsAfterCombineExpiryContractTest extends DeadlineScopeFixture {
    @Test
    void aTimedOutCombineLeavesTheSuccessfulInputsReadable() throws Exception {
        AtomicReference<List<Integer>> seen = new AtomicReference<>();
        BatchCombinedResult<Integer, Integer> result = bounded(workers.submit(() -> inline.batch("combine", SHORT)
                .map(asList(1, 2), x -> x == 1 ? null : x)
                .combine(inline, values -> {
                    seen.set(values);
                    Checkpoints.checkSleep(LONG);
                    return 2;
                })
                .runAll()));
        assertEquals(asList(null, 2), seen.get());
        cancelled(result.termination(), DEADLINE_EXCEEDED);
        cancelled(result.terminalResult(), DEADLINE_EXCEEDED);
        assertEquals(asList(null, 2), result.batchResult().valuesOrThrow());
        assertThrows(CancellationException.class, result::terminalValueOrThrow);
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** One refusal during refill leaves a successful prefix and the same handoff cause in the scope and every suffix position. */
@Tag("C-0075")
class C0075SingleRefillRefusalContractTest extends SingleRefusalFixture {

    @Test
    void rc02RefillListenerErrorPreservesSuccessAndEntireRejectedSuffix() throws Exception {
        RejectOnce worker = new RejectOnce(1, true);
        AtomicIntegerArray calls = new AtomicIntegerArray(4);
        TaskBatchResult<Integer> batch = map(worker, JoinPolicy.FAIL_FAST, 4, i -> {
            calls.incrementAndGet(i);
            return 37;
        });

        assertEquals(4, batch.results().size());
        assertEquals(1, calls.get(0));
        assertEquals(Integer.valueOf(37), batch.results().get(0).valueOrThrow());
        for (int i = 1; i < 4; i++) {
            assertEquals(0, calls.get(i), "mapper at index " + i);
            assertRejectedPosition(batch, i, worker.handoff);
        }
        assertEquals(ScopeTermination.Kind.FAILED, batch.termination().kind());
        assertRejected(batch.termination().failureCause(), worker.handoff);
        assertListenerRan(worker);
    }
}

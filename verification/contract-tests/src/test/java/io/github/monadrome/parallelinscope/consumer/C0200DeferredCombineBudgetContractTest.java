package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0200")
class C0200DeferredCombineBudgetContractTest extends DeadlineScopeFixture {
    @Test
    void aDeferredCombineCanExpireWhileItsInputIsPending() throws Exception {
        for (JoinPolicy policy : JoinPolicy.values()) {
            SettableFuture<Integer> pending = SettableFuture.create();
            AtomicInteger bodies = new AtomicInteger();
            TaskGroupResult<Integer> result = bounded(workers.submit(() -> runtime.group("short-combine", LONG)
                    .joinPolicy(policy)
                    .adopt(FIRST, pending)
                    .combine(TOTAL, inline, TaskOptions.timeout(SHORT), values -> bodies.incrementAndGet())
                    .runAll()));
            assertEquals(0, bodies.get());
            cancelled(result.termination(), DEADLINE_EXCEEDED);
            cancelled(result.resultOf(FIRST), DEADLINE_EXCEEDED);
            cancelled(result.terminalResult(), DEADLINE_EXCEEDED);
            assertTrue(pending.isCancelled());
            assertTrue(result.deadlineNanos() - result.startTimeNanos() > GUARD.toNanos());
        }
    }
}

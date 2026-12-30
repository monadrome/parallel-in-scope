package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0207")
class C0207RejectedAdoptionCombineContractTest extends DeadlineScopeFixture {
    @Test
    void adoptedListenerFailureIsAResultUnderAwaitAll() {
        BrokenListener source = new BrokenListener();
        AtomicInteger combines = new AtomicInteger();
        TaskGroupResult<Integer> result = runtime.group("adoption", LONG)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(FIRST, source)
                .par(SECOND, inline, () -> 2)
                .combine(TOTAL, inline, values -> combines.incrementAndGet())
                .runAll();
        assertTrue(source.isCancelled());
        assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
        assertEquals(FIRST.name(), result.failedTaskName());
        FailureCause failure = result.resultOf(FIRST).failureCause();
        assertEquals(FailureCause.Kind.SUBMISSION_REJECTED, failure.kind());
        assertSame(source.problem, failure.cause().getCause());
        assertTrue(result.resultOf(SECOND).successful());
        cancelled(result.terminalResult(), ABORTED_BY_FAIL_FAST);
        assertEquals(0, combines.get());
    }
}

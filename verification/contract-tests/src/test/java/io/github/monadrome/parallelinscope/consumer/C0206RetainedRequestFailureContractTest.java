package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CombinedGroupStep;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0206")
class C0206RetainedRequestFailureContractTest extends DeadlineScopeFixture {
    @Test
    void retainedRequestListenerFailureReleasesAdoptedAndDeferredWork() throws Exception {
        BrokenListener request = new BrokenListener();
        SettableFuture<Integer> adopted = SettableFuture.create();
        AtomicInteger calls = new AtomicInteger();
        CombinedGroupStep<Integer> group = runtime.group("startup", LONG)
                .cancelOn(request)
                .adopt(FIRST, adopted)
                .par(SECOND, inline, calls::incrementAndGet)
                .combine(TOTAL, inline, values -> calls.incrementAndGet());
        assertEquals(0, request.listeners.get());
        assertSame(request.problem, assertThrows(RejectedExecutionException.class, group::runAll));
        assertThrows(IllegalStateException.class, group::runAll);
        assertTrue(adopted.isCancelled());
        assertFalse(request.isDone());
        assertTrue(request.origin.set(1));
        assertEquals(0, calls.get());
        TaskGroupResult<Void> unaffected = bounded(workers.submit(() -> runtime.group("unrelated", SHORT)
                .adopt(FIRST, SettableFuture.<Integer>create())
                .runAll()));
        cancelled(unaffected.termination(), DEADLINE_EXCEEDED);
        runtime.close();
        assertTrue(runtime.awaitQuiescence(GUARD));
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_MEMBER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0208")
class C0208DirectCancellationBeforeExpiryContractTest extends DeadlineScopeFixture {
    @Test
    void directPrimaryDoesNotRewriteTheLaterGroupTimeoutOnPendingWork() throws Exception {
        SettableFuture<Integer> directSource = SettableFuture.create();
        assertTrue(directSource.cancel(false));
        SettableFuture<Integer> pending = SettableFuture.create();
        TaskGroupResult<Integer> result = bounded(workers.submit(() -> runtime.group("primary", SHORT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(FIRST, directSource)
                .adopt(SECOND, pending)
                .combine(TOTAL, inline, values -> 3)
                .runAll()));
        directPrimary(result);
        cancelled(result.resultOf(SECOND), DEADLINE_EXCEEDED);
        cancelled(result.terminalResult(), DEADLINE_EXCEEDED);
        assertTrue(pending.isCancelled());
    }

    private static void directPrimary(TaskGroupResult<?> result) {
        cancelled(result.termination(), CANCELLED_BY_MEMBER);
        assertEquals(FIRST.name(), result.termination().cancellationReason().source());
        cancelled(result.resultOf(FIRST), CANCELLED_BY_CALLER);
        assertNull(result.failedTaskName());
        assertFalse(result.failedTaskResult().isPresent());
        assertThrows(CancellationException.class, result::orThrow);
    }
}

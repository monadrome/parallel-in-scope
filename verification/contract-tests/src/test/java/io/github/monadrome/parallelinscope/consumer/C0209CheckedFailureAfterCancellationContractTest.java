package io.github.monadrome.parallelinscope.consumer;

import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0209")
class C0209CheckedFailureAfterCancellationContractTest extends DeadlineScopeFixture {
    @Test
    void aLaterFailureOutranksAnEarlierDirectCancellation() {
        SettableFuture<Integer> source = SettableFuture.create();
        assertTrue(source.cancel(false));
        TimeoutException failure = new TimeoutException("business");
        TaskGroupResult<Void> result = runtime.group("priority", LONG)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .adopt(FIRST, source)
                .par(SECOND, inline, () -> {
                    throw failure;
                })
                .runAll();
        cancelled(result.resultOf(FIRST), CANCELLED_BY_CALLER);
        assertEquals(SECOND.name(), result.failedTaskName());
        assertSame(failure, result.termination().failure());
        assertEquals(
                FailureCause.Kind.USER_CODE_FAILURE,
                result.termination().failureCause().kind());
        assertSame(
                failure,
                assertThrows(java.util.concurrent.CompletionException.class, result::orThrow)
                        .getCause());
    }
}

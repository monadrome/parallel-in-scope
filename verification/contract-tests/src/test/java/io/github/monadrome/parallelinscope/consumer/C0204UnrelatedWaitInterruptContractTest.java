package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0204")
class C0204UnrelatedWaitInterruptContractTest extends DeadlineScopeFixture {
    @Test
    void aNegativeWaitAndAnUnrelatedInterruptCannotCancelTheScope() {
        TaskGroupResult<Void> result = runtime.group("interrupt", LONG)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .par(FIRST, inline, () -> {
                    CountDownLatch closed = new CountDownLatch(1);
                    assertFalse(Checkpoints.checkAwait(closed, Duration.ofSeconds(Long.MIN_VALUE)));
                    Checkpoints.checkpoint();
                    // Set only the interrupt flag of this waiter. A cancellation signal would change the group outcome.
                    Thread.currentThread().interrupt();
                    try {
                        assertTrue(Checkpoints.remaining().isPresent());
                        assertTrue(Thread.currentThread().isInterrupted());
                        Checkpoints.checkAwait(closed);
                        return 0;
                    } catch (LeanCancellationException interrupted) {
                        assertTrue(Thread.currentThread().isInterrupted());
                        throw interrupted;
                    } finally {
                        Thread.interrupted();
                    }
                })
                .par(SECOND, inline, () -> 2)
                .runAll();
        assertEquals(ScopeTermination.Kind.FAILED, result.termination().kind());
        assertEquals(
                FailureCause.Kind.USER_CODE_FAILURE,
                result.resultOf(FIRST).failureCause().kind());
        assertTrue(result.termination().failure() instanceof LeanCancellationException);
        assertTrue(result.termination().failure().getCause() instanceof InterruptedException);
        assertTrue(result.resultOf(SECOND).successful());
    }
}

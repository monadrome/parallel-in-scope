package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.common.util.concurrent.ListenableFuture;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0096")
class C0096SuccessfulResultReadsContractTest {
    @Test
    void successfulSnapshotsReturnTheOriginalValueIncludingNull() throws Exception {
        assertSuccess(new Object());
        assertSuccess(null);
    }

    private static void assertSuccess(Object value) throws Exception {
        ImmediateResult<Object> result = ImmediateResult.succeeded(value);
        assertEquals(TaskTermination.Kind.SUCCESS, result.termination().kind());
        assertTrue(result.successful());
        assertSame(value, result.termination().value());
        assertNull(result.throwable());
        assertNull(result.failureCause());
        assertNull(result.cancellationReason());

        Object successBranch = new Object();
        assertSame(
                successBranch,
                result.fold(
                        actual -> {
                            assertSame(value, actual);
                            return successBranch;
                        },
                        cause -> fail("Success selected the failure branch"),
                        reason -> fail("Success selected the cancellation branch")));

        ListenableFuture<Object> future = result.asFuture();
        assertTrue(future.isDone());
        assertFalse(future.isCancelled());
        assertFalse(future.cancel(false));
        assertFalse(future.cancel(true));
        assertTrue(future.isDone());
        assertFalse(future.isCancelled());

        Thread caller = Thread.currentThread();
        boolean originalInterrupt = Thread.interrupted();
        try {
            assertThrows(Exception.class, () -> future.get(0, null));
            assertReads(result, future, value, false);
            caller.interrupt();
            assertReads(result, future, value, true);
        } finally {
            Thread.interrupted();
            if (originalInterrupt) {
                caller.interrupt();
            }
        }
    }

    private static void assertReads(
            ImmediateResult<Object> result, ListenableFuture<Object> future, Object value, boolean interrupted)
            throws Exception {
        assertNull(result.throwable());
        assertEquals(interrupted, Thread.currentThread().isInterrupted());
        assertSame(value, result.valueOrThrow());
        assertEquals(interrupted, Thread.currentThread().isInterrupted());
        assertSame(value, future.get());
        assertEquals(interrupted, Thread.currentThread().isInterrupted());
        assertSame(value, future.get(0, TimeUnit.NANOSECONDS));
        assertEquals(interrupted, Thread.currentThread().isInterrupted());
    }
}

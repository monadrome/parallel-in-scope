package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0097")
class C0097ThrowableDeliveryContractTest {
    @Test
    void failedAndCancelledSnapshotsDeliverTheSameThrowableWithoutRenderingIt() throws Exception {
        List<String> renderingCalls = new ArrayList<>();
        class UnrenderableCancellation extends CancellationException {
            @Override
            public String toString() {
                renderingCalls.add("toString");
                throw new AssertionError("Cancellation throwable was rendered");
            }

            @Override
            public String getMessage() {
                renderingCalls.add("getMessage");
                throw new AssertionError("Cancellation throwable message was read");
            }
        }
        class UnrenderableFailure extends RuntimeException {
            @Override
            public String toString() {
                renderingCalls.add("toString");
                throw new AssertionError("Ordinary throwable was rendered");
            }

            @Override
            public String getMessage() {
                renderingCalls.add("getMessage");
                throw new AssertionError("Ordinary throwable message was read");
            }
        }

        Throwable cancellation = new UnrenderableCancellation();
        assertPair(
                cancellation,
                FailureCause.userCodeFailure(cancellation),
                CancellationReason.cancelledByCaller("caller"));

        Throwable failure = new UnrenderableFailure();
        assertPair(
                failure, FailureCause.submissionRejected(failure), CancellationReason.cancelledByParentScope("parent"));

        assertTrue(renderingCalls.isEmpty(), () -> "Unexpected throwable calls " + renderingCalls);
    }

    private static void assertPair(Throwable throwable, FailureCause cause, CancellationReason reason)
            throws Exception {
        ImmediateResult<Object> failed = ImmediateResult.failed(cause);
        assertEquals(TaskTermination.Kind.FAILED, failed.termination().kind());
        assertFalse(failed.successful());
        assertFailureCause(failed.failureCause(), cause.kind(), throwable);
        assertFailureCause(failed.termination().failureCause(), cause.kind(), throwable);
        assertNull(failed.cancellationReason());
        assertNull(failed.termination().cancellationReason());
        Object failureBranch = new Object();
        assertSame(
                failureBranch,
                failed.fold(
                        value -> fail("Failure selected the success branch"),
                        actual -> {
                            assertFailureCause(actual, cause.kind(), throwable);
                            return failureBranch;
                        },
                        actual -> fail("Failure selected the cancellation branch")));

        ImmediateResult<Object> cancelled = ImmediateResult.cancelled(reason, throwable);
        assertEquals(TaskTermination.Kind.CANCELLED, cancelled.termination().kind());
        assertFalse(cancelled.successful());
        assertNull(cancelled.failureCause());
        assertNull(cancelled.termination().failureCause());
        assertReason(cancelled.cancellationReason(), reason);
        assertReason(cancelled.termination().cancellationReason(), reason);
        Object cancellationBranch = new Object();
        assertSame(
                cancellationBranch,
                cancelled.fold(
                        value -> fail("Cancellation selected the success branch"),
                        actual -> fail("Cancellation selected the failure branch"),
                        actual -> {
                            assertReason(actual, reason);
                            return cancellationBranch;
                        }));

        assertDelivery(failed, TaskTermination.Kind.FAILED, throwable);
        assertDelivery(cancelled, TaskTermination.Kind.CANCELLED, throwable);
    }

    private static void assertFailureCause(FailureCause actual, FailureCause.Kind category, Throwable throwable) {
        assertNotNull(actual);
        assertEquals(category, actual.kind());
        assertTrue(actual.cause() == throwable, "FailureCause changed the throwable reference");
    }

    private static void assertReason(CancellationReason actual, CancellationReason expected) {
        assertNotNull(actual);
        assertEquals(expected.kind(), actual.kind());
        assertEquals(expected.source(), actual.source());
    }

    private static void assertDelivery(ImmediateResult<Object> result, TaskTermination.Kind kind, Throwable throwable)
            throws Exception {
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
            assertReads(result, future, throwable, false);
            caller.interrupt();
            assertReads(result, future, throwable, true);
        } finally {
            Thread.interrupted();
            if (originalInterrupt) {
                caller.interrupt();
            }
        }

        List<Object> completions = new ArrayList<>();
        Futures.addCallback(
                future,
                new FutureCallback<Object>() {
                    @Override
                    public void onSuccess(Object value) {
                        completions.add(new Object());
                    }

                    @Override
                    public void onFailure(Throwable delivered) {
                        completions.add(delivered);
                    }
                },
                MoreExecutors.directExecutor());
        assertEquals(1, completions.size());
        assertTrue(completions.get(0) == throwable, "Guava callback changed the throwable reference");

        ImmediateResult<Object> carried = Futures.immediateFuture(result).get();
        assertTrue(carried == result, "Guava changed the carried snapshot reference");
        assertEquals(kind, carried.termination().kind());

        String throwableType = throwable.getClass().getSimpleName();
        String diagnostic = result.toString();
        assertTrue(diagnostic.contains(kind.name()));
        assertTrue(diagnostic.contains(throwableType));
        assertTrue(future.toString().contains(throwableType));
    }

    private static void assertReads(
            ImmediateResult<Object> result, ListenableFuture<Object> future, Throwable throwable, boolean interrupted) {
        Thread caller = Thread.currentThread();
        assertTrue(result.throwable() == throwable, "throwable() changed the stored reference");
        assertEquals(interrupted, caller.isInterrupted());

        ExecutionException direct = assertThrows(ExecutionException.class, result::valueOrThrow);
        assertEquals(interrupted, caller.isInterrupted());
        assertTrue(direct.getCause() == throwable, "valueOrThrow() changed the cause reference");
        assertEquals(throwable.getClass().getName(), direct.getMessage());

        ExecutionException untimed = assertThrows(ExecutionException.class, future::get);
        assertEquals(interrupted, caller.isInterrupted());
        assertTrue(untimed.getCause() == throwable, "get() changed the cause reference");

        ExecutionException timed = assertThrows(ExecutionException.class, () -> future.get(0, TimeUnit.NANOSECONDS));
        assertEquals(interrupted, caller.isInterrupted());
        assertTrue(timed.getCause() == throwable, "Timed get changed the cause reference");
    }
}

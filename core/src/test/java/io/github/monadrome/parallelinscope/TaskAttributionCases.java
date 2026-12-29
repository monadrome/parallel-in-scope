package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

final class TaskAttributionCases {
    private TaskAttributionCases() {}

    enum Event {
        VALUE,
        NULL,
        THROWABLE_VALUE,
        CANCEL,
        INTERRUPTION,
        CANCELLATION,
        TIMEOUT,
        WRAPPED,
        ERROR
    }

    static final class Outcome {
        final Event event;
        final @Nullable Object value;
        final @Nullable Throwable failure;

        Outcome(Event event) {
            this.event = event;
            value = event == Event.THROWABLE_VALUE ? new Exception() : event == Event.VALUE ? new Object() : null;
            switch (event) {
                case INTERRUPTION:
                    failure = new InterruptedException();
                    break;
                case CANCELLATION:
                    failure = new CancellationException();
                    break;
                case TIMEOUT:
                    failure = new TimeoutException();
                    break;
                case WRAPPED:
                    failure = new Exception(new CancellationException());
                    break;
                case ERROR:
                    failure = new AssertionError();
                    break;
                default:
                    failure = null;
            }
        }

        void settle(SettableFuture<Object> delegate) {
            if (event == Event.CANCEL) assertTrue(delegate.cancel(false));
            else if (failure != null) assertTrue(delegate.setException(failure));
            else assertTrue(delegate.set(value));
        }

        @Nullable
        Object run() {
            if (failure != null) PreparedStates.throwUnchecked(failure);
            return value;
        }

        void check(Task<Object> task, CancellationReason.@Nullable Kind reason, String input) throws Exception {
            TaskTermination<Object> pinned = verifyNotNull(Futures.getDone(task.terminationFuture()));
            ImmediateResult<Object> frozen = ImmediateResult.fromTask(task);
            TaskExitObservation<Object> observation = verifyNotNull(Futures.getDone(task.completionFuture()));
            assertSame(pinned, task.termination(), input);
            assertSame(pinned, frozen.termination(), input);
            TaskTermination.Kind expected = reason != null
                    ? TaskTermination.Kind.CANCELLED
                    : failure == null ? TaskTermination.Kind.SUCCESS : TaskTermination.Kind.FAILED;
            assertEquals(expected, pinned.kind(), input);
            assertEquals(expected, observation.termination().kind(), input);
            if (reason != null) {
                assertEquals(reason, verifyNotNull(frozen.cancellationReason()).kind(), input);
                assertEquals(
                        reason,
                        verifyNotNull(observation.termination().cancellationReason())
                                .kind(),
                        input);
                assertNull(observation.result(), input);
                assertNull(task.failure(), input);
                if (failure instanceof CancellationException) assertSame(failure, frozen.throwable(), input);
                else {
                    LeanCancellationException cancellation =
                            assertInstanceOf(LeanCancellationException.class, frozen.throwable(), input);
                    String message = verifyNotNull(cancellation.getMessage());
                    assertTrue(message.contains(task.taskName()) && message.contains(reason.name()), input);
                    if (event == Event.CANCEL)
                        assertInstanceOf(CancellationException.class, cancellation.getCause(), input);
                    else assertSame(failure, cancellation.getCause(), input);
                }
            } else if (failure != null) {
                assertTrue(verifyNotNull(pinned.failureCause()).userCodeFailure(), input);
                assertSame(failure, task.failure(), input);
                assertSame(failure, frozen.throwable(), input);
                assertSame(failure, observation.failure(), input);
            } else {
                assertSame(value, pinned.value(), input);
                assertSame(value, frozen.valueOrThrow(), input);
                assertSame(value, observation.result(), input);
            }
        }
    }
}

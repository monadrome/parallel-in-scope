package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Reuses the same throwable as a value, two failure categories and every cancellation reason. */
class FrozenOutcomePropertyTest {
    private static Map<CancellationReason.Kind, CancellationReason> reasons(String source) {
        return Map.of(
                CancellationReason.Kind.CANCELLED_BY_CALLER, CancellationReason.cancelledByCaller(source),
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE, CancellationReason.cancelledByParentScope(source),
                CancellationReason.Kind.CANCELLED_BY_MEMBER, CancellationReason.cancelledByMember(source),
                CancellationReason.Kind.DEADLINE_EXCEEDED, CancellationReason.deadlineExceeded(source),
                CancellationReason.Kind.ABORTED_BY_FAIL_FAST, CancellationReason.abortedByFailFast(source),
                CancellationReason.Kind.QUORUM_REACHED, CancellationReason.quorumReached(source));
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "different-source", ""})
    void payloadAndSourceNeverSelectTheBranch(String source) throws Exception {
        CancellationException shared = new CancellationException();
        for (Object value : Arrays.asList(null, new Object(), shared)) {
            exercise(ImmediateResult.succeeded(value), TaskTermination.Kind.SUCCESS, value, null);
        }
        for (boolean rejection : List.of(true, false)) {
            FailureCause cause =
                    rejection ? FailureCause.submissionRejected(shared) : FailureCause.userCodeFailure(shared);
            assertEquals(rejection, cause.submissionRejected());
            assertEquals(!rejection, cause.userCodeFailure());
            assertEquals(
                    rejection ? FailureCause.Kind.SUBMISSION_REJECTED : FailureCause.Kind.USER_CODE_FAILURE,
                    cause.kind());
            assertSame(shared, cause.cause());
            exercise(ImmediateResult.failed(cause), TaskTermination.Kind.FAILED, cause, shared);
        }
        Map<CancellationReason.Kind, CancellationReason> inputs = reasons(source);
        assertEquals(Set.of(CancellationReason.Kind.values()), inputs.keySet());
        for (Map.Entry<CancellationReason.Kind, CancellationReason> entry : inputs.entrySet()) {
            CancellationReason reason = entry.getValue();
            assertEquals(entry.getKey(), reason.kind());
            assertEquals(source, reason.source());
            exercise(ImmediateResult.cancelled(reason, shared), TaskTermination.Kind.CANCELLED, reason, shared);
        }
    }

    private static void exercise(
            ImmediateResult<Object> result,
            TaskTermination.Kind kind,
            @Nullable Object payload,
            @Nullable Throwable failure)
            throws Exception {
        TaskTermination<Object> termination = result.termination();
        String input = kind + " payload=" + payload;
        boolean success = kind == TaskTermination.Kind.SUCCESS;
        assertEquals(kind, termination.kind(), input);
        assertEquals(success, result.successful(), input);
        assertEquals(success, termination.successful(), input);
        assertSame(success ? payload : null, termination.value(), input);
        assertSame(kind == TaskTermination.Kind.FAILED ? payload : null, termination.failureCause(), input);
        assertSame(kind == TaskTermination.Kind.CANCELLED ? payload : null, termination.cancellationReason(), input);
        assertSame(termination.failureCause(), result.failureCause(), input);
        assertSame(termination.cancellationReason(), result.cancellationReason(), input);
        assertSame(failure, result.throwable(), input);
        ListenableFuture<Object> adapted = result.asFuture();
        for (boolean interrupt : List.of(false, true)) {
            try {
                if (interrupt) Thread.currentThread().interrupt();
                for (long timeout : new long[] {Long.MIN_VALUE, 0, Long.MAX_VALUE}) {
                    assertTrue(adapted.isDone(), input);
                    assertFalse(adapted.cancel(interrupt), input);
                    assertFalse(adapted.isCancelled(), input);
                    if (success) {
                        assertSame(payload, result.valueOrThrow(), input);
                        assertSame(payload, adapted.get(), input);
                        assertSame(payload, adapted.get(timeout, TimeUnit.DAYS), input);
                    } else {
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, result::valueOrThrow, input)
                                        .getCause(),
                                input);
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, adapted::get, input)
                                        .getCause(),
                                input);
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, () -> adapted.get(timeout, TimeUnit.DAYS), input)
                                        .getCause(),
                                input);
                    }
                    assertEquals(interrupt, Thread.currentThread().isInterrupted(), input);
                }

                for (boolean frozen : List.of(true, false)) {
                    for (String action : List.of("return", "null", "throw")) {
                        String step = input + " viaResult=" + frozen + " action=" + action;
                        List<TaskTermination.Kind> calls = new ArrayList<>();
                        List<Object> args = new ArrayList<>();
                        RuntimeException sentinel = new IllegalStateException();
                        Object returned = action.equals("null") ? null : new Object();
                        Function<TaskTermination.Kind, Function<Object, Object>> handler = branch -> argument -> {
                            calls.add(branch);
                            args.add(argument);
                            if (action.equals("throw")) throw sentinel;
                            return returned;
                        };
                        Function<Object, Object> onValue = handler.apply(TaskTermination.Kind.SUCCESS);
                        Function<Object, Object> onFailure = handler.apply(TaskTermination.Kind.FAILED);
                        Function<Object, Object> onCancel = handler.apply(TaskTermination.Kind.CANCELLED);
                        Supplier<Object> fold = () -> frozen
                                ? result.fold(onValue, onFailure, onCancel)
                                : termination.fold(onValue, onFailure, onCancel);
                        if (action.equals("throw"))
                            assertSame(sentinel, assertThrows(IllegalStateException.class, fold::get, step), step);
                        else assertSame(returned, fold.get(), step);
                        assertEquals(List.of(kind), calls, step);
                        assertSame(payload, args.get(0), step);
                        assertEquals(interrupt, Thread.currentThread().isInterrupted(), step);
                    }
                }
            } finally {
                Thread.interrupted();
            }
        }
    }

    private static IntStream listenerMasks() {
        return IntStream.range(0, 1 << 4);
    }

    @ParameterizedTest
    @MethodSource("listenerMasks")
    void eachListenerRunsOnceOnItsOwnExecutorWithoutReopeningTheTask(int directMask) throws Exception {
        AtomicInteger entries = new AtomicInteger();
        ExecutionPhaseHintFuture<Integer> command = ExecutionPhaseHintFuture.create(entries::incrementAndGet);
        Task<Integer> task = Task.of("once", CancellationToken.create(), command);
        command.run();
        ListenableFuture<Integer> adapter = ImmediateResult.fromTask(task).asFuture();
        List<Integer> deliveries = new ArrayList<>();
        List<Integer> expected = new ArrayList<>();
        List<Runnable> deferred = new ArrayList<>();
        List<Integer> accepted = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int id = i;
            boolean direct = (directMask & (1 << id)) != 0;
            adapter.addListener(() -> deliveries.add(id), action -> {
                accepted.add(id);
                if (direct) action.run();
                else deferred.add(action);
            });
            if (direct) expected.add(id);
            assertEquals(expected, deliveries);
            assertFalse(adapter.cancel(direct));
            assertEquals(1, Futures.getDone(adapter));
            assertEquals(i + 1, accepted.size());
        }
        assertEquals(List.of(0, 1, 2, 3), accepted);
        // Drain in reverse so an executor receiving a different listener fails at that step.
        int remaining = deferred.size();
        for (int id = 3; id >= 0; id--) {
            if ((directMask & (1 << id)) != 0) continue;
            expected.add(id);
            deferred.get(--remaining).run();
            assertEquals(expected, deliveries, "mask=" + directMask + " listener=" + id);
        }
        assertEquals(0, remaining);
        assertEquals(4, deliveries.size());
        assertEquals(1, entries.get());
    }

    @Test
    @SuppressWarnings("NullAway") // Deliberately invalid factory and handler arguments.
    void nullChecksRunBeforeAnyHandlerEvenForAnUnselectedBranch() {
        CancellationReason reason = CancellationReason.cancelledByCaller();
        Exception failure = new Exception();
        assertThrows(NullPointerException.class, () -> TaskTermination.failed(null));
        assertThrows(NullPointerException.class, () -> TaskTermination.cancelled(null));
        assertThrows(NullPointerException.class, () -> FailureCause.submissionRejected(null));
        assertThrows(NullPointerException.class, () -> FailureCause.userCodeFailure(null));
        assertThrows(NullPointerException.class, () -> ImmediateResult.failed(null));
        assertThrows(NullPointerException.class, () -> ImmediateResult.cancelled(null, failure));
        assertThrows(NullPointerException.class, () -> ImmediateResult.cancelled(reason, null));
        for (ImmediateResult<Object> result : List.of(
                ImmediateResult.succeeded(null),
                ImmediateResult.failed(FailureCause.userCodeFailure(failure)),
                ImmediateResult.cancelled(reason, failure))) {
            AtomicInteger calls = new AtomicInteger();
            Function<Object, Integer> handler = ignored -> calls.incrementAndGet();
            for (int missing = 0; missing < 3; missing++) {
                Function<Object, Integer> success = missing == 0 ? null : handler;
                Function<Object, Integer> failed = missing == 1 ? null : handler;
                Function<Object, Integer> cancelled = missing == 2 ? null : handler;
                String input = result.termination().kind() + " missing=" + missing;
                assertThrows(NullPointerException.class, () -> result.fold(success, failed, cancelled), input);
                assertThrows(
                        NullPointerException.class, () -> result.termination().fold(success, failed, cancelled), input);
                assertEquals(0, calls.get(), input);
            }
        }
    }
}

package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Compares the event that settled the delegate with the logical outcome pinned by its task. */
class TaskAttributionPropertyTest {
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

    private static final class Outcome {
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

    @ParameterizedTest
    @EnumSource(Event.class)
    void onlyACommittedDecisionAtSettlementCanReclassifyTheOuterFailure(Event event) throws Exception {
        for (String timing : List.of("before", "after", "expiredOnly", "ownCascade")) {
            ManualClock clock = new ManualClock();
            CancellationToken token = new CancellationToken(null, 1, clock.ticker());
            SettableFuture<Object> delegate = SettableFuture.create();
            Task<Object> task = Task.of("element", token, delegate);
            Outcome outcome = new Outcome(event);
            if (timing.equals("ownCascade")) {
                assertFalse(ScopeJoin.bind(token, List.of(task), Futures.immediateVoidFuture(), clock.scheduler())
                        .isDone());
            }
            if (timing.equals("before")) token.timeoutCancel();
            if (timing.equals("expiredOnly")) clock.advanceWithoutFiring(Duration.ofNanos(1));
            assertFalse(task.terminationFuture().isDone(), timing);
            outcome.settle(delegate);
            assertTrue(task.terminationFuture().isDone(), timing);
            if (timing.equals("ownCascade")) {
                assertEquals(
                        outcome.failure == null && event != Event.CANCEL ? State.COMPLETED : State.FAIL_FAST,
                        token.state(),
                        timing);
            }
            token.timeoutCancel();
            token.cancel();
            boolean cancellationShape =
                    event == Event.CANCEL || event == Event.INTERRUPTION || event == Event.CANCELLATION;
            CancellationReason.Kind expected = timing.equals("before") && cancellationShape
                    ? CancellationReason.Kind.DEADLINE_EXCEEDED
                    : event == Event.CANCEL ? CancellationReason.Kind.CANCELLED_BY_CALLER : null;
            outcome.check(task, expected, timing);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Event.class,
            names = {"VALUE", "NULL", "THROWABLE_VALUE", "TIMEOUT", "WRAPPED", "ERROR"})
    void onlyAnAbortOfThisExecutionChangesAnOrdinaryValueOrException(Event event) throws Exception {
        for (String registration : List.of("live", "withdrawn", "sibling")) {
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                    BatchOptions.timeout("task", Duration.ofSeconds(30)).spec(), 2));
            CancellationToken token = unit.cancellationToken();
            TaskExecutionContext owner = new TaskExecutionContext(unit, 0, 0);
            TaskExecutionContext sibling = new TaskExecutionContext(unit, 1, 0);
            AtomicInteger calls = new AtomicInteger();
            Outcome outcome = new Outcome(event);
            // The unbound token delivers hooks without a future cancellation masking the raw result.
            ExecutionPhaseHintFuture<Object> command = TaskSubmissions.prepare(owner, () -> {
                boolean other = registration.equals("sibling");
                TaskExecutionContext previous = TaskExecutionContext.install(other ? sibling : owner);
                try {
                    Checkpoints.Registration handle = Checkpoints.onCancellation(calls::incrementAndGet);
                    if (registration.equals("withdrawn")) handle.close();
                } finally {
                    TaskExecutionContext.restore(previous);
                }
                token.cancel();
                return outcome.run();
            });
            Task<Object> task = Task.of("task", token, command);
            try {
                command.run();
                assertFalse(command.isCancelled(), registration);
                assertEquals(registration.equals("withdrawn") ? 0 : 1, calls.get(), registration);
                assertEquals(registration.equals("live"), command.cancellationAbortRan(), registration);
                boolean cancelled = registration.equals("live") && event != Event.ERROR;
                outcome.check(task, cancelled ? CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE : null, registration);
            } finally {
                sibling.closeCancellationHooks();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void metadataReadsIgnoreTheCallersInterruptAndLeaveEachExecutionUntouched(boolean prepared) {
        for (String stage : List.of("pending", "success", "failure", "cancelled")) {
            ManualClock clock = new ManualClock();
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("task").spec(), 1)
                    .deadlineCeilingNanos(6)
                    .ticker(clock.ticker()));
            ExecutionRecord slot = ExecutionExitTracker.create(1).register(unit);
            SettableFuture<Object> plain = SettableFuture.create();
            Exception fault = new Exception();
            Object value = new Object();
            ExecutionPhaseHintFuture<Object> command =
                    TaskSubmissions.prepare(new TaskExecutionContext(unit, 0, 0, slot), () -> {
                        if (stage.equals("failure")) throw fault;
                        return value;
                    });
            Task<Object> task = Task.of("task", unit.cancellationToken(), prepared ? command : plain);
            boolean done = !stage.equals("pending");
            if (stage.equals("cancelled")) task.cancel(false);
            else if (done) {
                if (prepared) command.run();
                else if (stage.equals("failure")) plain.setException(fault);
                else plain.set(value);
            }
            clock.advanceWithoutFiring(Duration.ofNanos(2));
            ExecutionState expected = !prepared
                    ? null
                    : !done
                            ? ExecutionState.UNCLAIMED
                            : stage.equals("cancelled") ? ExecutionState.SKIPPED : ExecutionState.EXITED;
            TaskTermination<Object> initial = task.termination();
            assertEquals(done, initial != null, stage);
            try {
                for (boolean interrupted : List.of(false, true)) {
                    if (interrupted) Thread.currentThread().interrupt();
                    assertEquals("task", task.taskName(), stage);
                    assertEquals(6, task.deadlineNanos(), stage);
                    assertEquals(Duration.ofNanos(4), task.remaining(), stage);
                    assertEquals(expected, task.executionState(), stage);
                    assertSame(initial, task.termination(), stage);
                    assertSame(stage.equals("failure") ? fault : null, task.failure(), stage);
                    assertEquals(done, task.isDone(), stage);
                    assertEquals(interrupted, Thread.currentThread().isInterrupted(), stage);
                }
            } finally {
                Thread.interrupted();
                if (!command.isDone()) command.cancel(false);
                if (!plain.isDone()) plain.cancel(false);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancel"})
    void derivedChainsPreserveTheTaskBudgetAndFollowGuavaTransport(String source) throws Exception {
        for (int length = 1; length <= 4; length++) {
            ManualClock clock = new ManualClock();
            CancellationToken token = new CancellationToken(null, 10, clock.ticker());
            SettableFuture<Integer> input = SettableFuture.create();
            SettableFuture<Integer> reference = SettableFuture.create();
            Task<Integer> actual = Task.of("chain", token, input);
            FluentFuture<Integer> oracle = FluentFuture.from(reference);
            List<Integer> calls = new ArrayList<>();
            List<Integer> expected = new ArrayList<>();
            for (int i = 0; i < length; i++) {
                int step = i;
                if (i % 2 == 0) {
                    actual = actual.transform(
                            v -> {
                                calls.add(step);
                                return v + step + 1;
                            },
                            Runnable::run);
                    oracle = oracle.transform(
                            v -> {
                                expected.add(step);
                                return v + step + 1;
                            },
                            Runnable::run);
                } else {
                    actual = actual.catching(
                            Exception.class,
                            e -> {
                                calls.add(step);
                                return -step;
                            },
                            Runnable::run);
                    oracle = oracle.catching(
                            Exception.class,
                            e -> {
                                expected.add(step);
                                return -step;
                            },
                            Runnable::run);
                }
                clock.advanceWithoutFiring(Duration.ofNanos(1));
                assertEquals("chain", actual.taskName());
                assertEquals(10, actual.deadlineNanos());
                assertEquals(Duration.ofNanos(9 - i), actual.remaining());
                assertNull(actual.executionState());
            }
            Exception failure = new Exception();
            for (SettableFuture<Integer> future : List.of(input, reference)) {
                if (source.equals("success")) future.set(7);
                else if (source.equals("failure")) future.setException(failure);
                else future.cancel(false);
            }
            String scenario = "length=" + length;
            assertEquals(expected, calls, scenario);
            assertEquals(oracle.isCancelled(), actual.isCancelled(), scenario);
            assertNull(actual.executionState(), scenario);
            assertTrue(actual.terminationFuture().isDone(), scenario);
            if (source.equals("failure") && length == 1) assertSame(failure, actual.failure(), scenario);
            else if (!oracle.isCancelled()) assertEquals(Futures.getDone(oracle), Futures.getDone(actual), scenario);
            assertEquals(State.RUNNING, token.state(), scenario);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDerivedTimeoutHasNoAuthorityToDecideTheToken(boolean timeoutFirst) throws Exception {
        for (long delay : List.of(1L, 2L, 17L)) {
            ManualClock clock = new ManualClock();
            CancellationToken token = new CancellationToken(null, 100, clock.ticker());
            SettableFuture<Object> source = SettableFuture.create();
            Task<Object> task = Task.of("leaf", token, source).withTimeout(Duration.ofNanos(delay), clock.scheduler());
            Object value = new Object();
            clock.advance(Duration.ofNanos(delay - 1));
            assertFalse(task.isDone());
            if (!timeoutFirst) source.set(value);
            clock.advance(Duration.ofNanos(1));
            if (timeoutFirst) {
                assertInstanceOf(TimeoutException.class, task.failure());
                assertTrue(source.isCancelled());
            } else assertSame(value, Futures.getDone(task));
            assertEquals(State.RUNNING, token.state());
            assertEquals(0, clock.pendingHandles());
        }
    }
}

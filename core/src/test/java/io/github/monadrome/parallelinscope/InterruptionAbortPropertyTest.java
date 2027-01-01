package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.Futures;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/interruption-contract.md}. */
class InterruptionAbortPropertyTest {
    private static MultiTaskContext scope(ManualClock clock) {
        return MultiTaskContext.resolve(
                MultiTaskContext.resolution(BatchOptions.inheritTimeout("abort").spec(), 2)
                        .deadlineCeilingNanos(1)
                        .ticker(clock.ticker()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void registrationsEndIndividuallyAtCloseExitOrCommit(boolean cancelled) {
        for (List<String> order : Collections2.permutations(List.of("close", "exit", "commit", "register"))) {
            ManualClock clock = new ManualClock();
            MultiTaskContext unit = scope(clock);
            CancellationToken token = unit.cancellationToken();
            TaskExecutionContext first = new TaskExecutionContext(unit, 0, 0);
            TaskExecutionContext second = new TaskExecutionContext(unit, 1, 0);
            TaskExecutionContext previous = TaskExecutionContext.install(first);
            List<Integer> calls = new ArrayList<>();
            try {
                AutoCloseable repeated = () -> calls.add(0);
                Checkpoints.Registration removable = Checkpoints.onCancellation(repeated);
                Checkpoints.onCancellation(repeated);
                TaskExecutionContext.install(second);
                Checkpoints.onCancellation(() -> calls.add(1));
                List<Integer> expected = new ArrayList<>();
                boolean open = true;
                boolean active = true;
                boolean committed = false;
                boolean registered = false;
                for (String action : order) {
                    switch (action) {
                        case "close":
                            removable.close();
                            removable.close();
                            open = false;
                            break;
                        case "exit":
                            first.closeCancellationHooks();
                            active = false;
                            break;
                        case "commit":
                            committed = true;
                            if (cancelled) {
                                token.cancel();
                                if (active) expected.add(0);
                                if (active && open) expected.add(0);
                                expected.add(1);
                                if (registered) expected.add(2);
                            } else {
                                assertTrue(ScopeJoin.bind(
                                                token, List.of(), Futures.immediateVoidFuture(), clock.scheduler())
                                        .isDone());
                            }
                            break;
                        case "register":
                            Checkpoints.onCancellation(() -> calls.add(2));
                            registered = true;
                            if (cancelled && committed) expected.add(2);
                            break;
                        default:
                            throw new AssertionError(action);
                    }
                    String step = order + " after " + action;
                    Collections.sort(expected);
                    Collections.sort(calls);
                    assertEquals(expected, calls, step);
                    assertEquals(active ? 2 : 1, token.stateListenerCount(), step);
                }
                token.cancel();
                assertEquals(expected, calls, order.toString());
            } finally {
                first.closeCancellationHooks();
                second.closeCancellationHooks();
                TaskExecutionContext.restore(previous);
            }
            assertEquals(0, token.stateListenerCount(), order.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"outside", "cancelled", "expired"})
    void lateRegistrationRunsSynchronouslyAndFailureDoesNotEscape(String state) {
        for (boolean throwing : List.of(true, false)) {
            ManualClock clock = new ManualClock();
            MultiTaskContext unit = scope(clock);
            TaskExecutionContext task = new TaskExecutionContext(unit, 0, 0);
            boolean outside = state.equals("outside");
            TaskExecutionContext previous =
                    outside ? TaskExecutionContext.current() : TaskExecutionContext.install(task);
            try {
                if (state.equals("cancelled")) unit.cancellationToken().cancel();
                if (state.equals("expired")) clock.advanceWithoutFiring(Duration.ofNanos(1));
                List<Thread> calls = new ArrayList<>();
                Checkpoints.Registration registration = Checkpoints.onCancellation(() -> {
                    calls.add(Thread.currentThread());
                    if (throwing) throw new AssertionError("abort");
                });
                List<Thread> expected = outside ? List.of() : List.of(Thread.currentThread());
                assertEquals(expected, calls);
                registration.close();
                registration.close();
                assertEquals(expected, calls);
                assertEquals(
                        outside ? State.RUNNING : state.equals("expired") ? State.TIMEOUT : State.CANCELLED,
                        unit.cancellationToken().state());
            } finally {
                task.closeCancellationHooks();
                TaskExecutionContext.restore(previous);
            }
        }
    }

    @Test
    void throwingAbortsAreIsolatedAndLoggedOncePerActiveFailure() {
        Logger logger = Logger.getLogger(CancellationHooks.class.getName());
        Level original = logger.getLevel();
        List<LogRecord> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try {
            logger.setLevel(Level.ALL);
            for (List<Integer> order : Collections2.permutations(List.of(0, 1, 2))) {
                for (int closed = -1; closed < 3; closed++) {
                    records.clear();
                    MultiTaskContext unit = scope(new ManualClock());
                    TaskExecutionContext task = new TaskExecutionContext(unit, 0, 0);
                    TaskExecutionContext previous = TaskExecutionContext.install(task);
                    List<Integer> calls = new ArrayList<>();
                    try {
                        for (int id : order) {
                            Checkpoints.Registration handle = Checkpoints.onCancellation(() -> {
                                calls.add(id);
                                if (id == 0) throw new AbortFailure();
                                if (id == 1) throw new AbortError();
                            });
                            if (id == closed) handle.close();
                        }
                        unit.cancellationToken().failFastCancel();
                    } finally {
                        task.closeCancellationHooks();
                        TaskExecutionContext.restore(previous);
                    }
                    String input = order + " closed=" + closed;
                    List<Integer> expected = new ArrayList<>(List.of(0, 1, 2));
                    expected.remove(Integer.valueOf(closed));
                    Collections.sort(calls);
                    assertEquals(expected, calls, input);
                    assertEquals(State.FAIL_FAST, unit.cancellationToken().state(), input);
                    assertEquals(expected.stream().filter(i -> i != 2).count(), records.size(), input);
                    for (LogRecord record : records) {
                        assertEquals(Level.FINE, record.getLevel(), input);
                        org.junit.jupiter.api.Assertions.assertNull(record.getThrown(), input);
                    }
                    for (int id : List.of(0, 1)) {
                        Class<?> kind = id == 0 ? AbortFailure.class : AbortError.class;
                        long logged = records.stream()
                                .filter(r -> r.getMessage().endsWith(" with " + kind.getName()))
                                .count();
                        assertEquals(id == closed ? 0 : 1, logged, input + " failure=" + kind.getSimpleName());
                    }
                }
            }
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(original);
        }
    }

    private static final class AbortFailure extends Exception {}

    private static final class AbortError extends Error {}
}

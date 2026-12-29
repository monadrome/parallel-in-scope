package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.collect.Collections2;
import com.google.common.util.concurrent.Futures;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Uses caller-thread execution to vary capture, replay, exit and listener context independently. */
class CapturedExecutionPropertyTest {
    private static final TransmittableThreadLocal<List<Integer>> COPIES =
            new TransmittableThreadLocal<List<Integer>>() {
                @Override
                public List<Integer> copy(List<Integer> source) {
                    return new ArrayList<>(source);
                }
            };

    @Test
    void replayUsesTheIndividualPreparationSnapshotInAnyExecutionOrder() throws Exception {
        TransmittableThreadLocal<List<Integer>> local = COPIES;
        try {
            for (List<Integer> order : Collections2.permutations(List.of(0, 1, 2))) {
                List<List<Integer>> originals = new ArrayList<>();
                List<ExecutionPhaseHintFuture<Integer>> prepared = new ArrayList<>();
                List<List<Integer>> seen = new ArrayList<>();
                List<List<Integer>> listeners = new ArrayList<>();
                Exception failure = new Exception();
                for (int index = 0; index < 3; index++) {
                    int id = index;
                    List<Integer> original = new ArrayList<>(List.of(id));
                    originals.add(original);
                    if (id == 0) local.remove();
                    else local.set(original);
                    ExecutionPhaseHintFuture<Integer> command =
                            TaskSubmissions.prepare(PreparedStates.singleTaskContext("copy"), () -> {
                                List<Integer> captured = local.get();
                                seen.add(captured == null ? List.of() : List.copyOf(captured));
                                if (captured != null) captured.add(42);
                                local.set(new ArrayList<>());
                                if (id == 2) throw failure;
                                return id;
                            });
                    command.addListener(() -> listeners.add(local.get()), Runnable::run);
                    prepared.add(command);
                    original.add(-1);
                }

                List<Integer> worker = new ArrayList<>(List.of(99));
                local.set(worker);
                for (int id : order) {
                    String input = order + " id=" + id;
                    ExecutionPhaseHintFuture<Integer> command = prepared.get(id);
                    command.run();
                    if (id == 2)
                        assertSame(
                                failure,
                                assertThrows(ExecutionException.class, () -> Futures.getDone(command), input)
                                        .getCause(),
                                input);
                    else assertEquals(id, Futures.getDone(command), input);
                    assertEquals(id == 0 ? List.of() : List.of(id), seen.get(order.indexOf(id)), input);
                    assertSame(worker, listeners.get(order.indexOf(id)), input);
                    assertSame(worker, local.get(), input);
                    assertEquals(List.of(99), worker, input);
                    assertEquals(List.of(id, -1), originals.get(id), input);
                }
            }
        } finally {
            local.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"return", "throw", "entryCancellation"})
    void evenAnUnsuccessfulFirstCallConsumesItsCapture(String outcome) throws Exception {
        AtomicInteger replays = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        TransmittableThreadLocal<String> local = new TransmittableThreadLocal<String>() {
            @Override
            protected void beforeExecute() {
                replays.incrementAndGet();
            }
        };
        TaskExecutionContext context = PreparedStates.singleTaskContext("once");
        Exception failure = new Exception();
        try {
            local.set("captured");
            Callable<String> command = TaskSubmissions.wrapScoped(context, () -> {
                calls.incrementAndGet();
                if (outcome.equals("throw")) throw failure;
                return local.get();
            });
            local.set("worker");
            if (outcome.equals("entryCancellation")) {
                context.multiTaskContext().cancellationToken().cancel();
                assertThrows(CheckpointCancellation.class, command::call);
            } else if (outcome.equals("throw")) assertSame(failure, assertThrows(Exception.class, command::call));
            else assertEquals("captured", command.call());
            assertEquals("worker", local.get());
            for (String worker : List.of("next", "again")) {
                local.set(worker);
                assertThrows(IllegalStateException.class, command::call);
                assertEquals(1, replays.get());
                assertEquals(outcome.equals("entryCancellation") ? 0 : 1, calls.get());
                assertEquals(worker, local.get());
            }
        } finally {
            local.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"acknowledgement", "lean", "wrapped", "business", "interrupt"})
    void suppressedFailuresOverrideAbortAndInterruptProvenance(String shape) {
        Logger logger = Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        Level previous = logger.getLevel();
        boolean inherited = logger.getUseParentHandlers();
        List<LogRecord> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord event) {
                records.add(event);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(capture);
        try {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            for (boolean abort : List.of(true, false)) {
                for (boolean suppressed : List.of(true, false)) {
                    for (String delivery : List.of("none", "cleared", "retained")) {
                        String input = "abort=" + abort + " suppressed=" + suppressed + " delivery=" + delivery;
                        records.clear();
                        TaskExecutionContext task = PreparedStates.singleTaskContext("late");
                        AtomicInteger aborted = new AtomicInteger();
                        AtomicReference<ExecutionPhaseHintFuture<Object>> self = new AtomicReference<>();
                        AtomicReference<Exception> thrown = new AtomicReference<>();
                        ExecutionPhaseHintFuture<Object> command = TaskSubmissions.prepare(task, () -> {
                            if (abort) Checkpoints.onCancellation(aborted::incrementAndGet);
                            task.multiTaskContext().cancellationToken().cancel();
                            verifyNotNull(self.get()).cancel(!delivery.equals("none"));
                            if (delivery.equals("cleared")) Thread.interrupted();
                            Exception failure;
                            if (shape.equals("acknowledgement"))
                                failure = assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint);
                            else if (shape.equals("lean")) failure = new LeanCancellationException("user");
                            else if (shape.equals("wrapped"))
                                failure = new Exception(
                                        assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint));
                            else if (shape.equals("interrupt")) failure = new InterruptedException();
                            else failure = new Exception();
                            if (suppressed) failure.addSuppressed(new Exception("close"));
                            thrown.set(failure);
                            throw failure;
                        });
                        self.set(command);
                        Task<Object> view =
                                Task.of("late", task.multiTaskContext().cancellationToken(), command);
                        command.run();
                        boolean acknowledged = !suppressed
                                && (abort
                                        || shape.equals("acknowledgement")
                                        || (shape.equals("interrupt") && delivery.equals("cleared")));
                        assertTrue(command.isCancelled(), input);
                        assertEquals(
                                TaskTermination.Kind.CANCELLED,
                                ImmediateResult.fromTask(view).termination().kind(),
                                input);
                        assertEquals(abort ? 1 : 0, aborted.get(), input);
                        assertEquals(1, records.size(), input);
                        assertSame(thrown.get(), records.get(0).getThrown(), input);
                        assertEquals(
                                acknowledged ? Level.FINE : Level.WARNING,
                                records.get(0).getLevel(),
                                input);
                    }
                }
            }
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previous);
            logger.setUseParentHandlers(inherited);
        }
    }
}

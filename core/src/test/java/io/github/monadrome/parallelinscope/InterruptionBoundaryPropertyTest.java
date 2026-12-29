package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import io.github.monadrome.parallelinscope.TaskAttributionCases.Event;
import io.github.monadrome.parallelinscope.TaskAttributionCases.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/interruption-contract.md}. */
class InterruptionBoundaryPropertyTest {
    private static final ParId ID = ParId.of("worker");
    private static final Duration LIMIT = Duration.ofSeconds(20);

    @Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(BatchExitTerminal.class)
    void repeatedReadsPreserveTheFrozenDecisionAndTheCurrentInterruptFlag(BatchExitTerminal terminal) {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(ID, worker).build()) {
            Par par = runtime.par(ID);
            for (TaskTermination.Kind outcome : TaskTermination.Kind.values()) {
                for (boolean interrupted : new boolean[] {false, true}) {
                    AtomicInteger entries = new AtomicInteger();
                    SettableFuture<Void> stop = SettableFuture.create();
                    Exception failure = new Exception();
                    if (outcome == TaskTermination.Kind.CANCELLED) {
                        stop.set(null);
                    }
                    MappedBatch<Integer> mapped = par.batch("reads", LIMIT)
                            .cancelOn(stop)
                            .map(Collections.singleton(1), i -> {
                                entries.incrementAndGet();
                                if (outcome == TaskTermination.Kind.FAILED) {
                                    PreparedStates.throwUnchecked(failure);
                                }
                                return 7;
                            });
                    String input = "outcome=" + outcome + ", interrupted on entry=" + interrupted;
                    try {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        ScopeTermination scope;
                        Supplier<Integer> read;
                        if (terminal == BatchExitTerminal.RACE) {
                            BatchRaceResult<Integer> result = mapped.raceK(1);
                            scope = result.termination();
                            read = () -> result.winnerValuesOrThrow().get(0);
                        } else if (terminal == BatchExitTerminal.COMBINE) {
                            BatchCombinedResult<Integer, Integer> result = mapped.combine(par, values -> {
                                        entries.incrementAndGet();
                                        return 7;
                                    })
                                    .runAll();
                            scope = result.termination();
                            read = result::terminalValueOrThrow;
                        } else {
                            TaskBatchResult<Integer> result = mapped.runAll();
                            scope = result.termination();
                            read = () -> {
                                assertEquals(Map.of(outcome, 1), result.terminationKindCounts(), input);
                                return result.valuesOrThrow().get(0);
                            };
                        }
                        assertEquals(interrupted, Thread.currentThread().isInterrupted(), input);
                        for (boolean flag : new boolean[] {true, false, true}) {
                            if (flag) {
                                Thread.currentThread().interrupt();
                            } else {
                                Thread.interrupted();
                            }
                            if (outcome == TaskTermination.Kind.SUCCESS) {
                                assertTrue(scope.successful(), input);
                                assertEquals(7, read.get(), input);
                            } else if (outcome == TaskTermination.Kind.FAILED) {
                                assertSame(failure, scope.failure(), input);
                                assertSame(
                                        failure,
                                        assertThrows(CompletionException.class, read::get, input)
                                                .getCause(),
                                        input);
                            } else {
                                TerminationAssertions.assertScopeCancelled(scope, CANCELLED_BY_CALLER);
                                assertThrows(CancellationException.class, read::get, input);
                            }
                            assertEquals(flag, Thread.currentThread().isInterrupted(), input);
                        }
                        int expected = outcome == TaskTermination.Kind.CANCELLED ? 0 : 1;
                        if (terminal == BatchExitTerminal.COMBINE && outcome == TaskTermination.Kind.SUCCESS) {
                            expected++;
                        }
                        assertEquals(expected, entries.get(), input);
                    } finally {
                        Thread.interrupted();
                    }
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingAQueuedBatchPreservesTheCallerFlagAndExecutor(boolean interrupted) throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            for (int width : new int[] {1, 3}) {
                fixture.queue.reset();
                AtomicInteger calls = new AtomicInteger();
                TaskBatch<Integer> batch = fixture.par.submitBatch(
                        BatchQueueFixture.INPUT,
                        i -> calls.incrementAndGet(),
                        BatchQueueFixture.OPTIONS.parallelism(width).closeGrace(Duration.ZERO));
                assertEquals(width, fixture.queue.accepted.size());
                try {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    batch.close();
                    assertEquals(interrupted, Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
                assertTrue(batch.awaitExecutionExit(Duration.ZERO));
                assertTrue(batch.results().stream().allMatch(TaskFuture::isCancelled));
                fixture.queue.accepted.forEach(Runnable::run);
                assertEquals(0, calls.get());
                assertFalse(fixture.queue.isShutdown());
                fixture.queue.execute(calls::incrementAndGet);
                fixture.queue.accepted.get(width).run();
                assertEquals(1, calls.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nestedRunsRestoreEachBorrowersEntryFlag(boolean entry) throws Exception {
        for (boolean outerSets : List.of(false, true)) {
            for (String effect : List.of("set", "clear", "failure", "selfCancel")) {
                String input = "outerSets=" + outerSets + " inner=" + effect;
                List<Boolean> seen = new ArrayList<>();
                AtomicReference<ExecutionPhaseHintFuture<Object>> self = new AtomicReference<>();
                Exception failure = new Exception();
                PreparedTaskFixture inner = new PreparedTaskFixture(() -> {
                    seen.add(Thread.currentThread().isInterrupted());
                    if (effect.equals("set")) Thread.currentThread().interrupt();
                    if (effect.equals("clear")) Thread.interrupted();
                    if (effect.equals("selfCancel")) verifyNotNull(self.get()).cancel(true);
                    if (effect.equals("failure")) throw failure;
                    return null;
                });
                self.set(inner.command);
                PreparedTaskFixture outer = new PreparedTaskFixture(() -> {
                    seen.add(Thread.currentThread().isInterrupted());
                    if (outerSets) Thread.currentThread().interrupt();
                    inner.command.run();
                    seen.add(Thread.currentThread().isInterrupted());
                    return null;
                });
                PreparedTaskFixture next =
                        new PreparedTaskFixture(() -> Thread.currentThread().isInterrupted());
                try {
                    if (entry) Thread.currentThread().interrupt();
                    outer.command.run();
                    assertEquals(entry, Thread.currentThread().isInterrupted(), input);
                    next.command.run();
                    assertEquals(entry, Thread.currentThread().isInterrupted(), input);
                    assertEquals(List.of(false, false, outerSets), seen, input);
                    assertTrue(verifyNotNull(outer.task.termination()).successful(), input);
                    assertEquals(false, Futures.getDone(next.task), input);
                    assertEquals(effect.equals("selfCancel"), inner.task.isCancelled(), input);
                    assertSame(effect.equals("failure") ? failure : null, inner.task.failure(), input);
                } finally {
                    Thread.interrupted();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRejectedFlagRestoreStillLeavesAReadableTerminalResult(boolean fail) throws Exception {
        for (boolean refuse : List.of(false, true)) {
            Object value = new Object();
            Exception body = new Exception("body");
            PreparedTaskFixture prepared = new PreparedTaskFixture(() -> {
                if (fail) throw body;
                return value;
            });
            SecurityException denied = new SecurityException("restore");
            AtomicReference<Throwable> observed = new AtomicReference<>();
            AtomicBoolean restored = new AtomicBoolean();
            Thread worker =
                    new Thread(() -> {
                        try {
                            Thread.currentThread().interrupt();
                            prepared.command.run();
                        } catch (Throwable failure) {
                            observed.set(failure);
                        } finally {
                            restored.set(Thread.currentThread().isInterrupted());
                        }
                    }) {
                        private boolean initialized;

                        @Override
                        public void interrupt() {
                            if (initialized && refuse) throw denied;
                            initialized = true;
                            super.interrupt();
                        }
                    };
            worker.setDaemon(true);
            worker.start();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertSame(refuse ? denied : null, observed.get(), "refuse=" + refuse);
            assertEquals(!refuse, restored.get(), "refuse=" + refuse);
            assertEquals(ExecutionPhase.TERMINAL, prepared.command.phase());
            assertEquals(ExecutionState.EXITED, prepared.record.state());
            assertTrue(prepared.command.callableReleased());
            if (fail)
                assertSame(
                        body,
                        assertThrows(ExecutionException.class, () -> Futures.getDone(prepared.task))
                                .getCause());
            else assertSame(value, Futures.getDone(prepared.task));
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
    @ValueSource(booleans = {true, false})
    void theFirstAncestorDecisionReachesTheLeafBeforeNotifications(boolean parentFirst) {
        for (State farther : List.of(State.CANCELLED, State.TIMEOUT, State.FAIL_FAST)) {
            for (State nearer : List.of(State.TIMEOUT, State.CANCELLED)) {
                ManualClock clock = new ManualClock();
                CancellationToken root = new CancellationToken(null, 2, clock.ticker());
                CancellationToken parent = new CancellationToken(root, 1);
                MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                                BatchOptions.inheritTimeout("leaf").spec(), 1)
                        .cancellationParent(parent)
                        .deadlineCeilingNanos(1));
                CancellationToken leaf = unit.cancellationToken();
                List<State> seen = new ArrayList<>();
                parent.addStateListener(state -> {
                    seen.add(leaf.state());
                    TaskExecutionContext previous = TaskExecutionContext.install(new TaskExecutionContext(unit, 0, 0));
                    try {
                        Checkpoints.checkpoint();
                    } catch (CheckpointCancellation expected) {
                        seen.add(leaf.originState());
                    } finally {
                        TaskExecutionContext.restore(previous);
                    }
                });
                Runnable decideParent = nearer == State.TIMEOUT ? parent::timeoutCancel : parent::cancel;
                List<State> atRoot = new ArrayList<>();
                root.addStateListener(state -> {
                    atRoot.add(parent.state());
                    atRoot.add(leaf.state());
                    decideParent.run();
                });
                clock.advanceWithoutFiring(Duration.ofNanos(2));
                if (parentFirst) decideParent.run();
                if (farther == State.TIMEOUT) root.timeoutCancel();
                else if (farther == State.FAIL_FAST) root.failFastCancel();
                else root.cancel();
                State expectedParent = parentFirst ? nearer : State.PROPAGATED_CANCELLED;
                State origin = parentFirst ? nearer : farther;
                String input = "root=" + farther + ", parent=" + nearer + ", parentFirst=" + parentFirst;
                assertEquals(farther, root.state(), input);
                assertEquals(expectedParent, parent.state(), input);
                assertEquals(List.of(expectedParent, State.PROPAGATED_CANCELLED), atRoot, input);
                assertEquals(List.of(State.PROPAGATED_CANCELLED, origin), seen, input);
                assertEquals(State.PROPAGATED_CANCELLED, leaf.state(), input);
                assertEquals(origin, leaf.originState(), input);
                assertEquals(origin, new CancellationToken(leaf).originState(), input);
            }
        }
    }
}

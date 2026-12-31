package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/task-termination-and-scope.md}. */
class TaskTerminationExitPropertyTest {
    private enum Action {
        CLAIM,
        SKIP,
        CONDITIONAL_SKIP,
        EXIT
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 5, 9})
    void recordSignalsAndSummaryMatchEveryPrefix(int count) {
        for (int seed = 0; seed < 24; seed++) {
            Random random = new Random(seed);
            ExecutionExitTracker tracker = ExecutionExitTracker.create(count);
            List<ExecutionRecord> slots = new ArrayList<>();
            List<String> names = new ArrayList<>();
            Set<Integer> pending = new HashSet<>();
            Set<Integer> claimed = new HashSet<>();
            Set<Integer> exited = new HashSet<>();
            for (int i = 0; i < count; i++) {
                String name = "unit-" + i % 2;
                names.add(name);
                slots.add(tracker.register(PreparedStates.singleTaskScope(name)));
                pending.add(i);
            }
            Map<String, Integer> initial = tracker.unexitedExecutionSummary();
            Map<String, Integer> original = new HashMap<>(initial);
            for (int step = 0; step <= count * 7; step++) {
                Map<String, Integer> expected = new HashMap<>();
                String input = "seed=" + seed + " step=" + step;
                for (int i = 0; i < count; i++) {
                    boolean live = pending.contains(i) || claimed.contains(i);
                    if (live) expected.merge(names.get(i), 1, Integer::sum);
                    ExecutionState state = pending.contains(i)
                            ? ExecutionState.UNCLAIMED
                            : claimed.contains(i)
                                    ? ExecutionState.CLAIMED
                                    : exited.contains(i) ? ExecutionState.EXITED : ExecutionState.SKIPPED;
                    ExecutionRecord record = slots.get(i);
                    assertEquals(state, record.state(), input + " slot=" + i);
                    assertEquals(!live, record.terminal().isDone(), input + " slot=" + i);
                    assertEquals(live, record.isOutstanding(), input + " slot=" + i);
                }
                assertEquals(expected, tracker.unexitedExecutionSummary(), input);
                assertEquals(original, initial, input);
                assertEquals(expected.isEmpty(), tracker.executionExit().isDone(), input);
                if (step == count * 7) break;

                // Finish each remaining slot deterministically after the generated prefix.
                boolean drain = step >= count * 6;
                int index = drain ? step - count * 6 : random.nextInt(count);
                ExecutionRecord record = slots.get(index);
                Action action = drain
                        ? (claimed.contains(index) ? Action.EXIT : Action.SKIP)
                        : Action.values()[random.nextInt(Action.values().length)];
                switch (action) {
                    case CLAIM:
                        boolean won = pending.remove(index);
                        assertEquals(won, record.claim(), input);
                        if (won) claimed.add(index);
                        break;
                    case SKIP:
                        pending.remove(index);
                        record.skipped();
                        break;
                    case CONDITIONAL_SKIP:
                        assertEquals(pending.remove(index), record.skipIfPending(), input);
                        break;
                    case EXIT:
                        if (claimed.remove(index)) exited.add(index);
                        if (exited.contains(index)) record.exited();
                        break;
                    default:
                        throw new AssertionError(action);
                }
            }
            assertTrue(tracker.isDone());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aThrowingListenerCannotLeakOrDoubleReleaseASlot(int failing) {
        for (Action finish : List.of(Action.SKIP, Action.CONDITIONAL_SKIP, Action.EXIT)) {
            ExecutionExitTracker tracker = ExecutionExitTracker.create(3);
            List<ExecutionRecord> slots = new ArrayList<>();
            for (int i = 0; i < 3; i++) slots.add(tracker.register(PreparedStates.singleTaskScope("slot")));
            AssertionError sentinel = new AssertionError("listener");
            slots.get(failing)
                    .terminal()
                    .addListener(
                            () -> {
                                throw sentinel;
                            },
                            Runnable::run);
            List<Boolean> completions = new ArrayList<>();
            tracker.executionExit()
                    .addListener(
                            () -> completions.add(
                                    slots.stream().allMatch(r -> r.terminal().isDone())),
                            Runnable::run);
            for (int i = 0; i < 3; i++) {
                ExecutionRecord slot = slots.get(i);
                if (finish == Action.EXIT) assertTrue(slot.claim());
                Runnable retire = finish == Action.EXIT
                        ? slot::exited
                        : finish == Action.SKIP ? slot::skipped : slot::skipIfPending;
                String input = finish + " index=" + i;
                if (i == failing) assertSame(sentinel, assertThrows(AssertionError.class, retire::run, input), input);
                else retire.run();
                retire.run();
                assertTrue(slot.terminal().isDone(), input);
                assertEquals(i == 2, tracker.isDone(), input);
                assertEquals(i == 2 ? List.of(true) : List.of(), completions, input);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "released", "pending"})
    void validationPrecedesSelfWaitAndInterruptionPrecedesCompletion(String lifecycle) throws Exception {
        MultiTaskContext owner = PreparedStates.singleTaskScope("same");
        ExecutionExitTracker tracker = ExecutionExitTracker.create(lifecycle.equals("empty") ? 0 : 1);
        ExecutionRecord slot = lifecycle.equals("empty") ? null : tracker.register(owner);
        boolean done = !lifecycle.equals("pending");
        if (slot != null && done) slot.skipped();
        for (int depth : List.of(-1, 0, 1, 3)) {
            MultiTaskContext current = depth < 0 ? PreparedStates.singleTaskScope("same") : owner;
            for (int d = 0; d < depth; d++) {
                current = MultiTaskContext.resolve(MultiTaskContext.resolution(
                                BatchOptions.inheritTimeout("child").spec(), 1)
                        .structuralParent(current));
            }
            boolean self = depth >= 0 && slot != null;
            TaskExecutionContext previous = TaskExecutionContext.install(new TaskExecutionContext(current, 0, 0));
            try {
                for (boolean interrupted : List.of(true, false)) {
                    for (Duration timeout : Arrays.asList(null, Duration.ofNanos(-1), Duration.ZERO)) {
                        String input = "depth=" + depth + " interrupted=" + interrupted + " timeout=" + timeout;
                        if (interrupted) Thread.currentThread().interrupt();
                        Executable await = () -> tracker.awaitExecutionExit(timeout);
                        if (timeout == null) assertThrows(NullPointerException.class, await, input);
                        else if (timeout.isNegative()) assertThrows(IllegalArgumentException.class, await, input);
                        else if (self) assertThrows(IllegalStateException.class, await, input);
                        else if (interrupted) assertThrows(InterruptedException.class, await, input);
                        else assertEquals(done, tracker.awaitExecutionExit(timeout), input);
                        assertEquals(
                                interrupted && (self || !Duration.ZERO.equals(timeout)), Thread.interrupted(), input);
                        assertEquals(done, tracker.isDone(), input);
                        assertEquals(State.RUNNING, owner.cancellationToken().state(), input);
                    }
                    for (long grace : List.of(0L, 100L)) {
                        if (grace != 0 && !interrupted && !done && !self) continue;
                        AtomicInteger requests = new AtomicInteger();
                        var bindings = new BindingLifetime();
                        Runnable close = () -> ExecutionExitTracker.cancelAndAwaitExecutionExit(
                                requests::incrementAndGet, tracker, grace, bindings);
                        String input = "depth=" + depth + " interrupted=" + interrupted + " grace=" + grace;
                        if (interrupted) Thread.currentThread().interrupt();
                        if (self) assertThrows(IllegalStateException.class, close::run, input);
                        else close.run();
                        assertEquals(self ? 0 : 1, requests.get(), input);
                        assertEquals(!self, bindings.closed(), input);
                        assertEquals(interrupted, Thread.interrupted(), input);
                        assertEquals(done, tracker.isDone(), input);
                    }
                }
            } finally {
                Thread.interrupted();
                TaskExecutionContext.restore(previous);
            }
        }
        if (slot != null) slot.skipped();
        assertTrue(tracker.isDone());
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancellation"})
    void barriersDistinguishASettledInputFromAnImpossibleWaitFailure(String outcome) throws Exception {
        for (boolean guaranteed : List.of(true, false)) {
            for (boolean immediate : List.of(true, false)) {
                SettableFuture<Object> source = SettableFuture.create();
                String label = guaranteed ? "exit" : null;
                String input = "guaranteed=" + guaranteed + " immediate=" + immediate;
                Runnable settle = () -> {
                    if (outcome.equals("success")) source.set(null);
                    else if (outcome.equals("failure")) source.setException(new Exception());
                    else source.cancel(false);
                };
                AtomicInteger reads = new AtomicInteger();
                ListenableFuture<Object> barrier = new SimpleForwardingListenableFuture<Object>(source) {
                    @Override
                    public @Nullable Object get(long timeout, TimeUnit unit)
                            throws ExecutionException, InterruptedException, TimeoutException {
                        reads.incrementAndGet();
                        settle.run();
                        return super.get(timeout, unit);
                    }
                };
                assertFalse(ExecutionExitTracker.awaitSettled(barrier, 0, System.nanoTime(), label), input);
                assertFalse(source.isDone(), input);
                if (immediate) settle.run();
                long budget = TimeUnit.SECONDS.toNanos(5);
                if (guaranteed && !immediate && !outcome.equals("success")) {
                    AssertionError error = assertThrows(
                            AssertionError.class,
                            () -> ExecutionExitTracker.awaitSettled(barrier, budget, System.nanoTime(), label),
                            input);
                    assertEquals(
                            outcome.equals("failure") ? ExecutionException.class : CancellationException.class,
                            verifyNotNull(error.getCause()).getClass(),
                            input);
                } else assertTrue(ExecutionExitTracker.awaitSettled(barrier, budget, System.nanoTime(), label), input);
                assertEquals(immediate ? 0 : 1, reads.get(), input);
                assertEquals(outcome.equals("cancellation"), source.isCancelled(), input);
                assertTrue(ExecutionExitTracker.awaitSettled(barrier, 0, System.nanoTime(), label), input);
            }
        }
    }

    private static final ImmutableList<Integer> INDICES = ImmutableList.of(0, 1, 2);

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void executionExitRequiresTheSlotAndSettlementAndPublication(boolean cancelWhileRunning) throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(PreparedStates.singleTaskScope("work"));
        assertTrue(slot.claim());
        CancellationToken token = CancellationToken.create();
        SettableFuture<Integer> task = SettableFuture.create();
        SettableFuture<Void> publication = SettableFuture.create();
        TaskObservation<Integer> observation = TaskObservation.of(
                () -> TaskExitObservation.snapshot(
                        "work",
                        null,
                        0,
                        1,
                        2,
                        3,
                        cancelWhileRunning
                                ? TaskTermination.cancelled(CancellationReason.cancelledByCaller("work"))
                                : TaskTermination.success(1),
                        cancelWhileRunning ? null : 1,
                        null),
                publication);
        TaskBatch<Integer> batch = TaskBatch.of(
                tracker,
                Futures.immediateVoidFuture(),
                Collections.singletonList(Task.of("work", token, task, observation)),
                token,
                Duration.ZERO);
        assertFalse(batch.awaitExecutionExit(Duration.ZERO));
        if (cancelWhileRunning) {
            assertTrue(task.cancel(true));
            assertFalse(batch.awaitExecutionExit(Duration.ZERO));
            slot.exited();
        } else {
            slot.exited();
            assertFalse(batch.awaitExecutionExit(Duration.ZERO));
            assertTrue(task.set(1));
        }
        assertFalse(batch.awaitExecutionExit(Duration.ZERO));
        assertFalse(batch.observationsFuture().isDone());
        publication.set(null);
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
        assertTrue(batch.observationsFuture().isDone());
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
    }

    private static List<List<Integer>> releaseOrders() {
        List<List<Integer>> orders = new ArrayList<>();
        for (int size = 1; size <= INDICES.size(); size++) {
            orders.addAll(Collections2.permutations(INDICES.subList(0, size)));
        }
        return orders;
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @MethodSource("releaseOrders")
    void aPublishedRejectionStillRequiresElementSettlement(List<Integer> order) throws Exception {
        int size = order.size();
        MultiTaskContext unit = PreparedStates.windowUnit("work", size, size);
        ExecutionExitTracker tracker = ExecutionExitTracker.create(size);
        List<ExecutionPhaseHintFuture<Integer>> tasks = new ArrayList<>();
        List<Task<Integer>> views = new ArrayList<>();
        for (int index = 0; index < size; index++) {
            TaskExecutionContext context = new TaskExecutionContext(unit, index, 1, tracker.register(unit));
            ExecutionPhaseHintFuture<Integer> task = TaskSubmissions.prepare(context, () -> 1);
            tasks.add(task);
            views.add(Task.of("work", unit.cancellationToken(), task));
        }
        TaskBatch<Integer> batch =
                TaskBatch.of(tracker, Futures.immediateVoidFuture(), views, unit.cancellationToken(), Duration.ZERO);

        // A handoff failure publishes the rejection while the driver is still claiming the suffix.
        RejectedExecutionException rejection = new RejectedExecutionException();
        for (ExecutionPhaseHintFuture<Integer> task : tasks) {
            assertTrue(task.claimSubmissionFailure(rejection));
        }
        assertTrue(tracker.isDone());
        List<TaskExitObservation<Integer>> snapshots = verifyNotNull(Futures.getDone(batch.observationsFuture()));
        assertEquals(size, snapshots.size());
        for (int step = 0; step < size; step++) {
            int index = order.get(step);
            assertFalse(tasks.get(index).isDone());
            TerminationAssertions.assertSubmissionFailure(snapshots.get(index).termination());
            assertSame(rejection, verifyNotNull(snapshots.get(index).failure()).getCause());
            assertEquals(size - step, batch.report().pending());
            assertFalse(batch.awaitExecutionExit(Duration.ZERO));
            tasks.get(index).settleSubmissionFailure();
        }
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
        assertEquals(0, batch.report().pending());
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @MethodSource("releaseOrders")
    void aPublishedCancellationStillRequiresTrackerRelease(List<Integer> order) throws Exception {
        int size = order.size();
        MultiTaskContext unit = PreparedStates.windowUnit("work", size, size);
        ExecutionExitTracker tracker = ExecutionExitTracker.create(size);
        List<ExecutionRecord> slots = new ArrayList<>();
        List<SettableFuture<Integer>> tasks = new ArrayList<>();
        List<Task<Integer>> views = new ArrayList<>();
        for (int index = 0; index < size; index++) {
            ExecutionRecord slot = tracker.register(unit);
            slots.add(slot);
            TaskExecutionContext context = new TaskExecutionContext(unit, index, 1, slot);
            SettableFuture<Integer> task = SettableFuture.create();
            tasks.add(task);
            views.add(Task.of("work", unit.cancellationToken(), task, TaskObservation.forTask(context, task)));
        }
        TaskBatch<Integer> batch =
                TaskBatch.of(tracker, Futures.immediateVoidFuture(), views, unit.cancellationToken(), Duration.ZERO);
        for (ExecutionRecord slot : slots) {
            assertTrue(slot.claim());
        }
        for (SettableFuture<Integer> task : tasks) {
            assertTrue(task.cancel(true));
        }
        // The final slot publishes its terminal signal synchronously before releasing the shared tracker.
        FutureTask<Boolean> duringPublication = new FutureTask<>(() -> {
            for (Task<Integer> view : views) {
                assertTrue(view.isDone());
            }
            assertTrue(batch.observationsFuture().isDone());
            assertFalse(tracker.isDone());
            return batch.awaitExecutionExit(Duration.ZERO);
        });
        batch.observationsFuture().addListener(duringPublication, Runnable::run);
        for (int index : order) {
            assertFalse(duringPublication.isDone());
            assertFalse(batch.awaitExecutionExit(Duration.ZERO));
            slots.get(index).exited();
        }

        assertFalse(duringPublication.get(1, TimeUnit.SECONDS));
        assertTrue(tracker.isDone());
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
        assertTrue(batch.awaitExecutionExit(Duration.ZERO));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abandoningAWindowReleasesTheCaptureSeparatelyFromTransportSettlement(boolean interrupt) throws Exception {
        for (int lateRuns = 0; lateRuns <= 2; lateRuns++) {
            AtomicInteger calls = new AtomicInteger();
            PreparedTaskFixture prepared = new PreparedTaskFixture(calls::incrementAndGet);
            prepared.command.skipExecution();
            String input = "runsBeforeCancellation=" + lateRuns;
            assertTrue(prepared.command.callableReleased(), input);
            assertEquals(ExecutionState.SKIPPED, prepared.record.state());
            assertFalse(prepared.task.isDone());
            assertFalse(prepared.task.completionFuture().isDone());
            for (int attempt = 0; attempt < lateRuns; attempt++) {
                prepared.command.run();
                assertEquals(0, calls.get(), input);
                assertFalse(prepared.task.isDone(), input);
                assertFalse(prepared.task.completionFuture().isDone(), input);
            }
            assertTrue(prepared.task.cancel(interrupt), input);
            prepared.command.run();
            assertEquals(0, calls.get(), input);
            assertEquals(interrupt, prepared.command.wasInterrupted(), input);
            assertEquals(ExecutionState.SKIPPED, prepared.record.state(), input);
            assertEquals(
                    TaskTermination.Kind.CANCELLED,
                    verifyNotNull(Futures.getDone(prepared.task.completionFuture()))
                            .termination()
                            .kind());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "cancel", "interrupt"})
    void observationWaitsForExitAndAllReadOnlyViewsShareTheSnapshot(String event) throws Exception {
        boolean cancel = event.equals("cancel") || event.equals("interrupt");
        for (boolean failAfterCancel : List.of(false, true)) {
            if (!cancel && failAfterCancel) continue;
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean released = new AtomicBoolean();
            Exception failure = new Exception("body");
            Object value = new Object();
            PreparedTaskFixture prepared = new PreparedTaskFixture(() -> {
                entered.countDown();
                released.set(Uninterruptibles.awaitUninterruptibly(release, 5, TimeUnit.SECONDS));
                if (event.equals("failure") || failAfterCancel) throw failure;
                return value;
            });
            Task<Object> second = Task.of("task", prepared.scope.cancellationToken(), prepared.command);
            ListenableFuture<TaskExitObservation<Object>> firstView = prepared.task.completionFuture();
            ListenableFuture<TaskExitObservation<Object>> secondView = second.completionFuture();
            assertFalse(firstView.cancel(true));
            assertFalse(secondView.cancel(false));
            assertFalse(prepared.command.isDone());
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                Future<?> returned = worker.submit(prepared.command);
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    if (cancel) assertTrue(prepared.task.cancel(event.equals("interrupt")));
                    assertFalse(firstView.cancel(false));
                    assertFalse(secondView.cancel(true));
                    assertEquals(cancel, second.isCancelled());
                    assertEquals(cancel, second.terminationFuture().isDone());
                    assertEquals(
                            cancel ? ExecutionPhase.CANCEL_REQUESTED_RUNNING : ExecutionPhase.RUNNING,
                            prepared.command.phase());
                    assertEquals(ExecutionState.CLAIMED, prepared.record.state());
                    assertFalse(prepared.command.callableReleased());
                    assertFalse(firstView.isDone());
                    assertFalse(secondView.isDone());
                } finally {
                    release.countDown();
                }
                returned.get(5, TimeUnit.SECONDS);
                assertTrue(released.get());
                assertTrue(prepared.command.callableReleased());
                assertEquals(ExecutionState.EXITED, prepared.record.state());
                assertEquals(ExecutionPhase.TERMINAL, prepared.command.phase());
                assertFalse(firstView.cancel(true));
                assertFalse(secondView.cancel(false));
                TaskExitObservation<Object> exit = verifyNotNull(Futures.getDone(firstView));
                assertSame(exit, Futures.getDone(secondView));
                assertEquals(cancel, prepared.task.isCancelled());
                if (cancel)
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, exit.termination().kind());
                else if (event.equals("failure")) assertSame(failure, exit.failure());
                else assertSame(value, exit.result());
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}

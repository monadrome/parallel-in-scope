package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LiveBatchPropertyTest {
    private static final ImmutableList<Integer> INDICES = ImmutableList.of(0, 1, 2);

    @Test
    void everyReportRetainsOnlyThePositionsSettledAtItsRead() {
        List<Exception> errors = ImmutableList.of(new Exception(), new Exception(), new Exception());
        for (List<TaskTermination.Kind> word :
                Lists.cartesianProduct(Collections.nCopies(3, ImmutableList.copyOf(TaskTermination.Kind.values())))) {
            for (List<Integer> order : Collections2.permutations(INDICES)) {
                List<SettableFuture<Integer>> tasks =
                        ImmutableList.of(SettableFuture.create(), SettableFuture.create(), SettableFuture.create());
                TaskBatch<Integer> batch = PreparedStates.batchOver(CancellationToken.create(), tasks);
                List<TaskBatch.BatchReport> reports = new ArrayList<>();
                reports.add(batch.report());
                for (int i : order) {
                    switch (word.get(i)) {
                        case SUCCESS:
                            tasks.get(i).set(i);
                            break;
                        case FAILED:
                            tasks.get(i).setException(errors.get(i));
                            break;
                        case CANCELLED:
                            tasks.get(i).cancel(true);
                            break;
                    }
                    reports.add(batch.report());
                }
                for (int count = 0; count <= order.size(); count++) {
                    List<Integer> prefix = order.subList(0, count);
                    String input = "word=" + word + ", prefix=" + prefix;
                    Map<TaskTermination.Kind, Integer> expected = new EnumMap<>(TaskTermination.Kind.class);
                    Throwable first = null;
                    for (int i : INDICES) {
                        if (prefix.contains(i)) {
                            expected.merge(word.get(i), 1, Integer::sum);
                            if (word.get(i) == TaskTermination.Kind.FAILED && first == null) {
                                first = errors.get(i);
                            }
                        }
                    }
                    TaskBatch.BatchReport report = reports.get(count);
                    assertEquals(expected, report.terminationCounts(), input);
                    assertEquals(order.size() - count, report.pending(), input);
                    assertSame(first, report.firstException(), input);
                }
            }
        }
    }

    @Test
    void liveAndFrozenReadsKeepTheSameCauseWithTheirOwnExceptionRules() {
        for (Throwable failure : ImmutableList.of(new Exception(), new IllegalStateException())) {
            for (int position : INDICES) {
                List<ListenableFuture<Integer>> tasks = new ArrayList<>();
                for (int index : INDICES) {
                    tasks.add(
                            index == position
                                    ? Futures.immediateFailedFuture(failure)
                                    : Futures.immediateFuture(index));
                }
                TaskBatch<Integer> batch = PreparedStates.batchOver(CancellationToken.create(), tasks);
                assertSame(
                        failure,
                        assertThrows(ExecutionException.class, batch::valuesOrThrow)
                                .getCause());
                TaskBatchResult<Integer> frozen = batch.finish();
                if (failure instanceof RuntimeException) {
                    assertSame(failure, assertThrows(RuntimeException.class, frozen::valuesOrThrow));
                } else {
                    assertSame(
                            failure,
                            assertThrows(CompletionException.class, frozen::valuesOrThrow)
                                    .getCause());
                }
            }
        }
        for (int size = 1; size <= INDICES.size(); size++) {
            for (int position = 0; position < size; position++) {
                String input = "size=" + size + ", pending=" + position;
                SettableFuture<Integer> pending = SettableFuture.create();
                List<ListenableFuture<Integer>> tasks = new ArrayList<>();
                for (int index = 0; index < size; index++) {
                    tasks.add(index == position ? pending : Futures.immediateFuture(index));
                }
                TaskBatch<Integer> waiting = PreparedStates.batchOver(CancellationToken.create(), tasks);
                try {
                    Thread.currentThread().interrupt();
                    LeanCancellationException interrupted =
                            assertThrows(LeanCancellationException.class, waiting::valuesOrThrow, input);
                    assertTrue(interrupted.getCause() instanceof InterruptedException, input);
                    assertTrue(Thread.currentThread().isInterrupted(), input);
                    assertFalse(pending.isDone(), input);
                } finally {
                    Thread.interrupted();
                    pending.set(1);
                }
            }
        }
    }

    @Test
    void theSharedReadOnlyViewWaitsForEveryObservationInAnyOrder() throws Exception {
        for (int size : new int[] {0, 1, 3}) {
            for (List<Integer> order : Collections2.permutations(INDICES.subList(0, size))) {
                for (int firstRead = 0; firstRead <= size; firstRead++) {
                    String input = "order=" + order + ", first read=" + firstRead;
                    List<SettableFuture<Void>> publications = new ArrayList<>();
                    List<TaskExitObservation<Integer>> expected = new ArrayList<>();
                    List<Task<Integer>> tasks = new ArrayList<>();
                    CancellationToken token = CancellationToken.create();
                    for (int i = 0; i < size; i++) {
                        Exception problem = new Exception();
                        boolean failed = i == 1;
                        TaskTermination<Integer> outcome = failed
                                ? TaskTermination.failed(FailureCause.userCodeFailure(problem))
                                : TaskTermination.success(i);
                        TaskExitObservation<Integer> snapshot = TaskExitObservation.snapshot(
                                "batch", null, i, 1, 2, 3, outcome, failed ? null : i, failed ? problem : null);
                        expected.add(snapshot);
                        SettableFuture<Void> published = SettableFuture.create();
                        publications.add(published);
                        tasks.add(Task.of(
                                "batch",
                                token,
                                failed ? Futures.immediateFailedFuture(problem) : Futures.immediateFuture(i),
                                TaskObservation.of(() -> snapshot, published)));
                    }
                    TaskBatch<Integer> batch = TaskBatch.of(tasks);
                    for (int i : order.subList(0, firstRead)) {
                        publications.get(i).set(null);
                    }
                    ListenableFuture<List<TaskExitObservation<Integer>>> view = batch.observationsFuture();
                    for (int i : order.subList(firstRead, size)) {
                        assertSame(view, batch.observationsFuture(), input);
                        assertFalse(view.cancel(true), input);
                        assertFalse(view.isDone(), input);
                        assertTrue(publications.get(i).set(null), input);
                    }
                    assertSame(view, batch.observationsFuture(), input);
                    assertFalse(view.cancel(false), input);
                    assertTrue(view.isDone(), input);
                    List<TaskExitObservation<Integer>> actual = view.get(1, TimeUnit.SECONDS);
                    assertEquals(size, actual.size(), input);
                    for (int i = 0; i < size; i++) {
                        assertSame(expected.get(i), actual.get(i), input);
                    }
                    if (size > 0) {
                        assertThrows(UnsupportedOperationException.class, actual::clear, input);
                    }
                }
            }
        }
    }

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

    enum Terminal {
        ALL,
        COMBINE,
        RACE
    }

    @ParameterizedTest
    @EnumSource(Terminal.class)
    void zeroGraceStillWaitsForSubmissionAfterLogicalSettlement(Terminal terminal) throws Exception {
        SettableFuture<Void> submitted = SettableFuture.create();
        CountDownLatch waiting = new CountDownLatch(1);
        ListenableFuture<Void> gate = new SimpleForwardingListenableFuture<Void>(submitted) {
            @Override
            public Void get() throws InterruptedException, ExecutionException {
                waiting.countDown();
                return super.get();
            }
        };
        CancellationToken token = CancellationToken.create();
        SettableFuture<Integer> value = SettableFuture.create();
        TaskBatch<Integer> batch =
                PreparedStates.batchOver(token, Collections.singletonList(value), Duration.ZERO, gate);
        QuorumRace race = terminal == Terminal.RACE
                ? PreparedStates.raceOver(token, batch, 1, new ManualClock().scheduler())
                : null;
        value.set(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> result = caller.submit(() -> {
                if (terminal == Terminal.RACE) {
                    return batch.finishRace(verifyNotNull(race))
                            .winnerValuesOrThrow()
                            .get(0);
                } else if (terminal == Terminal.COMBINE) {
                    Task<Integer> end = Task.of("end", token, Futures.immediateFuture(1));
                    return batch.finishCombined(end).terminalValueOrThrow();
                }
                return batch.finish().valuesOrThrow().get(0);
            });
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            assertFalse(result.isDone());
            submitted.set(null);
            assertEquals(1, result.get(5, TimeUnit.SECONDS));
        } finally {
            submitted.set(null);
            caller.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBrokenPublishedSnapshotCannotBeMistakenForMissingData(boolean terminal) {
        IllegalStateException failure = new IllegalStateException("snapshot failed");
        CancellationToken token = CancellationToken.create();
        SettableFuture<Integer> value = SettableFuture.create();
        TaskObservation<Integer> observation = TaskObservation.of(
                () -> {
                    throw failure;
                },
                value);
        Task<Integer> broken = Task.of("broken", token, value, observation);
        Task<Integer> ready = Task.of("ready", token, Futures.immediateFuture(1));
        TaskBatch<Integer> batch = TaskBatch.of(
                ExecutionExitTracker.empty(),
                Futures.immediateVoidFuture(),
                Collections.singletonList(terminal ? ready : broken),
                token,
                Duration.ZERO);
        value.set(1);
        assertTrue(broken.terminationFuture().isDone());
        assertTrue(broken.completionFuture().isDone());
        AssertionError error =
                assertThrows(AssertionError.class, () -> batch.finishCombined(terminal ? broken : ready));
        assertSame(failure, com.google.common.base.Throwables.getRootCause(error));
    }
}

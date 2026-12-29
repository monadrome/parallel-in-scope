package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Properties of {@code design/sliding-window-refill.md}. */
class BatchWindowPropertyTest {
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void everyHandoffFailureOwnsTheEntireRejectedSuffix(JoinPolicy policy) throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            for (Throwable rejection :
                    ImmutableList.of(new RejectedExecutionException(), new Exception(), new AssertionError())) {
                for (int rejectAt = 0; rejectAt < BatchQueueFixture.INPUT.size(); rejectAt++) {
                    String input = "rejectAt=" + rejectAt + ", cause="
                            + rejection.getClass().getSimpleName();
                    fixture.queue.reset();
                    fixture.queue.rejectAt = rejectAt;
                    fixture.queue.rejection = rejection;
                    List<Integer> entered = new ArrayList<>();
                    TaskBatch<Integer> batch = fixture.par.submitBatch(
                            BatchQueueFixture.INPUT,
                            i -> {
                                entered.add(i);
                                return i;
                            },
                            BatchQueueFixture.OPTIONS.joinPolicy(policy).parallelism(2));
                    for (int i = 0; i < rejectAt; i++) {
                        fixture.queue.accepted.get(i).run();
                    }
                    assertEquals(rejectAt + 1, fixture.queue.attempts, input);
                    assertEquals(rejectAt, fixture.queue.accepted.size(), input);
                    assertTrue(batch.submitCanceller().isDone(), input);
                    assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                    TaskBatchResult<Integer> frozen = batch.finish();
                    int completed = policy == JoinPolicy.AWAIT_ALL ? rejectAt : Math.max(0, rejectAt - 1);
                    assertEquals(BatchQueueFixture.INPUT.subList(0, completed), entered, input);
                    for (int i = 0; i < BatchQueueFixture.INPUT.size(); i++) {
                        ImmediateResult<Integer> item = frozen.results().get(i);
                        TaskExitObservation<Integer> observation =
                                frozen.completions().get(i);
                        assertSame(item.termination(), observation.termination(), input);
                        if (i >= rejectAt) {
                            TerminationAssertions.assertSubmissionFailure(item.termination());
                            assertSame(
                                    rejection, verifyNotNull(item.throwable()).getCause(), input);
                            assertSame(item.throwable(), observation.failure(), input);
                            assertEquals(0L, observation.startTimeNanos(), input);
                            assertEquals(0L, observation.endTimeNanos(), input);
                        } else if (i < completed) {
                            assertEquals(i, item.termination().value(), input);
                        } else {
                            TerminationAssertions.assertCancelled(item.termination(), ABORTED_BY_FAIL_FAST);
                        }
                    }
                }
            }
        }
    }

    private static final int SIZE = 5;

    @ParameterizedTest
    @ValueSource(ints = {1, 2, SIZE - 1, SIZE, SIZE + 1, Integer.MAX_VALUE})
    void everyReachableReleaseOrderRefillsOnlyTheSettledSlots(int width) throws Exception {
        for (List<Integer> order : Collections2.permutations(ImmutableList.of(0, 1, 2, 3, 4))) {
            if (!reachable(order, width)) {
                continue;
            }
            String input = "width=" + width + ", order=" + order;
            List<Runnable> handed = new ArrayList<>();
            List<Integer> pendingAtHandoff = new ArrayList<>();
            List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(SIZE);
            SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(
                    command -> {
                        handed.add(command);
                        int pending = 0;
                        for (Runnable previous : handed) {
                            if (!((Future<?>) previous).isDone()) {
                                pending++;
                            }
                        }
                        pendingAtHandoff.add(pending);
                    },
                    PreparedStates.windowUnit("batch", width, SIZE));
            List<Task<Integer>> views = window.viewsFor(tasks);
            TaskBatch<Integer> batch = window.submitAll(tasks, views);
            for (int step = 0; step < SIZE; step++) {
                int expected = Math.min(SIZE, Math.min(width, SIZE) + step);
                assertEquals(expected, handed.size(), input);
                assertEquals(expected == SIZE, batch.submitCanceller().isDone(), input);
                int index = order.get(step);
                assertSame(tasks.get(index), handed.get(index), input);
                assertSame(views.get(index), batch.results().get(index), input);
                assertFalse(views.get(index).isDone(), input);
                handed.get(index).run();
                assertTrue(views.get(index).isDone(), input);
            }
            assertEquals(tasks, handed, input);
            assertTrue(pendingAtHandoff.stream().allMatch(count -> count <= width), input + pendingAtHandoff);
            assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
            assertEquals(ImmutableList.of(0, 1, 2, 3, 4), batch.valuesOrThrow(), input);
        }
    }

    private static boolean reachable(List<Integer> order, int width) {
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i) - i >= width) {
                return false;
            }
        }
        return true;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void aCancelledInitialPositionIsSkippedButACancelledRefillStopsTheTail(int width) {
        for (int cancelled = 0; cancelled < SIZE; cancelled++) {
            String input = "width=" + width + ", cancelled=" + cancelled;
            List<Runnable> handed = new ArrayList<>();
            SlidingWindowSubmitter<Integer> window =
                    new SlidingWindowSubmitter<>(handed::add, PreparedStates.windowUnit("batch", width, SIZE));
            int[] entries = new int[SIZE];
            List<ExecutionPhaseHintFuture<Integer>> tasks = numberedTasks(entries);
            List<Task<Integer>> views = window.viewsFor(tasks);
            assertTrue(views.get(cancelled).cancel(true), input);
            TaskBatch<Integer> batch = window.submitAll(tasks, views);
            List<Runnable> expected = new ArrayList<>(tasks);
            if (cancelled < width) {
                expected.remove(cancelled);
            } else {
                expected.subList(cancelled, SIZE).clear();
            }
            for (int i = 0; i < expected.size(); i++) {
                assertSame(expected.get(i), handed.get(i), input);
                handed.get(i).run();
            }
            assertEquals(expected, handed, input);
            assertTrue(batch.submitCanceller().isDone(), input);
            tasks.forEach(Runnable::run);
            for (int i = 0; i < SIZE; i++) {
                boolean ran = expected.contains(tasks.get(i));
                assertEquals(ran ? 1 : 0, entries[i], input);
                assertEquals(!ran, views.get(i).isCancelled(), input);
                if (ran) {
                    assertEquals(i, verifyNotNull(views.get(i).termination()).value(), input);
                }
            }
        }
    }

    @Test
    void cancellingOnlySubmissionLeavesEveryHandedCommandRunnable() throws Exception {
        for (int width = 1; width < SIZE; width++) {
            for (int released = 0; released < SIZE - width; released++) {
                String input = "width=" + width + ", released=" + released;
                int[] entries = new int[SIZE];
                List<ExecutionPhaseHintFuture<Integer>> tasks = numberedTasks(entries);
                List<Runnable> handed = new ArrayList<>();
                SlidingWindowSubmitter<Integer> window =
                        new SlidingWindowSubmitter<>(handed::add, PreparedStates.windowUnit("batch", width, SIZE));
                TaskBatch<Integer> batch = window.submitAll(tasks, window.viewsFor(tasks));
                for (int i = 0; i < released; i++) {
                    handed.get(i).run();
                }
                int boundary = released + width;
                assertEquals(boundary, handed.size(), input);
                assertTrue(batch.submitCanceller().cancel(true), input);
                assertFalse(batch.submitCanceller().cancel(true), input);
                for (int i = released; i < boundary; i++) {
                    assertFalse(tasks.get(i).isDone(), input);
                    handed.get(i).run();
                }
                assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                tasks.forEach(Runnable::run);
                assertEquals(tasks.subList(0, boundary), handed, input);
                TaskBatchResult<Integer> frozen = batch.finish();
                for (int i = 0; i < SIZE; i++) {
                    ImmediateResult<Integer> result = frozen.results().get(i);
                    assertEquals(i < boundary ? 1 : 0, entries[i], input);
                    if (i < boundary) {
                        assertEquals(i, result.termination().value(), input);
                    } else {
                        TerminationAssertions.assertSubmissionFailure(result.termination());
                    }
                }
            }
        }
    }

    private static List<ExecutionPhaseHintFuture<Integer>> numberedTasks(int[] entries) {
        List<ExecutionPhaseHintFuture<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < entries.length; i++) {
            int index = i;
            tasks.add(ExecutionPhaseHintFuture.create(() -> {
                entries[index]++;
                return index;
            }));
        }
        return tasks;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void lengtheningInlineRunsDoesNotIncreaseHandoffDepth(int width) throws Exception {
        for (int stride : new int[] {2, 5, 31, 257}) {
            String input = "width=" + width + ", stride=" + stride;
            int[] entries = new int[stride * 3 + 1];
            List<ExecutionPhaseHintFuture<Integer>> tasks = numberedTasks(entries);
            Queue<Runnable> queued = new ArrayDeque<>();
            class MixedHandoff {
                int depth;
                int deepest;
                int count;

                void execute(Runnable command) {
                    depth++;
                    deepest = Math.max(depth, deepest);
                    try {
                        if (count++ % stride == 0) {
                            queued.add(command);
                        } else {
                            command.run();
                        }
                    } finally {
                        depth--;
                    }
                }
            }
            MixedHandoff mixed = new MixedHandoff();
            SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(
                    mixed::execute, PreparedStates.windowUnit("batch", width, entries.length));
            TaskBatch<Integer> batch = window.submitAll(tasks, window.viewsFor(tasks));
            while (!queued.isEmpty()) {
                assertTrue(mixed.count <= entries.length, input);
                queued.remove().run();
            }
            assertEquals(1, mixed.deepest, input);
            assertEquals(entries.length, mixed.count, input);
            assertTrue(batch.submitCanceller().isDone(), input);
            assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
            for (int count : entries) {
                assertEquals(1, count, input);
            }
        }
    }
}

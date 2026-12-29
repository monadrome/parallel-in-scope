package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.QUORUM_REACHED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** Properties of {@code design/batch-race.md}. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchRacePropertyTest {
    private static void assertReadOnly(List<?> list, String input) {
        assertThrows(UnsupportedOperationException.class, list::clear, input);
    }

    private enum Event {
        SUCCESS,
        FAILURE,
        CHECKED,
        ERROR,
        CANCEL
    }

    @Test
    void everyRelabellingKeepsTheFirstDecisivePrefixAndItsPayloads() {
        ManualClock clock = new ManualClock();
        for (int n = 1; n <= 3; n++) {
            List<Integer> indices = ImmutableList.of(0, 1, 2).subList(0, n);
            for (List<Event> events :
                    Lists.cartesianProduct(Collections.nCopies(n, ImmutableList.copyOf(Event.values())))) {
                List<Throwable> failures = new ArrayList<>();
                List<Object> values = new ArrayList<>();
                for (Event event : events) {
                    failures.add(
                            event == Event.CHECKED
                                    ? new Exception()
                                    : event == Event.ERROR ? new AssertionError() : new IllegalStateException());
                    values.add(new Object());
                }
                for (int k = 1; k <= n; k++) {
                    // Reassign each event (with its original payload) to every possible input position.
                    for (List<Integer> order : Collections2.permutations(indices)) {
                        checkPrefix(clock, events, order, k, failures, values);
                    }
                }
            }
        }
    }

    private static void checkPrefix(
            ManualClock clock,
            List<Event> events,
            List<Integer> order,
            int k,
            List<Throwable> failures,
            List<Object> values) {
        String input = "events=" + events + ", positions=" + order + ", k=" + k;
        int n = order.size();
        List<SettableFuture<Object>> candidates = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            candidates.add(SettableFuture.create());
        }
        CancellationToken token = CancellationToken.create();
        TaskBatch<Object> batch = PreparedStates.batchOver(token, candidates, Duration.ZERO);
        QuorumRace race = PreparedStates.raceOver(token, batch, k, clock.scheduler());

        // Partition the script by event time. Crossing either threshold fixes the prefix.
        List<Integer> successes = new ArrayList<>();
        List<Integer> misses = new ArrayList<>();
        for (int step = 0; step < n; step++) {
            (events.get(step) == Event.SUCCESS ? successes : misses).add(step);
        }
        boolean won = successes.size() >= k;
        int last = won ? successes.get(k - 1) : misses.get(n - k);
        List<Integer> winners = new ArrayList<>();
        List<Object> replies = new ArrayList<>();
        for (int step = 0; step <= last; step++) {
            int index = order.get(step);
            SettableFuture<Object> next = candidates.get(index);
            assertFalse(race.isDone(), input);
            switch (events.get(step)) {
                case SUCCESS:
                    winners.add(index);
                    replies.add(values.get(step));
                    assertTrue(next.set(values.get(step)), input);
                    break;
                case CANCEL:
                    assertTrue(next.cancel(true), input);
                    break;
                default:
                    assertTrue(next.setException(failures.get(step)), input);
            }
            assertEquals(step == last, race.isDone(), input);
            assertEquals(winners, race.winnerIndices(), input);
            assertEquals(step == last && !won ? index : -1, race.decidingMiss(), input);
        }
        assertTrue(candidates.stream().allMatch(SettableFuture::isDone), input);
        BatchRaceResult<Object> result = batch.finishRace(race);
        assertEquals(winners, result.winnerIndices(), input);
        assertEquals(n, result.results().size(), input);
        for (int step = 0; step < n; step++) {
            ImmediateResult<Object> item = result.results().get(order.get(step));
            if (step > last) {
                TerminationAssertions.assertCancelled(item.termination(), won ? QUORUM_REACHED : ABORTED_BY_FAIL_FAST);
            } else if (events.get(step) == Event.SUCCESS) {
                assertSame(values.get(step), item.termination().value(), input);
            } else if (events.get(step) == Event.CANCEL) {
                TerminationAssertions.assertCancelled(item.termination(), CANCELLED_BY_CALLER);
            } else {
                assertSame(failures.get(step), item.throwable(), input);
                TerminationAssertions.assertUserFailure(item.termination());
            }
        }
        if (won) {
            assertTrue(result.termination().successful(), input);
            assertEquals(replies, result.winnerValuesOrThrow(), input);
        } else if (events.get(last) == Event.CANCEL) {
            TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
            assertThrows(CancellationException.class, result::winnerValuesOrThrow, input);
        } else {
            Throwable error = failures.get(last);
            assertSame(error, result.termination().failure(), input);
            if (events.get(last) == Event.CHECKED) {
                assertSame(
                        error,
                        assertThrows(CompletionException.class, result::winnerValuesOrThrow, input)
                                .getCause(),
                        input);
            } else {
                assertSame(error, assertThrows(error.getClass(), result::winnerValuesOrThrow, input), input);
            }
        }
    }

    enum Stop {
        REQUEST,
        PARENT,
        DEADLINE
    }

    @ParameterizedTest
    @EnumSource(Stop.class)
    void externalStopRetainsAcceptedSuccessesAndToleratedFailures(Stop stop) {
        // For k=3 of 5, every prefix through two successes and two misses is undecided.
        for (List<Boolean> prefix : Collections2.orderedPermutations(ImmutableList.of(true, true, false, false))) {
            for (int count = 0; count <= prefix.size(); count++) {
                String input = "stop=" + stop + ", prefix=" + prefix.subList(0, count);
                ManualClock clock = new ManualClock();
                CancellationToken parent =
                        new CancellationToken(null, Long.MAX_VALUE, clock.ticker(), clock.scheduler());
                CancellationToken token = new CancellationToken(parent, 10);
                SettableFuture<Void> request = SettableFuture.create();
                token.cancelOn(request);
                List<SettableFuture<Integer>> positions = ImmutableList.of(
                        SettableFuture.create(),
                        SettableFuture.create(),
                        SettableFuture.create(),
                        SettableFuture.create(),
                        SettableFuture.create());
                TaskBatch<Integer> batch = PreparedStates.batchOver(token, positions);
                QuorumRace race = PreparedStates.raceOver(token, batch, 3, clock.scheduler());
                List<Integer> winners = new ArrayList<>();
                List<Exception> failures = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    failures.add(new Exception());
                    if (prefix.get(i)) {
                        winners.add(i);
                        assertTrue(positions.get(i).set(i), input);
                    } else {
                        assertTrue(positions.get(i).setException(failures.get(i)), input);
                    }
                }
                assertFalse(race.isDone(), input);
                if (stop == Stop.REQUEST) {
                    request.set(null);
                } else if (stop == Stop.PARENT) {
                    parent.cancel();
                } else {
                    clock.advance(Duration.ofNanos(10));
                }
                assertTrue(race.isDone(), input);
                assertTrue(positions.stream().allMatch(SettableFuture::isDone), input);
                BatchRaceResult<Integer> result = batch.finishRace(race);
                TerminationAssertions.assertScopeCancelled(
                        result.termination(),
                        stop == Stop.REQUEST
                                ? CANCELLED_BY_CALLER
                                : stop == Stop.DEADLINE ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                assertEquals(winners, result.winnerIndices(), input);
                assertThrows(CancellationException.class, result::winnerValuesOrThrow, input);
                for (int i = 0; i < positions.size(); i++) {
                    ImmediateResult<Integer> item = result.results().get(i);
                    if (i >= count) {
                        TerminationAssertions.assertCancelled(
                                item.termination(),
                                stop == Stop.DEADLINE ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                    } else if (prefix.get(i)) {
                        assertEquals(i, item.termination().value(), input);
                    } else {
                        assertSame(failures.get(i), item.throwable(), input);
                    }
                }
            }
        }
    }

    @Test
    void aRejectedSuffixLeavesExactlyTheAcceptedCapacity() {
        for (int accepted = 0; accepted < 5; accepted++) {
            for (int quorum = 1; quorum <= 5; quorum++) {
                String input = "accepted=" + accepted + ", k=" + quorum;
                List<Runnable> queued = new ArrayList<>();
                RejectedExecutionException rejection = new RejectedExecutionException();
                int capacity = accepted;
                MultiTaskContext unit = PreparedStates.windowUnit("race", 5, 5);
                SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(
                        command -> {
                            if (queued.size() == capacity) {
                                throw rejection;
                            }
                            queued.add(command);
                        },
                        unit);
                List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(5);
                List<Task<Integer>> views = window.viewsFor(tasks);
                QuorumRace race = new QuorumRace(quorum, views);
                com.google.common.util.concurrent.ListenableFuture<?> completion = race.bindRace(
                        unit.cancellationToken(), Futures.immediateVoidFuture(), new ManualClock().scheduler());
                TaskBatch<Integer> batch = window.submitAll(tasks, views);
                assertEquals(capacity, queued.size(), input);
                assertEquals(quorum > capacity, race.isDone(), input);
                Collections.reverse(queued);
                queued.forEach(Runnable::run);
                assertTrue(race.isDone(), input);
                assertTrue(tasks.stream().allMatch(ExecutionPhaseHintFuture::isDone), input);
                assertTrue(completion.isDone(), input);
                BatchRaceResult<Integer> result = batch.finishRace(race);
                for (int i = capacity; i < 5; i++) {
                    ImmediateResult<Integer> rejected = result.results().get(i);
                    TerminationAssertions.assertSubmissionFailure(rejected.termination());
                    assertSame(rejection, verifyNotNull(rejected.throwable()).getCause(), input);
                }
                if (quorum > capacity) {
                    TerminationAssertions.assertScopeFailed(
                            result.termination(), FailureCause.Kind.SUBMISSION_REJECTED);
                    // Each rejected position wraps the same executor error. The first miss beyond
                    // the tolerance decides, even if later positions have the same cause.
                    int deciding = capacity + (tasks.size() - quorum);
                    assertEquals(deciding, race.decidingMiss(), input);
                    ImmediateResult<Integer> miss = result.results().get(deciding);
                    assertSame(miss.failureCause(), result.termination().failureCause(), input);
                    assertSame(miss.throwable(), result.termination().failure(), input);
                    SubmissionException thrown =
                            assertThrows(SubmissionException.class, result::winnerValuesOrThrow, input);
                    assertSame(miss.throwable(), thrown, input);
                    assertSame(rejection, thrown.getCause(), input);
                    assertTrue(result.winnerIndices().isEmpty(), input);
                } else {
                    List<Integer> expected = new ArrayList<>();
                    for (int i = 1; i <= quorum; i++) {
                        expected.add(capacity - i);
                    }
                    assertEquals(expected, result.winnerIndices(), input);
                    assertEquals(expected, result.winnerValuesOrThrow(), input);
                }
            }
        }
    }

    @Test
    void aNarrowWindowStopsClaimingAtTheDecidingSuccess() {
        for (int k = 2; k <= 4; k++) {
            for (int width = 1; width < k; width++) {
                for (int miss : new int[] {-1, 0, k - 1}) {
                    String input = "k=" + k + ", width=" + width + ", miss=" + miss;
                    int n = 9;
                    MultiTaskContext unit = PreparedStates.windowUnit("race", width, n);
                    List<Runnable> handed = new ArrayList<>();
                    SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(handed::add, unit);
                    List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(n);
                    if (miss >= 0) {
                        tasks.set(miss, ExecutionPhaseHintFuture.create(() -> {
                            throw new IllegalStateException();
                        }));
                    }
                    List<Task<Integer>> views = window.viewsFor(tasks);
                    QuorumRace race = new QuorumRace(k, views);
                    com.google.common.util.concurrent.ListenableFuture<?> completion = race.bindRace(
                            unit.cancellationToken(), Futures.immediateVoidFuture(), new ManualClock().scheduler());
                    TaskBatch<Integer> batch = window.submitAll(tasks, views);
                    List<Integer> winners = new ArrayList<>();
                    int decisive = miss < 0 ? k - 1 : k;
                    for (int i = 0; i <= decisive; i++) {
                        assertEquals(width + i, handed.size(), input);
                        handed.get(i).run();
                        if (i != miss) {
                            winners.add(i);
                        }
                        assertEquals(winners, race.winnerIndices(), input);
                        assertEquals(i == decisive, race.isDone(), input);
                    }
                    assertEquals(width + decisive, handed.size(), input);
                    assertTrue(batch.submitCanceller().isDone(), input);
                    assertTrue(completion.isDone(), input);
                    BatchRaceResult<Integer> result = batch.finishRace(race);
                    assertEquals(winners, result.winnerValuesOrThrow(), input);
                    for (int i = decisive + 1; i < n; i++) {
                        TerminationAssertions.assertCancelled(
                                result.results().get(i).termination(), QUORUM_REACHED);
                    }
                }
            }
        }
    }

    private static List<Arguments> nestedLoserPositions() {
        List<Arguments> cases = new ArrayList<>();
        for (int k = 1; k <= 2; k++) {
            for (int loser = 0; loser < 2; loser++) {
                cases.add(Arguments.of(k, loser));
            }
        }
        return cases;
    }

    @ParameterizedTest
    @MethodSource("nestedLoserPositions")
    void bothDecisionsInterruptTheNestedLoserAndReleaseItsParent(int k, int loser) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(3);
        ParId id = ParId.of("worker");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch parentInterrupted = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        CompletableFuture<TaskBatchResult<Integer>> nested = new CompletableFuture<>();
        IllegalStateException problem = new IllegalStateException();
        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Par par = runtime.par(id);
            BatchRaceResult<Integer> result = par.batch("race", Duration.ofSeconds(20))
                    .map(ImmutableList.of(0, 1), index -> {
                        if (index == loser) {
                            nested.complete(par.batchInheriting("nested")
                                    .map(Collections.singleton(0), item -> {
                                        entered.countDown();
                                        try {
                                            if (!release.await(10, TimeUnit.SECONDS)) {
                                                throw new AssertionError("nested loser was not interrupted");
                                            }
                                        } catch (InterruptedException stop) {
                                            interrupted.countDown();
                                            Thread.currentThread().interrupt();
                                        } finally {
                                            exited.countDown();
                                        }
                                        return item;
                                    })
                                    .runAll());
                            // The child can finish before cancellation reaches this candidate.
                            // Keep it pending so success cannot win that second race.
                            try {
                                if (!release.await(10, TimeUnit.SECONDS)) {
                                    throw new AssertionError("outer loser was not interrupted");
                                }
                            } catch (InterruptedException stop) {
                                parentInterrupted.countDown();
                                Thread.currentThread().interrupt();
                            }
                            return index;
                        }
                        if (!com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(
                                entered, 5, TimeUnit.SECONDS)) {
                            throw new AssertionError("nested task did not enter");
                        }
                        if (k == 2) {
                            throw problem;
                        }
                        return index;
                    })
                    .raceK(k);
            if (k == 1) {
                assertEquals(Collections.singletonList(1 - loser), result.winnerIndices());
            } else {
                assertSame(problem, result.termination().failure());
            }
            TerminationAssertions.assertCancelled(
                    result.results().get(loser).termination(), k == 1 ? QUORUM_REACHED : ABORTED_BY_FAIL_FAST);
            TaskBatchResult<Integer> child = nested.get(5, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(child.termination(), CANCELLED_BY_PARENT_SCOPE);
            TerminationAssertions.assertCancelled(child.results().get(0).termination(), CANCELLED_BY_PARENT_SCOPE);
            assertEquals(0, interrupted.getCount());
            assertEquals(0, parentInterrupted.getCount());
            assertEquals(0, exited.getCount());
            assertTrue(child.executionExitConfirmed());
            assertTrue(result.executionExitConfirmed());
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void repeatedAndEqualInputsAndNullRepliesEachOccupyOnePosition() {
        String first = "same";
        String equal = String.valueOf(first.toCharArray());
        List<String> inputs = ImmutableList.of(first, first, equal, "null");
        List<Runnable> commands = new ArrayList<>();
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        ParId id = ParId.of("worker");
        ManualClock clock = new ManualClock();
        class OrderedExecutor extends ForwardingExecutorService {
            List<Integer> order = ImmutableList.of();

            @Override
            protected ExecutorService delegate() {
                return direct;
            }

            @Override
            public void execute(Runnable command) {
                commands.add(command);
                if (commands.size() == inputs.size()) {
                    for (int i : order) {
                        commands.get(i).run();
                    }
                }
            }
        }
        OrderedExecutor executor = new OrderedExecutor();
        try (ParRuntime runtime = ParRuntime.builder()
                .register(id, executor)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build()) {
            for (List<Integer> order : Collections2.permutations(ImmutableList.of(0, 1, 2, 3))) {
                executor.order = order;
                for (int k = 1; k <= 4; k++) {
                    String input = "order=" + order + ", k=" + k;
                    commands.clear();
                    List<String> entries = new ArrayList<>();
                    SettableFuture<Void> request = SettableFuture.create();
                    BatchRaceResult<String> result = runtime.par(id)
                            .batch("race", Duration.ofSeconds(5))
                            .cancelOn(request)
                            .map(inputs, value -> {
                                entries.add(value);
                                return "null".equals(value) ? null : value;
                            })
                            .raceK(k);
                    List<Integer> winners = order.subList(0, k);
                    assertFalse(request.isDone(), input);
                    assertEquals(winners, result.winnerIndices(), input);
                    assertEquals(k, entries.size(), input);
                    for (int repeat = 0; repeat < 2; repeat++) {
                        if (repeat == 1) {
                            request.set(null);
                            clock.advance(Duration.ofSeconds(5));
                            commands.forEach(Runnable::run);
                        }
                        assertEquals(winners, result.winnerIndices(), input);
                        assertEquals(k, result.winnerValuesOrThrow().size(), input);
                        assertEquals(k, entries.size(), input);
                        for (int i = 0; i < k; i++) {
                            int index = winners.get(i);
                            String expected = index == 3 ? null : inputs.get(index);
                            assertSame(expected, result.winnerValuesOrThrow().get(i), input);
                            assertSame(
                                    expected,
                                    result.results().get(index).termination().value(),
                                    input);
                            assertTrue(result.results().get(index).successful(), input);
                            assertSame(expected, result.completions().get(index).result(), input);
                        }
                        for (int i : order.subList(k, inputs.size())) {
                            TerminationAssertions.assertCancelled(
                                    result.results().get(i).termination(), QUORUM_REACHED);
                        }
                    }
                    assertReadOnly(result.winnerIndices(), input);
                }
            }
        } finally {
            direct.shutdownNow();
        }
    }
}

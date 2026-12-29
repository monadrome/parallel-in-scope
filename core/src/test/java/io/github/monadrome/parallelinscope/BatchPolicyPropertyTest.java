package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.ABORTED_BY_FAIL_FAST;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.DEADLINE_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Each release runs on the test thread through settlement and all synchronous callbacks. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchPolicyPropertyTest {
    private static final ImmutableList<Integer> INPUT = ImmutableList.of(0, 1, 2, 3, 4);
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final BatchOptions OPTIONS = BatchOptions.timeout("window", LIMIT);
    private static final ParId ID = ParId.of("queue");
    private final ManualClock clock = new ManualClock();
    private final QueueExecutor queue = new QueueExecutor();
    private final ParRuntime runtime = ParRuntime.builder()
            .register(ID, queue)
            .ticker(clock.ticker())
            .timeoutScheduler(clock.scheduler())
            .build();
    private final Par par = runtime.par(ID);

    @AfterEach
    void close() {
        runtime.close();
        queue.shutdownNow();
    }

    private static final class QueueExecutor extends ForwardingExecutorService {
        private final ExecutorService direct = MoreExecutors.newDirectExecutorService();
        private final List<Runnable> accepted = new ArrayList<>();
        private int attempts;
        private int rejectAt = -1;
        private Throwable rejection = new RejectedExecutionException();

        @Override
        protected ExecutorService delegate() {
            return direct;
        }

        @Override
        public void execute(Runnable command) {
            if (attempts++ == rejectAt) {
                PreparedStates.throwUnchecked(rejection);
            }
            accepted.add(command);
        }

        void reset() {
            accepted.clear();
            attempts = 0;
        }
    }

    @ParameterizedTest
    @EnumSource(JoinPolicy.class)
    void everyHandoffFailureOwnsTheEntireRejectedSuffix(JoinPolicy policy) throws Exception {
        for (Throwable rejection :
                ImmutableList.of(new RejectedExecutionException(), new Exception(), new AssertionError())) {
            for (int rejectAt = 0; rejectAt < INPUT.size(); rejectAt++) {
                String input = "rejectAt=" + rejectAt + ", cause="
                        + rejection.getClass().getSimpleName();
                queue.reset();
                queue.rejectAt = rejectAt;
                queue.rejection = rejection;
                List<Integer> entered = new ArrayList<>();
                TaskBatch<Integer> batch = par.submitBatch(
                        INPUT,
                        i -> {
                            entered.add(i);
                            return i;
                        },
                        OPTIONS.joinPolicy(policy).parallelism(2));
                for (int i = 0; i < rejectAt; i++) {
                    queue.accepted.get(i).run();
                }
                assertEquals(rejectAt + 1, queue.attempts, input);
                assertEquals(rejectAt, queue.accepted.size(), input);
                assertTrue(batch.submitCanceller().isDone(), input);
                assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                TaskBatchResult<Integer> frozen = batch.finish();
                int completed = policy == JoinPolicy.AWAIT_ALL ? rejectAt : Math.max(0, rejectAt - 1);
                assertEquals(INPUT.subList(0, completed), entered, input);
                for (int i = 0; i < INPUT.size(); i++) {
                    ImmediateResult<Integer> item = frozen.results().get(i);
                    TaskExitObservation<Integer> observation =
                            frozen.completions().get(i);
                    assertSame(item.termination(), observation.termination(), input);
                    if (i >= rejectAt) {
                        TerminationAssertions.assertSubmissionFailure(item.termination());
                        assertSame(rejection, verifyNotNull(item.throwable()).getCause(), input);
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

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void settlingLaterPositionsEitherRefillsOrStopsAccordingToPolicy(int width) throws Exception {
        // Leave position zero queued. Every release below can exercise refill without its predecessor.
        for (JoinPolicy policy : Arrays.asList(null, JoinPolicy.FAIL_FAST, JoinPolicy.AWAIT_ALL)) {
            for (int index : new int[] {1, 2}) {
                for (Exception failure : Arrays.asList(null, new CancellationException(), new InterruptedException())) {
                    String input = "policy=" + policy + ", trigger=" + index + ", failure=" + failure;
                    queue.reset();
                    BatchOptions options = policy == null ? OPTIONS : OPTIONS.joinPolicy(policy);
                    TaskBatch<Integer> batch = par.submitBatch(
                            INPUT,
                            i -> {
                                if (i == index && failure != null) {
                                    PreparedStates.throwUnchecked(failure);
                                }
                                return i;
                            },
                            options.parallelism(width));
                    boolean stop = policy != JoinPolicy.AWAIT_ALL;
                    for (int i = 1; i < INPUT.size(); i++) {
                        assertEquals(Math.min(INPUT.size(), width + i - 1), queue.accepted.size(), input);
                        if (i == index && failure == null) {
                            assertTrue(batch.results().get(i).cancel(true), input);
                        } else {
                            queue.accepted.get(i).run();
                        }
                        if (i == index && stop) {
                            assertEquals(width + index - 1, queue.accepted.size(), input);
                            break;
                        }
                        assertFalse(batch.results().get(0).isDone(), input);
                    }
                    queue.accepted.forEach(Runnable::run);
                    assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                    TaskBatchResult<Integer> frozen = batch.finish();
                    for (int i = 0; i < INPUT.size(); i++) {
                        ImmediateResult<Integer> item = frozen.results().get(i);
                        TaskExitObservation<Integer> observation =
                                frozen.completions().get(i);
                        assertSame(item.termination(), observation.termination(), input);
                        if (i == index && failure == null) {
                            TerminationAssertions.assertCancelled(item.termination(), CANCELLED_BY_CALLER);
                        } else if (i == index) {
                            TerminationAssertions.assertUserFailure(item.termination());
                            assertSame(failure, item.throwable(), input);
                            assertSame(failure, observation.failure(), input);
                        } else if (stop && (i == 0 || i > index)) {
                            TerminationAssertions.assertCancelled(item.termination(), ABORTED_BY_FAIL_FAST);
                        } else {
                            assertEquals(i, item.termination().value(), input);
                        }
                    }
                    if (failure == null) {
                        TerminationAssertions.assertScopeCancelled(frozen.termination(), CANCELLED_BY_CALLER);
                        Throwable first = frozen.results().get(stop ? 0 : index).throwable();
                        assertSame(first, assertThrows(CancellationException.class, frozen::orThrow), input);
                        assertSame(first, assertThrows(CancellationException.class, frozen::valuesOrThrow), input);
                    } else {
                        assertSame(failure, frozen.termination().failure(), input);
                    }
                }
            }
        }
    }

    @Test
    void theFirstFailedInputWinsInEverySettlementOrder() throws Exception {
        for (List<Integer> order : Collections2.permutations(ImmutableList.of(0, 1, 2))) {
            queue.reset();
            String input = order.toString();
            Exception first = new Exception();
            IllegalStateException last = new IllegalStateException();
            TaskBatch<Integer> batch = par.submitBatch(
                    INPUT.subList(0, 3),
                    i -> {
                        if (i == 0) {
                            PreparedStates.throwUnchecked(first);
                        } else if (i == 2) {
                            throw last;
                        }
                        return i;
                    },
                    OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL));
            for (int index : order) {
                queue.accepted.get(index).run();
                assertTrue(batch.results().get(index).isDone(), input);
            }
            assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
            TaskBatchResult<Integer> frozen = batch.finish();
            assertSame(first, frozen.termination().failure(), input);
            assertSame(frozen.results().get(0), frozen.failedTaskResult().orElse(null), input);
            assertSame(
                    first,
                    assertThrows(CompletionException.class, frozen::valuesOrThrow)
                            .getCause(),
                    input);
            assertSame(last, frozen.results().get(2).throwable(), input);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExternalStopOnlyReclassifiesUnfinishedPositions(boolean deadline) throws Exception {
        for (int prefix = 0; prefix <= 3; prefix++) {
            for (int failed = -1; failed < prefix; failed++) {
                String input = "prefix=" + prefix + ", failed=" + failed;
                queue.reset();
                SettableFuture<Void> stop = SettableFuture.create();
                int bad = failed;
                IllegalStateException problem = new IllegalStateException();
                TaskBatch<Integer> batch = par.submitBatch(
                        INPUT,
                        i -> {
                            if (i == bad) {
                                throw problem;
                            }
                            return i;
                        },
                        OPTIONS.joinPolicy(JoinPolicy.AWAIT_ALL).parallelism(2).cancelOn(stop));
                for (int i = 0; i < prefix; i++) {
                    queue.accepted.get(i).run();
                }
                if (deadline) {
                    clock.advance(LIMIT);
                } else {
                    stop.set(null);
                }
                queue.accepted.forEach(Runnable::run);
                assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                TaskBatchResult<Integer> frozen = batch.finish();
                TaskBatchResult<Integer> withoutToken = new TaskBatchResult<>(
                        "window", frozen.results(), frozen.completions(), frozen.unexitedExecutions());
                if (bad >= 0) {
                    assertSame(problem, frozen.termination().failure(), input);
                    assertSame(problem, withoutToken.termination().failure(), input);
                } else {
                    TerminationAssertions.assertScopeCancelled(
                            frozen.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_CALLER);
                    assertEquals(
                            "window",
                            verifyNotNull(frozen.termination().cancellationReason())
                                    .source(),
                            input);
                    TerminationAssertions.assertScopeCancelled(
                            withoutToken.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                }
                for (int i = 0; i < INPUT.size(); i++) {
                    ImmediateResult<Integer> item = frozen.results().get(i);
                    if (i >= prefix) {
                        TerminationAssertions.assertCancelled(
                                item.termination(), deadline ? DEADLINE_EXCEEDED : CANCELLED_BY_PARENT_SCOPE);
                    } else if (i == bad) {
                        assertSame(problem, item.throwable(), input);
                    } else {
                        assertEquals(i, item.termination().value(), input);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingAQueuedBatchPreservesTheCallerFlagAndExecutor(boolean interrupted) throws Exception {
        for (int width : new int[] {1, 3}) {
            queue.reset();
            AtomicInteger calls = new AtomicInteger();
            TaskBatch<Integer> batch = par.submitBatch(
                    INPUT,
                    i -> calls.incrementAndGet(),
                    OPTIONS.parallelism(width).closeGrace(Duration.ZERO));
            assertEquals(width, queue.accepted.size());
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
            queue.accepted.forEach(Runnable::run);
            assertEquals(0, calls.get());
            assertFalse(queue.isShutdown());
            queue.execute(calls::incrementAndGet);
            queue.accepted.get(width).run();
            assertEquals(1, calls.get());
        }
    }

    @Test
    void theInitialQueueUsesTheCopiedLengthEvenWhenTheEstimateWasZero() throws Exception {
        for (int estimate : new int[] {0, 1, 5, 8}) {
            for (int width : new int[] {1, 3, 5, Integer.MAX_VALUE}) {
                String input = "estimate=" + estimate + ", width=" + width;
                queue.reset();
                AbstractCollection<Integer> source = new AbstractCollection<Integer>() {
                    @Override
                    public int size() {
                        return estimate;
                    }

                    @Override
                    public boolean isEmpty() {
                        return false;
                    }

                    @Override
                    public Iterator<Integer> iterator() {
                        return INPUT.iterator();
                    }
                };
                TaskBatch<Integer> batch = par.submitBatch(source, i -> i, OPTIONS.parallelism(width));
                assertEquals(Math.min(INPUT.size(), width), queue.accepted.size(), input);
                for (int index : INPUT) {
                    queue.accepted.get(index).run();
                }
                assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                assertEquals(INPUT, batch.finish().valuesOrThrow(), input);
            }
        }
    }

    @Test
    void singleAndSingletonUseTheSameWorkAndDeadlineBoundaries() {
        assertThrows(IllegalArgumentException.class, () -> par.submit("single", () -> 1, TaskOptions.inheritTimeout()));
        assertThrows(
                IllegalArgumentException.class,
                () -> par.batchInheriting("batch")
                        .map(INPUT.subList(0, 1), i -> i)
                        .runAll());
        for (boolean reject : new boolean[] {false, true}) {
            for (boolean fail : new boolean[] {false, true}) {
                for (Duration queued :
                        ImmutableList.of(Duration.ZERO, LIMIT.minusNanos(1), LIMIT, LIMIT.plusNanos(1))) {
                    String input = "reject=" + reject + ", fail=" + fail + ", queued=" + queued;
                    queue.reset();
                    queue.rejectAt = reject ? 0 : -1;
                    AtomicInteger calls = new AtomicInteger();
                    IllegalArgumentException problem = new IllegalArgumentException();
                    java.util.function.Supplier<Integer> body = () -> {
                        calls.incrementAndGet();
                        if (fail) {
                            throw problem;
                        }
                        return 7;
                    };
                    TaskFuture<Integer> single = par.submit("single", body::get, TaskOptions.timeout(LIMIT));
                    queue.attempts = 0;
                    TaskBatch<Integer> batch = par.submitBatch(Collections.singleton(0), i -> body.get(), OPTIONS);
                    clock.advance(queued);
                    queue.accepted.forEach(Runnable::run);
                    assertTrue(single.isDone(), input);
                    assertTrue(batch.results().get(0).isDone(), input);
                    TaskTermination<Integer> one = verifyNotNull(single.termination());
                    TaskTermination<Integer> other =
                            batch.finish().results().get(0).termination();
                    assertEquals(one.kind(), other.kind(), input);
                    boolean expired = queued.compareTo(LIMIT) >= 0;
                    for (TaskTermination<Integer> outcome : ImmutableList.of(one, other)) {
                        if (reject) {
                            TerminationAssertions.assertSubmissionFailure(outcome);
                            assertSame(
                                    queue.rejection,
                                    verifyNotNull(outcome.failureCause())
                                            .cause()
                                            .getCause(),
                                    input);
                        } else if (expired) {
                            TerminationAssertions.assertCancelled(outcome, DEADLINE_EXCEEDED);
                        } else if (fail) {
                            TerminationAssertions.assertUserFailure(outcome);
                            assertSame(
                                    problem,
                                    verifyNotNull(outcome.failureCause()).cause(),
                                    input);
                        } else {
                            assertEquals(7, outcome.value(), input);
                        }
                    }
                    assertEquals(reject || expired ? 0 : 2, calls.get(), input);
                }
            }
        }
    }
}

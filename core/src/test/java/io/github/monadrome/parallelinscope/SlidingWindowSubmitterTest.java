package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import java.io.IOException;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class SlidingWindowSubmitterTest {

    /**
     * Submits through the production two-step shape: the caller builds the element views first, so
     * it can bind them before submission starts, then hands both lists to the submitter. These
     * tests exercise the submitter directly and have nothing to bind, so they pair the two calls
     * here.
     */
    private static <V> TaskBatch<V> submitAllWithViews(
            SlidingWindowSubmitter<V> submitter, List<? extends ExecutionPhaseHintFuture<V>> tasks) {
        return submitter.submitAll(tasks, submitter.viewsFor(tasks));
    }

    /**
     * A completion can return its slot after the owner sees a full window but before it
     * releases the drain gate. The owner must then retry because the listener saw a busy gate.
     */
    @Test
    void retriesWhenCompletionReturnsASlotJustBeforeGateRelease() throws Exception {
        ConcurrentLinkedQueue<Runnable> commands = new ConcurrentLinkedQueue<>();
        SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(commands::add, context(2, 1));
        // Observe listener registration on a real future. All Future operations still delegate.
        @SuppressWarnings("DoNotMock")
        ExecutionPhaseHintFuture<Integer> first = spy(ExecutionPhaseHintFuture.create(() -> 1));
        List<ExecutionPhaseHintFuture<Integer>> tasks = List.of(first, ExecutionPhaseHintFuture.create(() -> 2));
        List<Task<Integer>> views = window.viewsFor(tasks);
        doAnswer(call -> {
                    completeAtGateRelease(call.getArgument(0), commands);
                    return call.callRealMethod();
                })
                .when(first)
                .addListener(any(Runnable.class), any(Executor.class));

        TaskBatch<Integer> batch = window.submitAll(tasks, views);

        assertThat(first.isDone()).isTrue();
        assertThat(commands).hasSize(1);
        assertThat(batch.submitCanceller().isDone()).isTrue();
        commands.remove().run();
        assertThat(batch.results())
                .extracting(task -> task.get(1, TimeUnit.SECONDS))
                .containsExactly(1, 2);
    }

    /** Intercept only the first release, leaving real task completion and the gate CAS intact. */
    private static void completeAtGateRelease(Runnable listener, ConcurrentLinkedQueue<Runnable> commands)
            throws ReflectiveOperationException {
        AtomicBoolean gate = PreparedStates.spyRefillField(listener, "draining", AtomicBoolean.class);
        doAnswer(release -> {
                    assertThat(gate.get()).isTrue();
                    commands.remove().run();
                    return release.callRealMethod();
                })
                .doCallRealMethod()
                .when(gate)
                .set(false);
    }

    @Test
    void handsTheOriginalFuturesToTheExecutorForBothInitialAndRefillSubmissions() throws Exception {
        ConcurrentLinkedQueue<Runnable> commands = new ConcurrentLinkedQueue<>();
        ThreadPoolExecutor worker =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
                    @Override
                    public void execute(Runnable command) {
                        commands.add(command);
                        super.execute(command);
                    }
                };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(worker);
        try {
            MultiTaskContext batch = context(2, 1);
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, batch);

            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2);
            assertThat(submitAllWithViews(executor, tasks).results())
                    .extracting(future -> future.get(1, TimeUnit.SECONDS))
                    .containsExactly(1, 2);
            assertThat(commands).hasSize(2);
            assertThat(commands.poll()).isSameAs(tasks.get(0));
            assertThat(commands.poll()).isSameAs(tasks.get(1));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void emptyBatchCompletesWithoutSubmitting() {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(0, 1));
            assertThat(submitAllWithViews(executor, Collections.emptyList()).results())
                    .isEmpty();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void submitsEveryTaskWhenWindowIsLarge() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(3));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 3));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3));

            // A full initial window returns an already completed signal without a refill count.
            assertThat(batch.submitCanceller().isDone()).isTrue();
            assertThat(batch.submitCanceller().get(1, TimeUnit.SECONDS)).isNull();
            assertThat(batch.results())
                    .extracting(f -> f.get(1, TimeUnit.SECONDS))
                    .containsExactly(1, 2, 3);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancellingSubmitterAbandonsRemainingElements() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        CountDownLatch release = new CountDownLatch(1);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 1));
            TaskBatch<Integer> batch = submitAllWithViews(
                    executor,
                    futures(
                            () -> {
                                release.await(2, TimeUnit.SECONDS);
                                return 1;
                            },
                            () -> 2,
                            () -> 3));
            assertThat(batch.submitCanceller().cancel(true)).isTrue();
            release.countDown();
            for (ListenableFuture<Integer> result : batch.results()) {
                try {
                    result.get(2, TimeUnit.SECONDS);
                } catch (ExecutionException | CancellationException ignored) {
                    // Abandoned elements may fail or cancel, but must not remain pending.
                }
                assertThat(result.isDone()).isTrue();
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void ioBatchReportsEveryInitialSubmissionRejection() {
        ListeningExecutorService rejected = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        rejected.shutdownNow();
        SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(rejected, context(3, 2));
        TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3));
        assertThat(batch.results()).hasSize(3);
        for (ListenableFuture<Integer> result : batch.results()) {
            assertThat(result.isDone()).isTrue();
            assertThatThrownBy(result::get)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(RejectedExecutionException.class);
        }
    }

    @Test
    void cancelledElementStopsSlidingWindowAndCancelsLaterElements() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        CountDownLatch release = new CountDownLatch(1);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 1));
            TaskBatch<Integer> batch = submitAllWithViews(
                    executor,
                    futures(
                            () -> {
                                release.await(2, TimeUnit.SECONDS);
                                return 1;
                            },
                            () -> 2,
                            () -> 3));
            assertThat(batch.results().get(1).cancel(true)).isTrue();
            release.countDown();
            assertThat(batch.results().get(0).get(2, TimeUnit.SECONDS)).isEqualTo(1);
            await().atMost(2, TimeUnit.SECONDS).until(batch.results().get(2)::isDone);
            assertThat(batch.results().get(2).isCancelled()).isTrue();
            assertThat(batch.submitCanceller().get(2, TimeUnit.SECONDS)).isEqualTo(0);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancellationAfterRefillHandoffSkipsCallableAndReleasesOnlyItsOwnSlot() throws Exception {
        MultiTaskContext unit = PreparedStates.windowUnit("refill", 1, 4);
        ExecutionExitTracker tracker = ExecutionExitTracker.create(4);
        List<ExecutionRecord> slots =
                List.of(tracker.register(unit), tracker.register(unit), tracker.register(unit), tracker.register(unit));
        AtomicInteger calls = new AtomicInteger();
        List<ExecutionPhaseHintFuture<Integer>> tasks = List.of(
                ExecutionPhaseHintFuture.create(() -> 1, slots.get(0)),
                ExecutionPhaseHintFuture.create(calls::incrementAndGet, slots.get(1)),
                ExecutionPhaseHintFuture.create(() -> 3, slots.get(2)),
                ExecutionPhaseHintFuture.create(() -> 4, slots.get(3)));
        ArrayDeque<Runnable> queued = new ArrayDeque<>();
        SlidingWindowSubmitter<Integer> submitter = new SlidingWindowSubmitter<>(queued::add, unit, tracker, null);
        TaskBatch<Integer> batch = submitAllWithViews(submitter, tasks);

        queued.remove().run();
        assertThat(queued).containsExactly(tasks.get(1));
        assertThat(batch.results().get(1).cancel(true)).isTrue();
        assertThat(slots)
                .extracting(ExecutionRecord::state)
                .containsExactly(
                        ExecutionState.EXITED,
                        ExecutionState.SKIPPED,
                        ExecutionState.UNCLAIMED,
                        ExecutionState.UNCLAIMED);
        assertThat(tracker.unexitedExecutionSummary())
                .containsOnlyKeys("refill")
                .containsEntry("refill", 2);
        assertThat(queued).containsExactly(tasks.get(1), tasks.get(2));

        queued.remove().run();
        assertThat(calls).hasValue(0);
        assertThat(queued).containsExactly(tasks.get(2));
        assertThat(batch.submitCanceller().isDone()).isFalse();
        queued.remove().run();
        assertThat(batch.submitCanceller().get(2, TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(tracker.isDone()).isFalse();
        queued.remove().run();
        assertThat(batch.results().get(2).get(2, TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(batch.results().get(3).get(2, TimeUnit.SECONDS)).isEqualTo(4);
        assertThat(calls).hasValue(0);
        assertThat(slots.get(1).state()).isEqualTo(ExecutionState.SKIPPED);
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void cancelledRefillReturnsCapacityBeforeTheClaimedExecutionExits() throws Exception {
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger replays = new AtomicInteger();
        TransmittableThreadLocal<Boolean> gate = new TransmittableThreadLocal<Boolean>() {
            @Override
            protected void beforeExecute() {
                // Replay follows the execution claim and precedes the mapper's entry checkpoint.
                if (replays.incrementAndGet() == 2) {
                    claimed.countDown();
                    SettleSignallingExecutor.await(release);
                }
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            gate.set(true);
            List<Integer> entered = new CopyOnWriteArrayList<>();
            try (TaskBatch<Integer> batch = fixture.par.submitBatch(
                    Arrays.asList(1, 2, 3),
                    value -> {
                        entered.add(value);
                        return value;
                    },
                    BatchQueueFixture.OPTIONS.parallelism(1).joinPolicy(JoinPolicy.AWAIT_ALL))) {
                List<Runnable> handed = fixture.queue.accepted;
                assertThat(handed).hasSize(1);
                handed.get(0).run();
                assertThat(handed).hasSize(2);
                Future<?> running = worker.submit(handed.get(1));
                try {
                    assertThat(claimed.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(batch.submitCanceller().isDone()).isFalse();
                    assertThat(batch.results().get(1).cancel(false)).isTrue();
                    assertThat(handed).hasSize(3);
                    assertThat(batch.submitCanceller().isDone()).isTrue();
                    assertThat(batch.submitCanceller().get(0, TimeUnit.NANOSECONDS))
                            .isEqualTo(2);
                    handed.get(2).run();
                    assertThat(entered).containsExactly(1, 3);
                    assertThat(batch.results()).allMatch(Future::isDone);
                    assertThat(batch.awaitExecutionExit(Duration.ZERO)).isFalse();
                } finally {
                    release.countDown();
                }
                running.get(5, TimeUnit.SECONDS);
                assertThat(entered).containsExactly(1, 3, 2);
                assertThat(batch.results().get(1).isCancelled()).isTrue();
                assertThat(batch.awaitExecutionExit(Duration.ZERO)).isTrue();
            }
        } finally {
            gate.remove();
            worker.shutdownNow();
        }
    }

    private enum WindowStop {
        INITIAL_REJECTION,
        REFILL_REJECTION,
        CANCELLED_REFILL
    }

    /** Once cleanup reaches the tail, subsequent window slots must not walk the same suffix again. */
    @ParameterizedTest
    @EnumSource(WindowStop.class)
    void aStoppedWindowReleasesTheTailWithoutRepeatedCleanup(WindowStop stop) throws Exception {
        assertWindowCleanup(stop, 0);
    }

    /** Each held sibling returns its slot after the driver has finished settling the suffix. */
    @ParameterizedTest
    @EnumSource(WindowStop.class)
    void lateCompletionsCannotReopenAStoppedWindow(WindowStop stop) throws Exception {
        assertWindowCleanup(stop, 3);
    }

    private static void assertWindowCleanup(WindowStop stop, int held) throws Exception {
        int width = 4;
        int size = 3 * width;
        List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(size);
        ExecutionRecord slot = PreparedStates.trackedSlot("tail");
        ExecutionPhaseHintFuture<Integer> tail = ExecutionPhaseHintFuture.create(() -> size - 1, slot);
        tasks.set(size - 1, tail);
        AtomicBoolean skippedBeforeSettlement = new AtomicBoolean();
        slot.terminal().addListener(() -> skippedBeforeSettlement.set(!tail.isDone()), MoreExecutors.directExecutor());
        if (stop == WindowStop.CANCELLED_REFILL) {
            assertThat(tasks.get(width).cancel(true)).isTrue();
        }

        List<Runnable> pending = new ArrayList<>();
        int rejectedIndex = stop == WindowStop.INITIAL_REJECTION ? held : width;
        AtomicInteger attempts = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            int index = attempts.getAndIncrement();
            if (index < held) {
                pending.add(command);
            } else if (index == rejectedIndex) {
                throw new RejectedExecutionException("full");
            } else {
                command.run();
            }
        }));
        try {
            SlidingWindowSubmitter<Integer> submitter =
                    new SlidingWindowSubmitter<>(workers, PreparedStates.windowUnit("batch", width, size));
            AtomicInteger tailReads = new AtomicInteger();
            List<ExecutionPhaseHintFuture<Integer>> counted = new AbstractList<ExecutionPhaseHintFuture<Integer>>() {
                @Override
                public ExecutionPhaseHintFuture<Integer> get(int index) {
                    if (index == size - 1) {
                        tailReads.incrementAndGet();
                    }
                    return tasks.get(index);
                }

                @Override
                public int size() {
                    return size;
                }
            };
            TaskBatch<Integer> batch = submitter.submitAll(counted, submitter.viewsFor(tasks));

            assertThat(skippedBeforeSettlement).isTrue();
            if (stop == WindowStop.CANCELLED_REFILL) {
                assertThat(tail.isCancelled()).isTrue();
                assertThat(attempts).hasValue(width);
                assertThat(batch.submitCanceller().get(2, TimeUnit.SECONDS)).isEqualTo(0);
            } else {
                assertThatThrownBy(() -> tail.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasRootCauseInstanceOf(RejectedExecutionException.class);
                assertThat(attempts).hasValue(rejectedIndex + 1);
            }
            // One read to claim or skip, and at most one more to settle or cancel.
            assertThat(tailReads.get()).isLessThanOrEqualTo(2);
            assertThat(pending).hasSize(held);
            int readsAfterCleanup = tailReads.get();
            pending.forEach(Runnable::run);
            for (int i = 0; i < held; i++) {
                assertThat(tasks.get(i).get(1, TimeUnit.SECONDS)).isEqualTo(i);
            }
            assertThat(tailReads).hasValue(readsAfterCleanup);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void honorsBatchParallelism() throws Exception {
        /* The initial window hands off exactly parallelism elements, and each completion hands off
         * exactly one more while an unclaimed element remains. The pool only queues its handoffs
         * and the test runs them one at a time on its own thread, so every count below is exact on
         * every schedule. */
        List<Runnable> handedOff = new ArrayList<>();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(handedOff::add));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(4, 2));

            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3, () -> 4));

            assertThat(handedOff).hasSize(2);
            assertThatThrownBy(() -> batch.submitCanceller().get(0, TimeUnit.NANOSECONDS))
                    .isInstanceOf(TimeoutException.class)
                    .hasMessageContaining("waiting for batch submission");
            for (int ran = 0; ran < handedOff.size(); ran++) {
                assertThat(handedOff.size() - ran).isLessThanOrEqualTo(2);
                handedOff.get(ran).run();
                assertThat(handedOff).hasSize(Math.min(ran + 3, 4));
            }
            assertThat(batch.results())
                    .extracting(future -> future.get(1, TimeUnit.SECONDS))
                    .containsExactly(1, 2, 3, 4);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void batchElementRunsOnTheSubmittingThreadWhenTheExecutorIsDirect() throws Exception {
        ListeningExecutorService direct = MoreExecutors.listeningDecorator(MoreExecutors.newDirectExecutorService());
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(direct, context(1, 1));
            Thread submitter = Thread.currentThread();
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> {
                assertThat(Thread.currentThread()).isSameAs(submitter);
                return 7;
            }));
            assertThat(batch.results().get(0).isDone()).isTrue();
            assertThat(batch.results().get(0).get()).isEqualTo(7);
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void directExecutionPublishesCompletionForSlidingWindow() throws Exception {
        ListeningExecutorService direct = MoreExecutors.listeningDecorator(MoreExecutors.newDirectExecutorService());
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(direct, context(2, 1));

            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2));

            assertThat(batch.results()).allMatch(Future::isDone);
            assertThat(batch.submitCanceller().isDone()).isTrue();
            assertThat(batch.results())
                    .extracting(future -> future.get(1, TimeUnit.SECONDS))
                    .containsExactly(1, 2);
            assertThat(batch.submitCanceller().get(1, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            direct.shutdownNow();
        }
    }

    @Test
    void failedDirectExecutionStillAdvancesSlidingWindow() throws Exception {
        ListeningExecutorService direct = MoreExecutors.listeningDecorator(MoreExecutors.newDirectExecutorService());
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(direct, context(2, 1));

            TaskBatch<Integer> batch = submitAllWithViews(
                    executor,
                    futures(
                            () -> {
                                throw new IllegalStateException("expected failure");
                            },
                            () -> 2));

            assertThatThrownBy(() -> batch.results().get(0).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(batch.results().get(1).get(1, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(batch.submitCanceller().get(1, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            direct.shutdownNow();
        }
    }

    /**
     * The default: a rejected element fails and its execution never runs.
     */
    @Test
    void rejectedElementFailsWithoutRunningItsExecutionByDefault() throws Exception {
        ListeningExecutorService rejected = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        rejected.shutdownNow();
        AtomicBoolean executionRan = new AtomicBoolean();
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(rejected, context(1, 1));

            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> {
                executionRan.set(true);
                return 7;
            }));

            assertThatThrownBy(() -> batch.results().get(0).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class);
            TerminationAssertions.assertSubmissionFailure(batch.results().get(0).termination());
            assertThat(executionRan).isFalse();
        } finally {
        }
    }

    @Test
    void slidingWindowRejectionReportsSubmissionFailureAndKeepsTheOriginalCause() throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService firstThenReject = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                if (submissions.getAndIncrement() == 0) command.run();
                else throw new RejectedExecutionException("full");
            }
        };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(firstThenReject);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 1));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2));

            assertThat(batch.results().get(0).get(1, TimeUnit.SECONDS)).isEqualTo(1);
            assertThatThrownBy(() -> batch.results().get(1).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(RejectedExecutionException.class);
            TerminationAssertions.assertSubmissionFailure(batch.results().get(1).termination());
            assertThatThrownBy(() -> batch.submitCanceller().get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(RejectedExecutionException.class);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * A task already terminal when the initial window reaches it — cancelled by the deadline
     * cascade before submission, so its execution runs zero times — must not be handed to the worker
     * pool at all: the handoff is pure waste. Its completion listener still publishes, so the
     * window accounting is unchanged.
     */
    @Test
    void preCancelledInitialWindowTasksAreNotHandedToThePool() {
        AtomicInteger handoffs = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            handoffs.incrementAndGet();
            command.run();
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 3));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2, () -> 3);
            tasks.forEach(task -> task.cancel(true));

            TaskBatch<Integer> batch = submitAllWithViews(executor, tasks);

            assertThat(handoffs).hasValue(0);
            assertThat(batch.results()).allMatch(ListenableFuture::isCancelled);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * Skipping a terminal element's handoff must not starve its live window siblings: the
     * cancelled element still publishes its completion, and the live element runs normally.
     */
    @Test
    void preCancelledWindowElementDoesNotDisturbLiveSiblings() throws Exception {
        AtomicInteger handoffs = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            handoffs.incrementAndGet();
            command.run();
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 2));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2);
            tasks.get(0).cancel(true);

            TaskBatch<Integer> batch = submitAllWithViews(executor, tasks);

            assertThat(batch.results().get(0).isCancelled()).isTrue();
            assertThat(batch.results().get(1).get(1, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(handoffs).hasValue(1);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * During a token commit the remaining views can still be live until the cancellation cascade
     * reaches them. Leave the token unbound to hold that interval through the next initial claim.
     */
    @Test
    void aCommittedTokenStopsTheInitialWindowBeforeTheCascadeReachesTheViews() throws Exception {
        MultiTaskContext unit = PreparedStates.windowUnit("batch", 3, 3);
        AtomicInteger handoffs = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            if (handoffs.incrementAndGet() > 1) {
                throw new RejectedExecutionException("handoff after cancellation");
            }
            command.run();
            unit.cancellationToken().cancelFromCaller();
        }));
        try {
            SlidingWindowSubmitter<Integer> submitter = new SlidingWindowSubmitter<>(workers, unit);
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2, () -> 3);

            TaskBatch<Integer> batch = submitAllWithViews(submitter, tasks);

            assertThat(handoffs).hasValue(1);
            assertThat(batch.results().get(0).get(1, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(batch.results().get(1).isCancelled()).isTrue();
            assertThat(batch.results().get(2).isCancelled()).isTrue();
            TerminationAssertions.assertCancelled(
                    batch.results().get(2).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThat(batch.submitCanceller().isDone()).isTrue();
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * L7 alignment: a handoff that throws an {@code Error} — a broken executor, or one failing
     * while enqueuing — must fail the batch like a rejection. Catching only {@code RuntimeException}
     * let the error escape {@code submitAll}, orphaning the in-flight window and leaving every
     * not-yet-submitted element pending forever.
     */
    @Test
    void initialWindowHandoffErrorFailsEveryElementAsSubmissionFailure() {
        ExecutorService brokenAtHandoff = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                throw new AssertionError("handoff broken");
            }
        };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(brokenAtHandoff);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 2));

            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3));

            assertThat(batch.results()).hasSize(3);
            for (int i = 0; i < 3; i++) {
                int index = i;
                TerminationAssertions.assertSubmissionFailure(
                        batch.results().get(index).termination());
                assertThatThrownBy(() -> batch.results().get(index).get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(SubmissionException.class)
                        .hasRootCauseInstanceOf(AssertionError.class);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * R6: the initial window's handoff-{@code Error} SEVERE diagnostic runs after the
     * shared-verdict failure of the remaining elements, so a logging handler that throws would
     * otherwise escape {@code submitAll} with the logging failure instead of returning the batch.
     * The terminal publication must not depend on diagnostic success (extension contract L7). The
     * clean handler is the control: identical result path, and the SEVERE diagnostic is still
     * published with the class of the handoff {@code Error}.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initialWindowHandoffErrorSurvivesABrokenLogHandler(boolean brokenHandler) throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            throw new AssertionError("handoff broken");
        }));
        Logger submitterLogger = Logger.getLogger(SlidingWindowSubmitter.class.getName());
        List<LogRecord> captured = Collections.synchronizedList(new ArrayList<>());
        Handler handler = boomOnHandoffError(brokenHandler, captured);
        submitterLogger.addHandler(handler);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 2));

            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3));

            assertThat(batch.results()).hasSize(3);
            for (int i = 0; i < 3; i++) {
                int index = i;
                TerminationAssertions.assertSubmissionFailure(
                        batch.results().get(index).termination());
                assertThatThrownBy(() -> batch.results().get(index).get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(SubmissionException.class)
                        .hasRootCauseInstanceOf(AssertionError.class);
            }
            assertThat(batch.awaitExecutionExit(Duration.ofSeconds(2))).isTrue();
            assertThat(captured).anySatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.SEVERE);
                assertThat(record.getThrown()).isNull();
                assertThat(record.getMessage()).endsWith(AssertionError.class.getName());
                assertThat(record.getMessage()).contains("the initial window");
            });
        } finally {
            submitterLogger.removeHandler(handler);
            workers.shutdownNow();
        }
    }

    /** Same contract past the initial window: the refill fails the remaining elements. */
    @Test
    void slidingWindowHandoffErrorFailsTheElementAsSubmissionFailure() throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService firstThenError = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                if (submissions.getAndIncrement() == 0) command.run();
                else throw new AssertionError("handoff broken");
            }
        };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(firstThenError);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 1));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2));

            assertThat(batch.results().get(0).get(1, TimeUnit.SECONDS)).isEqualTo(1);
            assertThatThrownBy(() -> batch.results().get(1).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(AssertionError.class);
            TerminationAssertions.assertSubmissionFailure(batch.results().get(1).termination());
            assertThatThrownBy(() -> batch.submitCanceller().get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * R6 one phase later: the refill loop's handoff-{@code Error} diagnostic runs after the
     * abandoned elements are settled, on the completing thread. A JUL handler that throws
     * must not strand those elements or replace the submission future's cause with the logging
     * failure; the batch must converge exactly as with a clean handler, and the SEVERE diagnostic
     * still identifies the class of the handoff {@code Error}.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void slidingWindowHandoffErrorInTheRefillSurvivesABrokenLogHandler(boolean brokenHandler) throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService firstThenError = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                if (submissions.getAndIncrement() == 0) command.run();
                else throw new AssertionError("handoff broken");
            }
        };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(firstThenError);
        Logger submitterLogger = Logger.getLogger(SlidingWindowSubmitter.class.getName());
        List<LogRecord> captured = Collections.synchronizedList(new ArrayList<>());
        Handler handler = boomOnHandoffError(brokenHandler, captured);
        submitterLogger.addHandler(handler);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 1));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2));

            assertThat(batch.results().get(0).get(1, TimeUnit.SECONDS)).isEqualTo(1);
            assertThatThrownBy(() -> batch.results().get(1).get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(AssertionError.class);
            TerminationAssertions.assertSubmissionFailure(batch.results().get(1).termination());
            assertThatThrownBy(() -> batch.submitCanceller().get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class);
            assertThat(captured).anySatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.SEVERE);
                assertThat(record.getThrown()).isNull();
                assertThat(record.getMessage()).endsWith(AssertionError.class.getName());
                assertThat(record.getMessage()).contains("the sliding-window refill");
            });
        } finally {
            submitterLogger.removeHandler(handler);
            workers.shutdownNow();
        }
    }

    /**
     * An executor handoff {@code Error} settles the affected elements before its diagnostic is
     * logged, so a logging backend that blocks cannot hold them pending. The initial-window case
     * runs {@code submitAll} on a separate thread and reads the prepared views while the handler
     * is held; the refill case hands the refill to a worker thread and reads the batch views.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBlockedLogBackendDoesNotHoldAHandoffErrorUnsettled(boolean inRefill) throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService pool = handoffExecutor(command -> {
            if (inRefill && submissions.getAndIncrement() == 0) {
                Thread worker = new Thread(command);
                worker.setDaemon(true);
                worker.start();
            } else {
                throw new AssertionError("handoff broken");
            }
        });
        Logger submitterLogger = Logger.getLogger(SlidingWindowSubmitter.class.getName());
        CompletableFuture<LogRecord> logging = new CompletableFuture<>();
        CountDownLatch releaseLogging = new CountDownLatch(1);
        Handler blocking = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getMessage() != null && record.getMessage().contains("executor handoff threw an Error")) {
                    logging.complete(record);
                    com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly(releaseLogging);
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        submitterLogger.addHandler(blocking);
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(pool);
        Thread submitting = null;
        try {
            SlidingWindowSubmitter<Integer> executor =
                    new SlidingWindowSubmitter<>(workers, context(2, inRefill ? 1 : 2));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2);
            List<Task<Integer>> views = executor.viewsFor(tasks);
            submitting = new Thread(() -> executor.submitAll(tasks, views));
            submitting.setDaemon(true);
            submitting.start();
            LogRecord diagnostic = logging.get(5, TimeUnit.SECONDS);
            assertThat(diagnostic.getLevel()).isEqualTo(Level.SEVERE);
            assertThat(diagnostic.getThrown()).isNull();
            assertThat(diagnostic.getMessage()).endsWith(AssertionError.class.getName());
            Task<Integer> failed = views.get(inRefill ? 1 : 0);
            assertThatThrownBy(() -> failed.get(2, TimeUnit.SECONDS))
                    .as("the element settles while the diagnostic is still being logged")
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class);
        } finally {
            releaseLogging.countDown();
            submitterLogger.removeHandler(blocking);
            if (submitting != null) submitting.join(5000);
            workers.shutdownNow();
        }
    }

    /**
     * The whole-batch escalation path observes an initial-window handoff {@code Error} like any
     * element failure: {@code valuesOrThrow()} propagates it as an {@code ExecutionException}, and
     * {@code report()} keeps the {@code SubmissionException} with the original {@code Error} as
     * its cause.
     */
    @Test
    void valuesOrThrowAndReportEscalateAnInitialWindowHandoffError() {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            throw new AssertionError("handoff broken");
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 2));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2, () -> 3));

            assertThatThrownBy(batch::valuesOrThrow)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(AssertionError.class);
            TaskBatch.BatchReport report = batch.report();
            assertThat(report.terminationCounts()).containsEntry(TaskTermination.Kind.FAILED, 3);
            assertThat(report.firstException())
                    .isInstanceOf(SubmissionException.class)
                    .hasCauseInstanceOf(AssertionError.class);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * The same escalation path observes a sliding-window handoff {@code Error} with no shape
     * difference, and the batch stays closeable afterward: execution exit tracking settles and
     * the abandoned prepared future releases its user callable.
     */
    @Test
    void valuesOrThrowEscalatesASlidingWindowHandoffError() throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            if (submissions.getAndIncrement() == 0) command.run();
            else throw new AssertionError("handoff broken");
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 1));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2);
            TaskBatch<Integer> batch = submitAllWithViews(executor, tasks);

            assertThatThrownBy(batch::valuesOrThrow)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(AssertionError.class);
            assertThat(batch.awaitExecutionExit(Duration.ofSeconds(2))).isTrue();
            assertThat(tasks).allMatch(ExecutionPhaseHintFuture::callableReleased);
            batch.close();
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * An initial-window handoff {@code Error} abandons every prepared execution: the batch stays
     * closeable, {@code awaitExecutionExit} settles, and no prepared future retains its user
     * callable.
     */
    @Test
    void initialWindowHandoffErrorReleasesPreparedExecutionsAndSettlesTheBatch() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            throw new AssertionError("handoff broken");
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 2));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(() -> 1, () -> 2, () -> 3);
            TaskBatch<Integer> batch = submitAllWithViews(executor, tasks);

            assertThat(batch.awaitExecutionExit(Duration.ofSeconds(2))).isTrue();
            assertThat(tasks).allMatch(ExecutionPhaseHintFuture::callableReleased);
            batch.close();
            assertThat(batch.report().terminationCounts()).containsEntry(TaskTermination.Kind.FAILED, 3);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * L7's "any failure" is literal: {@code execute(Runnable)} declares no checked exceptions, but
     * an executor can still throw one through generics erasure. The batch catch sites cover {@code
     * Throwable}, so even that terminates the batch as a submission failure instead of escaping
     * {@code submitAll}.
     */
    @Test
    void sneakyCheckedHandoffFailureFailsEveryElementAsSubmissionFailure() {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            sneakyThrow(new IOException("sneaky handoff"));
        }));
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 2));
            TaskBatch<Integer> batch = submitAllWithViews(executor, futures(() -> 1, () -> 2));

            assertThatThrownBy(batch::valuesOrThrow)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SubmissionException.class)
                    .hasRootCauseInstanceOf(IOException.class);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void rejectionClaimsTheSuffixBeforeAListenerCanCancelIt() {
        RejectedExecutionException rejection = new RejectedExecutionException("refused");
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            throw rejection;
        }));
        try {
            List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(2);
            // A fail-fast listener can cancel the next future while the first one settles.
            tasks.get(0).addListener(() -> tasks.get(1).cancel(true), MoreExecutors.directExecutor());
            SlidingWindowSubmitter<Integer> submitter =
                    new SlidingWindowSubmitter<>(workers, PreparedStates.windowUnit("batch", 1, 2));
            TaskBatch<Integer> batch = submitAllWithViews(submitter, tasks);

            assertThat(tasks.get(1).isCancelled()).isTrue();
            TaskFuture<Integer> sibling = batch.results().get(1);
            TerminationAssertions.assertSubmissionFailure(sibling.termination());
            assertThat(sibling.failure())
                    .isInstanceOf(SubmissionException.class)
                    .hasCause(rejection);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancellingSubmissionReportsAListenerFailureAndSettlesTheUnclaimedSuffix() {
        AssertionError listenerError = new AssertionError("cancelled refill listener");
        List<Runnable> queued = new ArrayList<>();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(queued::add));
        Logger logger = Logger.getLogger(SlidingWindowSubmitter.class.getName());
        List<LogRecord> captured = new ArrayList<>();
        Handler handler = boomOnHandoffError(false, captured);
        logger.addHandler(handler);
        try {
            SlidingWindowSubmitter<Integer> submitter =
                    new SlidingWindowSubmitter<>(workers, PreparedStates.windowUnit("batch", 1, 3));
            TaskBatch<Integer> batch = submitAllWithViews(submitter, PreparedStates.indexFutures(3));
            batch.results()
                    .get(1)
                    .addListener(
                            () -> {
                                throw listenerError;
                            },
                            MoreExecutors.directExecutor());

            assertThat(batch.submitCanceller().cancel(true)).isTrue();
            assertThat(queued).hasSize(1);
            for (int i = 1; i < 3; i++) {
                TaskFuture<Integer> result = batch.results().get(i);
                assertThat(result.isDone()).isTrue();
                TerminationAssertions.assertSubmissionFailure(result.termination());
                assertThat(result.failure())
                        .isInstanceOf(SubmissionException.class)
                        .hasCauseInstanceOf(InterruptedException.class);
            }
            assertThat(captured).anySatisfy(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.SEVERE);
                assertThat(record.getThrown()).isNull();
                assertThat(record.getMessage())
                        .contains("completion listener failed")
                        .endsWith(listenerError.getClass().getName());
            });
            queued.get(0).run();
            assertThat(queued).hasSize(1);
        } finally {
            logger.removeHandler(handler);
            workers.shutdownNow();
        }
    }

    /**
     * The rejected command is itself a future. A listener added by the executor can throw after
     * that future completes, before the driver settles the rest of the batch and its signal.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void listenerErrorDuringRejectionCannotStrandTheBatch(int accepted) throws Exception {
        RejectedExecutionException rejection = new RejectedExecutionException("refused");
        AssertionError listenerError = new AssertionError("listener failed");
        AtomicInteger attempts = new AtomicInteger();
        List<Runnable> handedOff = new ArrayList<>();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            if (attempts.getAndIncrement() < accepted) {
                handedOff.add(command);
                return;
            }
            ((ListenableFuture<?>) command)
                    .addListener(
                            () -> {
                                throw listenerError;
                            },
                            MoreExecutors.directExecutor());
            throw rejection;
        }));
        List<ExecutionPhaseHintFuture<Integer>> tasks = PreparedStates.indexFutures(3);

        // All callbacks run on this thread. Capture the state before a broken backend throws.
        class ListenerLog extends Handler {
            @Nullable
            ListenableFuture<?> signal;

            final List<LogRecord> reports = new ArrayList<>();
            boolean allSettled;

            @Override
            public void publish(LogRecord record) {
                if (record.getMessage().contains("completion listener failed")) {
                    reports.add(record);
                    allSettled = tasks.stream().allMatch(ListenableFuture::isDone)
                            && (accepted == 0 || (signal != null && signal.isDone()));
                    throw new AssertionError("logging failed");
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        }
        Logger logger = Logger.getLogger(SlidingWindowSubmitter.class.getName());
        ListenerLog handler = new ListenerLog();
        logger.addHandler(handler);
        try {
            SlidingWindowSubmitter<Integer> submitter =
                    new SlidingWindowSubmitter<>(workers, PreparedStates.windowUnit("batch", 1, 3));
            TaskBatch<Integer> batch = submitAllWithViews(submitter, tasks);
            handler.signal = batch.submitCanceller();

            // Run after the caller has the batch, forcing the refill through its completion listener.
            for (int i = 0; i < accepted; i++) {
                handedOff.get(i).run();
                assertThat(batch.results().get(i).get(1, TimeUnit.SECONDS)).isEqualTo(i);
            }
            assertThat(attempts).hasValue(accepted + 1);
            assertThat(batch.submitCanceller().isDone()).isTrue();
            if (accepted == 0) {
                assertThat(batch.submitCanceller().get(1, TimeUnit.SECONDS)).isNull();
            } else {
                assertThatThrownBy(() -> batch.submitCanceller().get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCause(rejection);
            }
            for (int i = accepted; i < tasks.size(); i++) {
                TaskFuture<Integer> result = batch.results().get(i);
                assertThat(result.isDone()).isTrue();
                TerminationAssertions.assertSubmissionFailure(result.termination());
                assertThatThrownBy(() -> result.get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(SubmissionException.class)
                        .hasRootCause(rejection);
            }
            assertThat(tasks).allMatch(ExecutionPhaseHintFuture::callableReleased);
            assertThat(handler.reports).singleElement().satisfies(record -> {
                assertThat(record.getLevel()).isEqualTo(Level.SEVERE);
                assertThat(record.getThrown()).isNull();
                assertThat(record.getMessage())
                        .endsWith(listenerError.getClass().getName());
            });
            assertThat(handler.allSettled).isTrue();
        } finally {
            logger.removeHandler(handler);
            workers.shutdownNow();
        }
    }

    @Test
    void aRefillRejectionCannotReplaceTheBatchByThrowingDuringRendering() {
        RejectedExecutionException rejection = unrenderableRejection();
        AtomicInteger attempts = new AtomicInteger();
        ExecutorService pool = handoffExecutor(command -> {
            if (attempts.incrementAndGet() > 1) {
                throw rejection;
            }
            command.run();
        });
        ParId id = ParId.of("worker");
        try (ParRuntime runtime = ParRuntime.builder().register(id, pool).build()) {
            TaskBatchResult<Integer> batch = runtime.par(id)
                    .batch("refill", Duration.ofSeconds(5))
                    .parallelism(1)
                    .map(List.of(1, 2, 3), value -> value)
                    .runAll();

            assertThat(attempts).hasValue(2);
            assertThat(batch.results().get(0).termination().value()).isEqualTo(1);
            for (int i = 1; i < 3; i++) {
                ImmediateResult<Integer> result = batch.results().get(i);
                TerminationAssertions.assertSubmissionFailure(result.termination());
                assertThat(result.throwable()).hasCauseReference(rejection);
            }
            assertThat(batch.executionExitConfirmed()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aWaitingSubmissionReadGetsTheOriginalRejectionWithoutRenderingIt() throws Exception {
        RejectedExecutionException rejection = unrenderableRejection();
        ArrayDeque<Runnable> queued = new ArrayDeque<>();
        AtomicInteger attempts = new AtomicInteger();
        SlidingWindowSubmitter<Integer> window = new SlidingWindowSubmitter<>(
                command -> {
                    if (attempts.incrementAndGet() > 1) {
                        throw rejection;
                    }
                    queued.add(command);
                },
                context(2, 1));
        TaskBatch<Integer> batch = submitAllWithViews(window, futures(() -> 1, () -> 2));
        ListenableFuture<?> submission = batch.submitCanceller();
        FutureTask<Object> read = new FutureTask<>(submission::get);
        Thread waiter = new Thread(read);
        waiter.setDaemon(true);
        waiter.start();
        try {
            await().atMost(5, TimeUnit.SECONDS).until(() -> waiter.getState() == Thread.State.WAITING);
            assertThat(submission.isDone()).isFalse();
            queued.remove().run();
            assertThatThrownBy(() -> read.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ExecutionException.class)
                    .hasRootCause(rejection);
            assertThatThrownBy(() -> submission.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseReference(rejection);
        } finally {
            submission.cancel(true);
            waiter.join(5000);
        }
        assertThat(waiter.isAlive()).isFalse();
    }

    private static RejectedExecutionException unrenderableRejection() {
        return new RejectedExecutionException("quota") {
            @Override
            public String toString() {
                throw new AssertionError("rendered rejection");
            }
        };
    }

    /** A checked failure can refuse to render while the driver is still settling its signal. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void checkedHandoffFailureSettlesWithoutRenderingTheCause(int accepted) throws Exception {
        IOException failure = new IOException("cannot submit") {
            @Override
            public String toString() {
                throw new AssertionError("rendered executor failure");
            }
        };
        AtomicInteger attempts = new AtomicInteger();
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(handoffExecutor(command -> {
            if (attempts.getAndIncrement() == accepted) {
                sneakyThrow(failure);
            }
            command.run();
        }));
        try {
            SlidingWindowSubmitter<Integer> submitter = new SlidingWindowSubmitter<>(workers, context(3, 1));
            TaskBatch<Integer> batch = submitAllWithViews(submitter, futures(() -> 1, () -> 2, () -> 3));

            assertThat(attempts).hasValue(accepted + 1);
            if (accepted == 0) {
                assertThat(batch.submitCanceller().get(1, TimeUnit.SECONDS)).isNull();
            } else {
                assertThat(batch.results().get(0).get(1, TimeUnit.SECONDS)).isEqualTo(1);
                assertThatThrownBy(() -> batch.submitCanceller().get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasRootCause(failure);
            }
            for (int i = accepted; i < 3; i++) {
                ListenableFuture<Integer> result = batch.results().get(i);
                assertThatThrownBy(() -> result.get(1, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(SubmissionException.class)
                        .hasRootCause(failure);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * The handoff window: the worker executor blocks inside the second {@code execute} until the
     * cancellation lands, so the submitter loop (running the claimed task and handing it off)
     * races the cancellation callback (abandoning the elements still unsubmitted). The claimed
     * element must stay consistent: once handed to the executor it can only be cancelled through
     * its own future, so its callable runs and the caller sees the real result — never
     * SUBMISSION_REJECTED for a task that ran. Only genuinely unsubmitted elements are abandoned.
     */
    @Test
    void cancelDuringHandoffKeepsClaimedElementConsistent() throws Exception {
        CountDownLatch secondExecuteEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        AtomicInteger ranValues = new AtomicInteger();
        ExecutorService backing = Executors.newSingleThreadExecutor();
        ExecutorService blocking = new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
                backing.shutdown();
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return backing.shutdownNow();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return backing.awaitTermination(timeout, unit);
            }

            @Override
            public void execute(Runnable command) {
                // The execution runs on the pool's own thread; the second handoff parks that worker
                // thread inside execute, leaving the calling thread free to cancel mid-handoff.
                backing.execute(() -> {
                    if (executions.incrementAndGet() >= 2) {
                        secondExecuteEntered.countDown();
                        try {
                            release.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    command.run();
                });
            }
        };
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(blocking);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(3, 1));
            TaskBatch<Integer> batch = submitAllWithViews(
                    executor,
                    futures(
                            () -> 1,
                            () -> {
                                ranValues.addAndGet(2);
                                return 2;
                            },
                            () -> {
                                ranValues.addAndGet(3);
                                return 3;
                            }));

            assertThat(secondExecuteEntered.await(5, TimeUnit.SECONDS)).isTrue();
            batch.submitCanceller().cancel(true);
            release.countDown();

            // The claimed element ran and its caller sees the real result, not a submission failure.
            assertThat(batch.results().get(1).get(2, TimeUnit.SECONDS)).isEqualTo(2);
            TerminationAssertions.assertSuccess(batch.results().get(1).termination());
            // The unclaimed element was abandoned without ever entering user code.
            TerminationAssertions.assertSubmissionFailure(batch.results().get(2).termination());
            assertThat(ranValues.get()).isEqualTo(2);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * The claim-before-completion-check ordering is what keeps the cancellation callback from
     * abandoning an index the submission loop already accepted: {@code nextIndex} is claimed
     * atomically before any post-claim check, so the callback abandons only strictly later
     * elements and the claimer itself disposes of the claimed index. The vulnerable window is
     * nanoseconds wide and cannot be gated deterministically, so this test hammers it: many rounds
     * of submit + cancel at staggered moments, asserting the one observable corruption the race
     * produced — a task execution that ran while its element was already abandoned (user code ran,
     * the caller reads "never submitted"). On the fixed code the invariant holds by construction;
     * if the claim ever moves back below the completion check, staggered rounds make the corruption
     * possible again.
     */
    @Test
    void repeatedSubmitAndCancelNeverReportsARanTaskAsUnsubmitted() throws Exception {
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());
        try {
            for (int round = 0; round < 100; round++) {
                AtomicInteger ran0 = new AtomicInteger();
                AtomicInteger ran1 = new AtomicInteger();
                SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 1));
                TaskBatch<Integer> batch = submitAllWithViews(
                        executor,
                        futures(
                                () -> {
                                    ran0.incrementAndGet();
                                    return 1;
                                },
                                () -> {
                                    ran1.incrementAndGet();
                                    return 2;
                                }));

                // Stagger the cancellation across the phases of a claim-and-handoff: before a
                // completion claims the next index, while a claim is in flight, right around the
                // moment it hands the freed slot off, and after the handoff completed.
                switch (round % 5) {
                    case 1:
                        Thread.sleep(1L);
                        break;
                    case 2:
                        Thread.sleep(2L);
                        break;
                    case 3:
                        Thread.sleep(5L);
                        break;
                    case 4:
                        Thread.sleep(10L);
                        break;
                    default:
                        Thread.sleep(1L);
                }
                batch.submitCanceller().cancel(true);

                await().atMost(5, TimeUnit.SECONDS)
                        .until(() -> batch.results().get(0).isDone()
                                && batch.results().get(1).isDone());

                // The invariant: an execution that entered user code is reported as a real success,
                // never as an abandoned element; an abandoned element never entered user code.
                TaskTermination<?> termination0 = batch.results().get(0).termination();
                TaskTermination<?> termination1 = batch.results().get(1).termination();
                assertThat(termination0 != null && termination0.kind() == TaskTermination.Kind.SUCCESS)
                        .as("round %s element 0", round)
                        .isEqualTo(ran0.get() == 1);
                assertThat(termination1 != null && termination1.kind() == TaskTermination.Kind.SUCCESS)
                        .as("round %s element 1", round)
                        .isEqualTo(ran1.get() == 1);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancelledQueuedTaskIsTheSameObjectThePoolPurgeRemoves() throws Exception {
        // Regression for the old completion-service wrapper: cancelling the future returned to the
        // caller must be visible on the exact runnable held by the worker pool's queue, so
        // ThreadPoolExecutor.purge can release it.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        ListeningExecutorService workers = MoreExecutors.listeningDecorator(pool);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        try {
            SlidingWindowSubmitter<Integer> executor = new SlidingWindowSubmitter<>(workers, context(2, 2));
            List<ExecutionPhaseHintFuture<Integer>> tasks = futures(
                    () -> {
                        workerStarted.countDown();
                        releaseWorker.await();
                        return 1;
                    },
                    () -> 2);
            TaskBatch<Integer> batch = submitAllWithViews(executor, tasks);
            assertThat(batch.results()).hasSize(2);
            assertThat(workerStarted.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(pool.getQueue()).containsExactly((Runnable) tasks.get(1));
            assertThat(tasks.get(1).cancel(false)).isTrue();

            pool.purge();
            assertThat(pool.getQueue()).isEmpty();
        } finally {
            releaseWorker.countDown();
            workers.shutdownNow();
        }
    }

    @SafeVarargs
    private static List<ExecutionPhaseHintFuture<Integer>> futures(Callable<Integer>... tasks) {
        return Arrays.stream(tasks)
                .map(task -> ExecutionPhaseHintFuture.create(task))
                .collect(Collectors.toList());
    }

    /**
     * Models the R6 fault: capture every record, and when asked to break, throw from {@code
     * publish} exactly on the SEVERE handoff-Error diagnostic. Other records pass through so
     * unrelated logging cannot disturb the test.
     */
    private static Handler boomOnHandoffError(boolean broken, List<LogRecord> captured) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                captured.add(record);
                if (broken
                        && record.getMessage() != null
                        && record.getMessage().contains("executor handoff threw an Error")) {
                    throw new IllegalStateException("handler boom");
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }

    /** An executor service whose {@code execute()} delegates to the given handoff. */
    private static ExecutorService handoffExecutor(Consumer<Runnable> handoff) {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return shutdown;
            }

            @Override
            public void execute(Runnable command) {
                handoff.accept(command);
            }
        };
    }

    /** Throws a checked throwable past {@code execute()}'s unchecked signature, the way a hostile executor can. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    private static MultiTaskContext context(int tasks, int parallelism) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout("batch", Duration.ofSeconds(30))
                        .parallelism(parallelism)
                        .spec(),
                tasks));
    }
}

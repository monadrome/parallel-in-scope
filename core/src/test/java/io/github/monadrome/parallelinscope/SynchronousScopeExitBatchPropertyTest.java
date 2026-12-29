package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.CANCELLED_BY_CALLER;
import static io.github.monadrome.parallelinscope.CancellationReason.Kind.QUORUM_REACHED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import com.google.common.collect.Collections2;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ForwardingListenableFuture.SimpleForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.BatchDeclarationFixture.Input;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Properties of {@code design/synchronous-scope-exit.md}. */
class SynchronousScopeExitBatchPropertyTest {
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(BatchDeclarationFixture.Terminal.class)
    void referencesAreTakenAtAdmissionAndSurviveSourceMutationAtHandoff(BatchDeclarationFixture.Terminal terminal) {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            // A linked list makes any accidental indexed traversal observable.
            @SuppressWarnings("JdkObsolete")
            class Sequential extends LinkedList<Object> {
                int indexedReads;

                @Override
                public Object get(int index) {
                    indexedReads++;
                    return super.get(index);
                }
            }
            Sequential sequential = new Sequential();
            for (Collection<Object> source : Arrays.asList(sequential, new LinkedHashSet<Object>())) {
                fixture.handoffs = 0;
                Object repeated = new Object();
                source.addAll(ImmutableList.of(new Object(), repeated, new Object()));
                Supplier<List<Object>> run = terminal.declare(
                        fixture.par,
                        fixture.par
                                .batch("copy", BatchDeclarationFixture.LIMIT)
                                .parallelism(1)
                                .map(source, value -> value),
                        source instanceof List ? 4 : 3);
                source.remove(source.iterator().next());
                source.add(new Object());
                source.add(repeated);
                List<Object> expected = new ArrayList<>(source);
                fixture.firstHandoff = source::clear;
                List<Object> actual = run.get();
                assertTrue(source.isEmpty());
                assertEquals(expected.size(), actual.size());
                for (int i = 0; i < expected.size(); i++) {
                    assertSame(expected.get(i), actual.get(i));
                }
                assertEquals(0, sequential.indexedReads);
            }
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(BatchDeclarationFixture.Terminal.class)
    void copyingConsumesBudgetButDeclarationAndInitialChecksDoNot(BatchDeclarationFixture.Terminal terminal) {
        try (BatchDeclarationFixture fixture = new BatchDeclarationFixture()) {
            for (long elapsed : new long[] {0, 9, 10, 11}) {
                Input input = new Input(1, BatchDeclarationFixture.INPUT);
                AtomicInteger entered = new AtomicInteger();
                Supplier<List<Integer>> run = terminal.declare(
                        fixture.par,
                        fixture.par.batch("copy", BatchDeclarationFixture.LIMIT).map(input, i -> {
                            entered.incrementAndGet();
                            return i;
                        }),
                        3);
                fixture.clock.advance(BatchDeclarationFixture.LIMIT);
                input.onRead = () -> fixture.clock.advance(BatchDeclarationFixture.LIMIT);
                input.onCopy = () -> fixture.clock.advance(Duration.ofSeconds(elapsed));
                if (elapsed < BatchDeclarationFixture.LIMIT.toSeconds()) {
                    assertEquals(BatchDeclarationFixture.INPUT, run.get(), "copy seconds=" + elapsed);
                    assertEquals(BatchDeclarationFixture.INPUT.size(), entered.get());
                } else {
                    assertThrows(java.util.concurrent.CancellationException.class, run::get, "copy seconds=" + elapsed);
                    assertEquals(0, entered.get());
                }
            }
        }
    }

    private static final ParId ID = ParId.of("worker");
    private static final Duration LIMIT = Duration.ofSeconds(20);

    private static final class Blocked {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final SettableFuture<Void> stop = SettableFuture.create();

        int hold() {
            entered.countDown();
            try {
                if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                    throw new AssertionError("execution was not released");
                }
                return 1;
            } finally {
                exited.countDown();
            }
        }

        Runnable run(Par par, BatchExitTerminal terminal, Duration grace) {
            BatchStart start = par.batch("blocked", LIMIT).cancelOn(stop).closeGrace(grace);
            if (terminal == BatchExitTerminal.RACE) {
                BatchRaceResult<Integer> result = start.map(ImmutableList.of(0, 1), index -> {
                            if (index == 0) {
                                return hold();
                            }
                            if (!Uninterruptibles.awaitUninterruptibly(entered, 5, TimeUnit.SECONDS)) {
                                throw new AssertionError("loser did not enter");
                            }
                            return 7;
                        })
                        .raceK(1);
                return () -> {
                    assertEquals(Collections.singletonList(7), result.winnerValuesOrThrow());
                    TerminationAssertions.assertCancelled(
                            result.results().get(0).termination(), QUORUM_REACHED);
                    checkExit(
                            grace,
                            result.executionExitConfirmed(),
                            result.unexitedExecutions(),
                            result.completions().get(0));
                };
            }
            if (terminal == BatchExitTerminal.COMBINE) {
                BatchCombinedResult<Integer, Integer> result = start.map(Collections.singleton(0), i -> i)
                        .combine(par, values -> hold())
                        .runAll();
                return () -> {
                    TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
                    assertEquals(
                            Collections.singletonList(0), result.batchResult().valuesOrThrow());
                    checkExit(grace, result.executionExitConfirmed(), result.unexitedExecutions(), result.terminal());
                };
            }
            TaskBatchResult<Integer> result =
                    start.map(Collections.singleton(0), i -> hold()).runAll();
            return () -> {
                TerminationAssertions.assertScopeCancelled(result.termination(), CANCELLED_BY_CALLER);
                checkExit(
                        grace,
                        result.executionExitConfirmed(),
                        result.unexitedExecutions(),
                        result.completions().get(0));
            };
        }

        private static void checkExit(
                Duration grace,
                boolean confirmed,
                Map<String, Integer> outstanding,
                @Nullable TaskExitObservation<Integer> observation) {
            if (grace.isZero()) {
                assertFalse(confirmed);
                assertEquals(Collections.singletonMap("blocked", 1), outstanding);
                assertNull(observation);
            } else {
                assertTrue(confirmed);
                assertTrue(outstanding.isEmpty());
                assertNotNull(observation);
            }
        }
    }

    @Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(BatchExitTerminal.class)
    void lateExecutionExitCannotRepairTheZeroGraceSnapshot(BatchExitTerminal terminal) throws Exception {
        checkBlocked(terminal, Duration.ZERO);
    }

    @Timeout(value = 40, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ParameterizedTest
    @EnumSource(BatchExitTerminal.class)
    void anInterruptAtCleanupStillAllowsExecutionAndPublicationToDrain(BatchExitTerminal terminal) throws Exception {
        checkBlocked(terminal, Duration.ofSeconds(10));
    }

    private static final class ExitWaitProbe {
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch retried = new CountDownLatch(1);
        private boolean installed;
        // The controller reads these only after the caller's Future.get.
        private long retryNanos;
        private boolean confirmed;

        AutoCloseable observe() {
            return mockStatic(ExecutionExitTracker.class, call -> {
                if (installed
                        || !call.getMethod().getName().equals("awaitSettledUninterruptibly")
                        || !"execution-exit signal".equals(call.getArgument(3))) {
                    return call.callRealMethod();
                }
                // Only wrap this wait. A later observation wait cannot count as an exit retry.
                installed = true;
                ListenableFuture<@Nullable Void> exit = call.getArgument(0);
                confirmed = ExecutionExitTracker.awaitSettledUninterruptibly(
                        watch(exit), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                return confirmed;
            });
        }

        private ListenableFuture<@Nullable Void> watch(ListenableFuture<@Nullable Void> exit) {
            return new SimpleForwardingListenableFuture<@Nullable Void>(exit) {
                private boolean interrupted;

                @Override
                public @Nullable Void get(long timeout, TimeUnit unit)
                        throws InterruptedException, ExecutionException, TimeoutException {
                    if (interrupted && !isDone() && retried.getCount() != 0) {
                        retryNanos = unit.toNanos(timeout);
                        retried.countDown();
                    }
                    waiting.countDown();
                    try {
                        return super.get(timeout, unit);
                    } catch (InterruptedException observed) {
                        interrupted = true;
                        throw observed;
                    }
                }
            };
        }
    }

    private static void checkBlocked(BatchExitTerminal terminal, Duration grace) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Blocked blocked = new Blocked();
        CompletableFuture<Thread> owner = new CompletableFuture<>();
        CompletableFuture<Integer> cleanup = new CompletableFuture<>();
        ExitWaitProbe probe = new ExitWaitProbe();
        try (ParRuntime runtime = ParRuntime.builder().register(ID, workers).build()) {
            Future<Runnable> finished = caller.submit(() -> {
                owner.complete(Thread.currentThread());
                try (AutoCloseable ignored =
                        grace.isZero() ? PreparedStates.sampleAdmissionAtCleanup(runtime, cleanup) : probe.observe()) {
                    Runnable assertions = blocked.run(runtime.par(ID), terminal, grace);
                    assertEquals(!grace.isZero(), Thread.currentThread().isInterrupted());
                    return assertions;
                } finally {
                    Thread.interrupted();
                }
            });
            assertTrue(blocked.entered.await(5, TimeUnit.SECONDS));
            if (terminal != BatchExitTerminal.RACE) {
                assertTrue(blocked.stop.set(null));
            }
            if (grace.isZero()) {
                cleanup.get(5, TimeUnit.SECONDS);
            } else {
                assertTrue(probe.waiting.await(5, TimeUnit.SECONDS));
                owner.get(5, TimeUnit.SECONDS).interrupt();
                assertTrue(probe.retried.await(5, TimeUnit.SECONDS));
                assertEquals(1, blocked.exited.getCount());
                blocked.release.countDown();
            }
            Runnable verifyFrozen = finished.get(5, TimeUnit.SECONDS);
            if (grace.isZero()) {
                assertEquals(1, blocked.exited.getCount());
            } else {
                assertTrue(probe.retryNanos > 0, "the retry needs a positive remaining budget");
                assertTrue(probe.confirmed, "the exit wait must succeed before the observation wait");
            }
            verifyFrozen.run();
            blocked.release.countDown();
            assertTrue(blocked.exited.await(5, TimeUnit.SECONDS));
            runtime.close();
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
            verifyFrozen.run();
        } finally {
            blocked.release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @Test
    void theInitialQueueUsesTheCopiedLengthEvenWhenTheEstimateWasZero() throws Exception {
        try (BatchQueueFixture fixture = new BatchQueueFixture()) {
            for (int estimate : new int[] {0, 1, 5, 8}) {
                for (int width : new int[] {1, 3, 5, Integer.MAX_VALUE}) {
                    String input = "estimate=" + estimate + ", width=" + width;
                    fixture.queue.reset();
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
                            return BatchQueueFixture.INPUT.iterator();
                        }
                    };
                    TaskBatch<Integer> batch =
                            fixture.par.submitBatch(source, i -> i, BatchQueueFixture.OPTIONS.parallelism(width));
                    assertEquals(Math.min(BatchQueueFixture.INPUT.size(), width), fixture.queue.accepted.size(), input);
                    for (int index : BatchQueueFixture.INPUT) {
                        fixture.queue.accepted.get(index).run();
                    }
                    assertTrue(batch.awaitExecutionExit(Duration.ZERO), input);
                    assertEquals(BatchQueueFixture.INPUT, batch.finish().valuesOrThrow(), input);
                }
            }
        }
    }

    private static final ImmutableList<Integer> INDICES = ImmutableList.of(0, 1, 2);

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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
                    TaskExitObservation<Integer> extra = TaskExitObservation.snapshot(
                            "batch", null, size, 1, 2, 3, TaskTermination.success(size), size, null);
                    assertThrows(UnsupportedOperationException.class, () -> actual.add(extra), input);
                    if (size > 0) {
                        assertThrows(UnsupportedOperationException.class, actual::clear, input);
                    }
                }
            }
        }
    }

    enum Terminal {
        ALL,
        COMBINE,
        RACE
    }

    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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
}

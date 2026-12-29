package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.ClosingFuture;
import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableScheduledFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Adopted group members: caller-supplied futures owned by the group from {@code runAll()}, cancelled
 * through its token tree, and mirrored into frozen member results. Resource lifetime remains with
 * the source's own pipeline or the value's recipient.
 */
class TaskGroupAdoptedFutureTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final TaskKey<String> FIRST = TaskKey.named("first");
    private static final TaskKey<String> SECOND = TaskKey.named("second");
    private static final TaskKey<String> FAILING = TaskKey.named("failing");
    private static final TaskKey<String> TERMINAL = TaskKey.named("terminal");

    private final List<ParRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> pools = new ArrayList<>();

    @AfterEach
    void shutDown() {
        for (ParRuntime runtime : runtimes) {
            runtime.close();
        }
        for (ExecutorService pool : pools) {
            pool.shutdownNow();
        }
    }

    private ExecutorService pool(int threads) {
        ExecutorService pool =
                new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(64));
        pools.add(pool);
        return pool;
    }

    private ParRuntime runtime(ExecutorService io) {
        ParRuntime runtime = ParRuntime.builder().register(ParId.of("io"), io).build();
        runtimes.add(runtime);
        return runtime;
    }

    private static Par io(ParRuntime runtime) {
        return runtime.par(ParId.of("io"));
    }

    /** Creates a caller-owned scheduler that is shut down after each test. */
    private ListeningScheduledExecutorService scheduledPool() {
        ListeningScheduledExecutorService pool =
                MoreExecutors.listeningDecorator(Executors.newSingleThreadScheduledExecutor());
        pools.add(pool);
        return pool;
    }

    /** A closeable value whose lifecycle is not owned by the group. */
    static final class CloseableValue implements AutoCloseable {
        final AtomicInteger closes = new AtomicInteger();

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    /** A source that records whether the cancellation it received interrupted it. */
    static final class RecordingFuture<T> extends AbstractFuture<T> {
        volatile boolean interrupted;

        @Override
        protected void interruptTask() {
            interrupted = true;
        }
    }

    /** A source that refuses cancellation, like a client future that keeps its request running. */
    static final class StubbornFuture<T> extends AbstractFuture<T> {
        final AtomicInteger cancelRequests = new AtomicInteger();

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelRequests.incrementAndGet();
            return false;
        }

        boolean complete(T value) {
            return set(value);
        }
    }

    /** A listenable source exposing the JDK's periodicity query to the general adoption overload. */
    private static final class RunnableScheduledListenableFuture<T> extends AbstractFuture<T>
            implements RunnableScheduledFuture<T> {
        private final BooleanSupplier periodic;
        private final AtomicInteger listeners = new AtomicInteger();

        private RunnableScheduledListenableFuture(boolean periodic) {
            this(() -> periodic);
        }

        private RunnableScheduledListenableFuture(BooleanSupplier periodic) {
            this.periodic = periodic;
        }

        boolean complete(T value) {
            return set(value);
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            listeners.incrementAndGet();
            super.addListener(listener, executor);
        }

        @Override
        public void run() {}

        @Override
        public boolean isPeriodic() {
            return periodic.getAsBoolean();
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }

    @Test
    void rejectedDuplicateStillAllowsAnEqualButDistinctSourceOnTheSameDraft() {
        class EqualSource extends ForwardingListenableFuture.SimpleForwardingListenableFuture<String> {
            EqualSource(String value) {
                super(Futures.immediateFuture(value));
            }

            @Override
            public boolean equals(Object other) {
                return other instanceof EqualSource;
            }

            @Override
            public int hashCode() {
                return 1;
            }
        }

        EqualSource first = new EqualSource("left");
        EqualSource second = new EqualSource("right");
        assertThat(first).isNotSameAs(second).isEqualTo(second);
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            GroupStep draft = runtime.group("identity", TIMEOUT).adopt(FIRST, first);
            assertThatThrownBy(() -> draft.adopt(SECOND, first)).isInstanceOf(IllegalArgumentException.class);

            GroupValues values = draft.adopt(SECOND, second).runAll().valuesOrThrow();
            assertThat(values.size()).isEqualTo(2);
            assertThat(values.valueOf(FIRST)).isEqualTo("left");
            assertThat(values.valueOf(SECOND)).isEqualTo("right");
        }
    }

    @Test
    void adoptedValuesAreHandedToTheCallerOfASuccessfulGroup() {
        ParRuntime runtime = runtime(pool(2));
        SettableFuture<String> pending = SettableFuture.create();
        pools.get(0).execute(() -> pending.set("second"));

        TaskGroupResult<Void> result = runtime.group("load", TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("first"))
                .adopt(SECOND, pending)
                .runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.valuesOrThrow().valueOf(FIRST)).isEqualTo("first");
        assertThat(result.valuesOrThrow().valueOf(SECOND)).isEqualTo("second");
        assertThat(result.executionExitConfirmed()).isTrue();
        TaskExitObservation<?> observed =
                Objects.requireNonNull(result.members().get("second"));
        TerminationAssertions.assertSuccess(observed.termination());
        assertThat(observed.result()).isEqualTo("second");
    }

    @Test
    void adoptedAndRunMembersShareOneScopeAndFeedTheCombine() {
        ParRuntime runtime = runtime(pool(2));
        TaskKey<Integer> count = TaskKey.named("count");
        TaskKey<String> adopted = TaskKey.named("adopted");

        TaskGroupResult<String> result = runtime.group("mixed", TIMEOUT)
                .adopt(adopted, Futures.immediateFuture("adopted"))
                .par(count, io(runtime), () -> 2)
                .combine(TERMINAL, io(runtime), values -> {
                    return values.valueOf(adopted) + ":" + values.valueOf(count);
                })
                .runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.terminalValueOrThrow()).isEqualTo("adopted:2");
        TerminationAssertions.assertSuccess(result.resultOf(adopted).termination());
    }

    @Test
    void aFailingMemberCancelsPendingSourcesWithoutClosingTheirValues() {
        ParRuntime runtime = runtime(pool(2));
        CloseableValue produced = new CloseableValue();
        TaskKey<CloseableValue> producedKey = TaskKey.named("produced");
        RecordingFuture<String> pending = new RecordingFuture<>();

        TaskGroupResult<Void> result = runtime.group("fail", TIMEOUT)
                .adopt(producedKey, Futures.immediateFuture(produced))
                .adopt(SECOND, pending)
                .par(FAILING, io(runtime), () -> {
                    throw new IllegalStateException("boom");
                })
                .runAll();

        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.failedTaskName()).isEqualTo("failing");
        assertThat(pending.isCancelled()).isTrue();
        assertThat(pending.interrupted).isTrue();
        TerminationAssertions.assertCancelled(
                result.resultOf(SECOND).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
        assertThat(produced.closes).hasValue(0);
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    @Test
    void aFailedSourceIsAUserFailureThatCancelsItsSiblings() {
        ParRuntime runtime = runtime(pool(1));
        IOException failure = new IOException("connection reset");
        SettableFuture<String> sibling = SettableFuture.create();

        TaskGroupResult<Void> result = runtime.group("fail", TIMEOUT)
                .adopt(FIRST, Futures.immediateFailedFuture(failure))
                .adopt(SECOND, sibling)
                .runAll();

        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.failedTaskName()).isEqualTo("first");
        assertThat(result.resultOf(FIRST).throwable()).isSameAs(failure);
        assertThat(sibling.isCancelled()).isTrue();
    }

    @Test
    void theGroupDeadlineCancelsAPendingSource() {
        ParRuntime runtime = runtime(pool(1));
        SettableFuture<String> pending = SettableFuture.create();

        TaskGroupResult<Void> result = runtime.group("slow", Duration.ofMillis(50))
                .closeGrace(TIMEOUT)
                .adopt(FIRST, pending)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(pending.isCancelled()).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    @Test
    void cancellingAnAdoptedSourceIsADirectMemberCancellation() {
        ParRuntime runtime = runtime(pool(2));
        SettableFuture<String> cancelledByCaller = SettableFuture.create();
        SettableFuture<String> sibling = SettableFuture.create();
        pools.get(0).execute(() -> cancelledByCaller.cancel(false));

        TaskGroupResult<Void> result = runtime.group("cancel", TIMEOUT)
                .adopt(FIRST, cancelledByCaller)
                .adopt(SECOND, sibling)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_MEMBER);
        TerminationAssertions.assertCancelled(
                result.resultOf(FIRST).termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        TerminationAssertions.assertCancelled(
                result.resultOf(SECOND).termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        assertThat(sibling.isCancelled()).isTrue();
    }

    @Test
    void aSourceCancelledAtAdmissionIsCancelledEvenWhenTheMirrorWasCancelledFirst() {
        ParRuntime runtime = runtime(pool(1));
        RecordingFuture<String> pending = new RecordingFuture<>();

        TaskGroupResult<Void> result = runtime.group("cancelled", TIMEOUT)
                .cancelOn(Futures.immediateFuture("request done"))
                .adopt(FIRST, pending)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
        assertThat(pending.isCancelled()).isTrue();
        assertThat(pending.interrupted).isTrue();
    }

    @Test
    void aLateValueIsNotClosedAndTheSourceIsReportedUnfinishedUntilItSettles() {
        ParRuntime runtime = runtime(pool(1));
        StubbornFuture<CloseableValue> stubborn = new StubbornFuture<>();
        TaskKey<CloseableValue> key = TaskKey.named("first");

        TaskGroupResult<Void> result = runtime.group("late", Duration.ofMillis(50))
                .closeGrace(Duration.ofMillis(20))
                .adopt(key, stubborn)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(stubborn.cancelRequests).hasValue(1);
        assertThat(result.executionExitConfirmed()).isFalse();
        assertThat(result.unexitedExecutions()).containsEntry("first", 1);

        CloseableValue late = new CloseableValue();
        assertThat(stubborn.complete(late)).isTrue();
        assertThat(late.closes).hasValue(0);
    }

    @Test
    void aFailedMemberSkipsTheCombine() {
        ParRuntime runtime = runtime(pool(1));
        AtomicBoolean combineRan = new AtomicBoolean();

        TaskGroupResult<String> result = runtime.group("combine", TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("first"))
                .adopt(SECOND, Futures.immediateFailedFuture(new IOException("down")))
                .combineValues(TERMINAL, io(runtime), values -> {
                    combineRan.set(true);
                    return "never";
                })
                .runAll();

        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(combineRan).isFalse();
    }

    @Test
    void aCancelledAdoptedMemberReadsClaimedUntilItsSourceSettles() throws Exception {
        ParRuntime runtime = runtime(pool(1));
        StubbornFuture<String> stubborn = new StubbornFuture<>();

        TaskGroup<Void> group =
                runtime.groupDraft("stubborn", TIMEOUT).adopt(FIRST, stubborn).submitAll();
        TaskFuture<?> member = group.futureOf("first");
        assertThat(member.executionState()).isEqualTo(ExecutionState.CLAIMED);

        group.cancel();

        // The group cancelled the mirror, so the result line settled, but the source refused the
        // cancellation and its work is still outstanding: the execution line must not read over.
        assertThat(stubborn.cancelRequests).hasValue(1);
        assertThat(member.isCancelled()).isTrue();
        assertThat(member.termination()).isNotNull();
        assertThat(member.executionState()).isEqualTo(ExecutionState.CLAIMED);
        assertThat(member.toString()).contains("status=CANCELLED, execution=CLAIMED");

        assertThat(stubborn.complete("late")).isTrue();
        assertThat(member.executionState()).isEqualTo(ExecutionState.EXITED);
        group.convergenceFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void theConvergedReportCarriesTheSettleTimeOfAnAdoptedMember() throws Exception {
        ParRuntime runtime = runtime(pool(1));

        TaskGroup<Void> group = runtime.groupDraft("timed", TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("first"))
                .submitAll();

        TaskExitObservation<?> snapshot = Objects.requireNonNull(
                group.convergenceFuture().get(5, TimeUnit.SECONDS).members().get("first"));
        TerminationAssertions.assertSuccess(snapshot.termination());
        assertThat(snapshot.startTimeNanos()).isNotZero();
        assertThat(snapshot.endTimeNanos()).isNotZero();
    }

    @Test
    void aRunAdmittedBeforeCloseStillConvergesWhenItsSourceFails() throws Exception {
        ParRuntime runtime = runtime(pool(1));
        ConnectedFuture<String> failing = new ConnectedFuture<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        pools.add(caller);

        Future<TaskGroupResult<Void>> running = caller.submit(() -> runtime.group("closing", TIMEOUT)
                .closeGrace(TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("first"))
                .adopt(SECOND, failing)
                .runAll());
        assertThat(failing.connected.await(5, TimeUnit.SECONDS)).isTrue();
        runtime.close();
        failing.fail(new IOException("down"));

        TaskGroupResult<Void> result = running.get(5, TimeUnit.SECONDS);
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    /** A source that reports when the group connects to it. */
    static final class ConnectedFuture<T> extends AbstractFuture<T> {
        final CountDownLatch connected = new CountDownLatch(1);

        @Override
        public void addListener(Runnable listener, Executor executor) {
            super.addListener(listener, executor);
            connected.countDown();
        }

        boolean fail(Throwable failure) {
            return setException(failure);
        }
    }

    @Test
    void aSourceListenerThatThrowsWhileTheGroupCancelsItDoesNotStopTheCascade() throws Exception {
        ParRuntime runtime = runtime(pool(2));
        SettableFuture<String> throwing = SettableFuture.create();
        throwing.addListener(
                () -> {
                    throw new AssertionError("caller listener");
                },
                directExecutor());
        SettableFuture<String> sibling = SettableFuture.create();
        TaskKey<String> third = TaskKey.named("third");
        ExecutorService caller = Executors.newSingleThreadExecutor();
        pools.add(caller);

        Future<TaskGroupResult<Void>> running = caller.submit(() -> runtime.group("throwing-listener", TIMEOUT)
                .adopt(FIRST, throwing)
                .adopt(SECOND, sibling)
                .adopt(third, Futures.immediateFuture("produced"))
                .par(FAILING, io(runtime), () -> {
                    throw new IllegalStateException("boom");
                })
                .runAll());
        TaskGroupResult<Void> result = running.get(5, TimeUnit.SECONDS);

        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(throwing.isCancelled()).isTrue();
        assertThat(sibling.isCancelled()).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    @Test
    void anAdmissionFailureFinishesItsCleanupPastAThrowingSourceListener() {
        ParRuntime runtime = runtime(pool(1));
        SettableFuture<String> throwing = SettableFuture.create();
        throwing.addListener(
                () -> {
                    throw new AssertionError("caller listener");
                },
                directExecutor());
        RecordingFuture<String> pending = new RecordingFuture<>();
        GroupStep draft = runtime.group("closed", TIMEOUT)
                .adopt(FIRST, throwing)
                .adopt(SECOND, Futures.immediateFuture("produced"))
                .adopt(TaskKey.<String>named("third"), pending);
        runtime.close();

        assertThatThrownBy(draft::runAll).isInstanceOf(IllegalStateException.class);

        assertThat(throwing.isCancelled()).isTrue();
        assertThat(pending.isCancelled()).isTrue();
        assertThat(pending.interrupted).isTrue();
    }

    @Test
    void adoptedExitConfirmationCanPrecedeExternalProducerExit() throws Exception {
        ParRuntime runtime = runtime(pool(1));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        ListenableFuture<String> source = MoreExecutors.listeningDecorator(pool(1))
                .submit(() -> {
                    started.countDown();
                    try {
                        if (!Uninterruptibles.awaitUninterruptibly(release, 30, TimeUnit.SECONDS)) {
                            throw new AssertionError("producer was never released");
                        }
                        return "late";
                    } finally {
                        exited.countDown();
                    }
                });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            TaskGroup<Void> group = runtime.groupDraft("external-producer", TIMEOUT)
                    .adopt(FIRST, source)
                    .submitAll();
            Future<TaskGroupResult<Void>> finished = pool(1).submit(() -> {
                group.cancel();
                return group.finish();
            });
            TaskGroupResult<Void> result = finished.get(5, TimeUnit.SECONDS);
            TerminationAssertions.assertScopeCancelled(
                    result.termination(), CancellationReason.Kind.CANCELLED_BY_CALLER);
            assertThat(result.executionExitConfirmed()).isTrue();
            assertThat(source.isCancelled()).isTrue();
            assertThat(exited.getCount()).isEqualTo(1L);
        } finally {
            release.countDown();
        }
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void successfulSourceWhoseEarlierListenerStopsDeliveryTimesOutInGroup() throws Exception {
        ManualClock clock = new ManualClock();
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), pool(1))
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build();
        runtimes.add(runtime);
        SettableFuture<String> source = SettableFuture.create();
        source.addListener(
                () -> {
                    throw new AssertionError("producer listener");
                },
                directExecutor());
        TaskGroup<Void> group = runtime.groupDraft("missing-listener", TIMEOUT)
                .adopt(FIRST, source)
                .submitAll();

        assertThatThrownBy(() -> source.set("produced"))
                .isInstanceOf(AssertionError.class)
                .hasMessage("producer listener");
        assertThat(Futures.getDone(source)).isEqualTo("produced");
        assertThat(group.convergenceFuture().isDone()).isFalse();
        clock.advance(TIMEOUT);
        group.convergenceFuture().get(5, TimeUnit.SECONDS);
        TaskGroupResult<Void> result = group.finish();
        assertThat(result.executionExitConfirmed()).isTrue();
        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        TerminationAssertions.assertCancelled(
                result.resultOf(FIRST).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
    }

    @Test
    void aSourceThatCompletesWhileItsEarlierListenersRunStillReportsItsEndTime() throws Exception {
        ParRuntime runtime = runtime(pool(1));
        ExecutorService completer = Executors.newSingleThreadExecutor();
        pools.add(completer);
        CompletingOnRegistration<String> source = new CompletingOnRegistration<>("first", completer);

        TaskGroup<Void> group =
                runtime.groupDraft("window", TIMEOUT).adopt(FIRST, source).submitAll();
        source.releaseBlocker.countDown();

        TaskExitObservation<?> snapshot = Objects.requireNonNull(
                group.convergenceFuture().get(5, TimeUnit.SECONDS).members().get("first"));
        TerminationAssertions.assertSuccess(snapshot.termination());
        assertThat(snapshot.endTimeNanos()).isNotZero();
    }

    /**
     * A source that completes as soon as the group registers on it, while an earlier listener of
     * the source still runs, so the source is done before the group's own listener has run.
     */
    static final class CompletingOnRegistration<T> extends ForwardingListenableFuture<T> {
        final SettableFuture<T> delegate = SettableFuture.create();
        final CountDownLatch blockerEntered = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        private final T value;
        private final Executor completer;

        CompletingOnRegistration(T value, Executor completer) {
            this.value = value;
            this.completer = completer;
            delegate.addListener(
                    () -> {
                        blockerEntered.countDown();
                        Uninterruptibles.awaitUninterruptibly(releaseBlocker);
                    },
                    directExecutor());
        }

        @Override
        protected ListenableFuture<T> delegate() {
            return delegate;
        }

        @Override
        public void addListener(Runnable listener, Executor executor) {
            delegate.addListener(listener, executor);
            completer.execute(() -> delegate.set(value));
            Uninterruptibles.awaitUninterruptibly(blockerEntered);
        }
    }

    @Test
    void anAdmissionFailureCancelsEverySource() {
        ParRuntime runtime = runtime(pool(1));
        RecordingFuture<String> pending = new RecordingFuture<>();
        GroupStep draft = runtime.group("closed", TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("produced"))
                .adopt(SECOND, pending);
        runtime.close();

        assertThatThrownBy(draft::runAll).isInstanceOf(IllegalStateException.class);

        assertThat(pending.isCancelled()).isTrue();
        assertThat(pending.interrupted).isTrue();
    }

    @Test
    void aMissingInheritedDeadlineAbandonsTheSources() {
        ParRuntime runtime = runtime(pool(1));
        RecordingFuture<String> pending = new RecordingFuture<>();
        GroupStep draft = runtime.groupInheriting("orphan").adopt(FIRST, pending);

        assertThatThrownBy(draft::runAll).isInstanceOf(IllegalArgumentException.class);

        assertThat(pending.isCancelled()).isTrue();
        assertThat(pending.interrupted).isTrue();
    }

    @Test
    void aDeadlineDrivenConvergenceRunsOnTheThreadThatDeliversTheDeadline() throws Exception {
        ExecutorService io = pool(1);
        ScheduledExecutorService deliverer = Executors.newSingleThreadScheduledExecutor(new ThreadFactoryBuilder()
                .setNameFormat("deadline-deliverer-%d")
                .build());
        pools.add(deliverer);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), io)
                .timeoutScheduler(deliverer)
                .build();
        runtimes.add(runtime);
        AtomicReference<String> convergingThread = new AtomicReference<>();
        CountDownLatch hold = new CountDownLatch(1);
        try {
            TaskGroup<Void> group = runtime.groupDraft("deadline", Duration.ofMillis(50))
                    .closeGrace(TIMEOUT)
                    .adopt(FIRST, Futures.immediateFuture("first"))
                    .par(FAILING, io(runtime), () -> {
                        hold.await();
                        return "late";
                    })
                    .submitAll();
            group.convergenceFuture()
                    .addListener(
                            () -> convergingThread.set(Thread.currentThread().getName()), directExecutor());
            TaskGroupResult<Void> result = group.finish();

            TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            assertThat(convergingThread.get()).startsWith("deadline-deliverer-");
        } finally {
            hold.countDown();
        }
    }

    @Test
    void declarationsRejectReusedSourcesForeignProducersAndNulls() {
        ParRuntime runtime = runtime(pool(1));
        ParRuntime other = runtime(pool(1));
        SettableFuture<String> source = SettableFuture.create();
        GroupStep step = runtime.group("checks", TIMEOUT).adopt(FIRST, source);

        assertThatThrownBy(() -> step.adopt(SECOND, source))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("second");
        GroupStart foreign = runtime.group("foreign", TIMEOUT);
        assertThatThrownBy(() -> foreign.adopt(FIRST, io(other), SettableFuture.<String>create()))
                .isInstanceOf(IllegalArgumentException.class);
        GroupStart nulls = runtime.group("nulls", TIMEOUT);
        assertThatThrownBy(() -> nulls.adopt(FIRST, nullFuture())).isInstanceOf(NullPointerException.class);
        assertThat(source.isCancelled()).isFalse();
    }

    @SuppressWarnings("NullAway")
    private static ListenableFuture<String> nullFuture() {
        return null;
    }

    @Test
    void periodicityCheckCannotReviveAConsumedDeclaration() {
        ParRuntime runtime = runtime(pool(1));
        GroupStart start = runtime.group("reentrant", TIMEOUT);
        RunnableScheduledListenableFuture<String> source = new RunnableScheduledListenableFuture<>(() -> {
            start.runAll().orThrow();
            return false;
        });

        assertThatThrownBy(() -> start.adopt(FIRST, source)).isInstanceOf(IllegalStateException.class);
        assertThat(source.listeners.get()).isZero();
        assertThat(source.isDone()).isFalse();
        assertThatThrownBy(start::runAll).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("NullAway")
    void staleStagesRejectAdoptionBeforeValidatingTheProducer() {
        ParRuntime runtime = runtime(pool(1));
        GroupStart start = runtime.group("stale", TIMEOUT);
        ListenableFuture<String> source = Futures.immediateFuture("ready");
        assertThatThrownBy(() -> start.adopt(FIRST, null, source)).isInstanceOf(NullPointerException.class);
        GroupStep step = start.adopt(FIRST, source);
        step.runAll().orThrow();
        assertThatThrownBy(() -> start.adopt(SECOND, null, source)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> step.adopt(SECOND, null, source)).isInstanceOf(IllegalStateException.class);
    }

    /** Scheduled sources are rejected regardless of timeout, scheduling mode, or completion. */
    @ParameterizedTest
    @CsvSource({
        "1,pending-one-shot", "1,completed-one-shot", "1,fixed-rate", "1,fixed-delay",
        "100,pending-one-shot", "100,completed-one-shot", "100,fixed-rate", "100,fixed-delay",
        "10000,pending-one-shot", "10000,completed-one-shot", "10000,fixed-rate", "10000,fixed-delay"
    })
    @SuppressWarnings({"DoNotCall", "deprecation"})
    void scheduledOverloadsRejectSourcesWithoutAdvancingOrCancelling(long timeoutMillis, String scheduling)
            throws Exception {
        ParRuntime runtime = runtime(pool(1));
        ListeningScheduledExecutorService scheduler = scheduledPool();
        ListenableScheduledFuture<?> source = scheduledSource(scheduler, scheduling);
        TaskKey<Object> first = TaskKey.named("first-scheduled");
        TaskKey<Object> second = TaskKey.named("second-scheduled");

        try {
            GroupStart start = runtime.group("scheduled-start", Duration.ofMillis(timeoutMillis));
            assertThatThrownBy(() -> start.adopt(first, source))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("ListenableScheduledFuture");
            assertThatThrownBy(() -> start.adopt(first, io(runtime), source))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("ListenableFuture");

            GroupStep step = start.adopt(first, Futures.immediateFuture("first"));
            assertThatThrownBy(() -> step.adopt(second, source))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("ListenableFuture");
            assertThatThrownBy(() -> step.adopt(second, io(runtime), source))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("periodic");

            assertThat(step.adopt(second, Futures.immediateFuture("second"))).isNotNull();
            assertThat(source.isCancelled()).isFalse();
        } finally {
            source.cancel(true);
        }
    }

    /** Creates distinct scheduled modes, explicitly awaiting the completed one-shot case. */
    private static ListenableScheduledFuture<?> scheduledSource(
            ListeningScheduledExecutorService scheduler, String scheduling) throws Exception {
        switch (scheduling) {
            case "pending-one-shot":
                return scheduler.schedule(() -> "one-shot", 1, TimeUnit.DAYS);
            case "completed-one-shot":
                ListenableScheduledFuture<String> completed = scheduler.schedule(() -> "one-shot", 0, TimeUnit.DAYS);
                assertThat(completed.get(5, TimeUnit.SECONDS)).isEqualTo("one-shot");
                return completed;
            case "fixed-rate":
                return scheduler.scheduleAtFixedRate(() -> {}, 1, 1, TimeUnit.DAYS);
            case "fixed-delay":
                return scheduler.scheduleWithFixedDelay(() -> {}, 1, 1, TimeUnit.DAYS);
            default:
                throw new AssertionError("unknown scheduling mode: " + scheduling);
        }
    }

    /** Unsupported overloads reject stale and foreign-thread calls without validating the draft. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("NullAway")
    void scheduledOverloadsRejectRegardlessOfStageAndThread(boolean later, boolean attributed) throws Exception {
        ParRuntime runtime = runtime(pool(1));
        GroupStart start = runtime.group("scheduled-confined", TIMEOUT);
        GroupStep stage = later ? start.adopt(FIRST, Futures.immediateFuture("first")) : null;
        BiFunction<TaskKey<String>, ListenableScheduledFuture<String>, GroupStep> declare =
                scheduledDeclaration(start, stage, attributed, io(runtime));
        ListenableScheduledFuture<String> source = scheduledPool().schedule(() -> "value", 1, TimeUnit.DAYS);
        try {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread other = new Thread(() -> {
                try {
                    GroupStep unused = declare.apply(SECOND, source);
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
            other.start();
            other.join(TIMEOUT.toMillis());
            assertThat(other.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(UnsupportedOperationException.class);
            GroupStep next = later
                    ? stage.adopt(SECOND, Futures.immediateFuture("second"))
                    : start.adopt(SECOND, Futures.immediateFuture("second"));
            assertThat(next).isNotNull();
            assertThatThrownBy(() -> declare.apply(SECOND, source)).isInstanceOf(UnsupportedOperationException.class);
            assertThat(source.isCancelled()).isFalse();
        } finally {
            source.cancel(true);
        }
    }

    /** Null arguments still yield unsupported-operation rejection and leave the draft unchanged. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("NullAway")
    void scheduledNullArgumentsPreserveTheDraft(boolean later, boolean attributed) {
        ParRuntime runtime = runtime(pool(1));
        GroupStart start = runtime.group("scheduled-nulls", TIMEOUT);
        GroupStep stage = later ? start.adopt(FIRST, Futures.immediateFuture("first")) : null;
        BiFunction<TaskKey<String>, ListenableScheduledFuture<String>, GroupStep> declare =
                scheduledDeclaration(start, stage, attributed, io(runtime));
        ListenableScheduledFuture<String> source = scheduledPool().schedule(() -> "value", 1, TimeUnit.DAYS);
        try {
            assertThatThrownBy(() -> declare.apply(null, null)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> declare.apply(null, source)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> declare.apply(SECOND, null)).isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> declare.apply(SECOND, source)).isInstanceOf(UnsupportedOperationException.class);
            ListenableFuture<String> oneShot = source;
            GroupStep next = later ? stage.adopt(SECOND, oneShot) : start.adopt(SECOND, oneShot);
            assertThat(next).isNotNull();
            assertThat(source.isCancelled()).isFalse();
            assertThatThrownBy(() -> declare.apply(null, null)).isInstanceOf(UnsupportedOperationException.class);
        } finally {
            source.cancel(true);
        }
    }

    /** Null producer attribution cannot change the unconditional unsupported-operation rejection. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("NullAway")
    void scheduledNullProducerIsUnsupportedRegardlessOfStage(boolean later) {
        ParRuntime runtime = runtime(pool(1));
        GroupStart start = runtime.group("scheduled-null-producer", TIMEOUT);
        GroupStep stage = later ? start.adopt(FIRST, Futures.immediateFuture("first")) : null;
        BiFunction<TaskKey<String>, ListenableScheduledFuture<String>, GroupStep> declare =
                scheduledDeclaration(start, stage, true, null);
        assertThatThrownBy(() -> declare.apply(null, null)).isInstanceOf(UnsupportedOperationException.class);
        GroupStep next = later
                ? stage.adopt(SECOND, Futures.immediateFuture("second"))
                : start.adopt(SECOND, Futures.immediateFuture("second"));
        assertThat(next).isNotNull();
        assertThatThrownBy(() -> declare.apply(null, null)).isInstanceOf(UnsupportedOperationException.class);
    }

    /** Selects one scheduled overload, retaining nullable arguments for rejection tests. */
    @SuppressWarnings({"DoNotCall", "deprecation"})
    private static BiFunction<TaskKey<String>, ListenableScheduledFuture<String>, GroupStep> scheduledDeclaration(
            GroupStart start, GroupStep stage, boolean attributed, Par producer) {
        if (stage == null) {
            return attributed ? (key, source) -> start.adopt(key, producer, source) : start::adopt;
        }
        return attributed ? (key, source) -> stage.adopt(key, producer, source) : stage::adopt;
    }

    /** Selects a general future overload, whose runtime source can expose periodicity. */
    @SuppressWarnings("NullAway")
    private static BiFunction<TaskKey<String>, ListenableFuture<String>, GroupStep> futureDeclaration(
            GroupStart start, GroupStep stage, boolean attributed, Par producer) {
        if (stage == null) {
            return attributed ? (key, source) -> start.adopt(key, producer, source) : start::adopt;
        }
        return attributed ? (key, source) -> stage.adopt(key, producer, source) : stage::adopt;
    }

    /** Widening a one-shot source preserves its supported result and ownership semantics. */
    @ParameterizedTest
    @CsvSource({
        "1000,false,false",
        "1000,false,true",
        "1000,true,false",
        "1000,true,true",
        "5000,false,false",
        "5000,false,true",
        "5000,true,false",
        "5000,true,true",
        "10000,false,false",
        "10000,false,true",
        "10000,true,false",
        "10000,true,true"
    })
    void aOneShotScheduledSourceIsAdoptedThroughItsListenableFutureType(
            long timeoutMillis, boolean later, boolean attributed) {
        ParRuntime runtime = runtime(pool(1));
        ListeningScheduledExecutorService scheduler = scheduledPool();
        ListenableFuture<String> source = scheduler.schedule(() -> "delayed", 0, TimeUnit.MILLISECONDS);
        GroupStart start = runtime.group("one-shot-scheduled", Duration.ofMillis(timeoutMillis));
        GroupStep resultStage = later ? start.adopt(SECOND, Futures.immediateFuture("second")) : null;
        GroupStep adopted = resultStage == null
                ? attributed ? start.adopt(FIRST, io(runtime), source) : start.adopt(FIRST, source)
                : attributed ? resultStage.adopt(FIRST, io(runtime), source) : resultStage.adopt(FIRST, source);
        TaskGroupResult<Void> result = adopted.runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.valuesOrThrow().valueOf(FIRST)).isEqualTo("delayed");
        assertThat(source.isCancelled()).isFalse();
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    /** A supported but not-yet-due one-shot source is cancelled when the group deadline expires. */
    @ParameterizedTest
    @ValueSource(longs = {1, 25, 100})
    void aPendingOneShotScheduledSourceIsCancelledAtTheGroupDeadline(long timeoutMillis) {
        ParRuntime runtime = runtime(pool(1));
        ListenableFuture<String> source = scheduledPool().schedule(() -> "not due", 1, TimeUnit.DAYS);

        TaskGroupResult<Void> result = runtime.group("pending-one-shot", Duration.ofMillis(timeoutMillis))
                .adopt(FIRST, source)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(source.isCancelled()).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    /** Detectably periodic sources are rejected through every general-future declaration path. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("NullAway")
    void periodicRunnableScheduledSourcesAreRejectedWithoutAdvancingOrCancelling(boolean later, boolean attributed) {
        ParRuntime runtime = runtime(pool(1));
        RunnableScheduledListenableFuture<String> source = new RunnableScheduledListenableFuture<>(true);
        GroupStart start = runtime.group("runtime-periodic", TIMEOUT);
        GroupStep stage = later ? start.adopt(SECOND, Futures.immediateFuture("second")) : null;
        BiFunction<TaskKey<String>, ListenableFuture<String>, GroupStep> declare =
                futureDeclaration(start, stage, attributed, io(runtime));

        assertThatThrownBy(() -> declare.apply(FIRST, source))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("periodic")
                .hasMessageContaining("outside the group");
        assertThat(source.isCancelled()).isFalse();
        assertThat(source.listeners).hasValue(0);

        GroupStep next = later
                ? stage.adopt(FIRST, Futures.immediateFuture("first"))
                : start.adopt(FIRST, Futures.immediateFuture("first"));
        TaskGroupResult<Void> result = next.runAll();
        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.valuesOrThrow().valueOf(FIRST)).isEqualTo("first");
        assertThat(source.isCancelled()).isFalse();
        assertThat(source.listeners).hasValue(0);
    }

    /** A non-periodic RunnableScheduledFuture remains a finite adoptable operation. */
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    @SuppressWarnings("NullAway")
    void nonPeriodicRunnableScheduledSourcesRemainAdoptable(boolean later, boolean attributed) {
        ParRuntime runtime = runtime(pool(1));
        RunnableScheduledListenableFuture<String> source = new RunnableScheduledListenableFuture<>(false);
        assertThat(source.complete("one-shot")).isTrue();
        GroupStart start = runtime.group("runtime-one-shot", TIMEOUT);
        GroupStep stage = later ? start.adopt(SECOND, Futures.immediateFuture("second")) : null;

        GroupStep next =
                futureDeclaration(start, stage, attributed, io(runtime)).apply(FIRST, source);
        TaskGroupResult<Void> result = next.runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        assertThat(result.valuesOrThrow().valueOf(FIRST)).isEqualTo("one-shot");
        assertThat(source.isCancelled()).isFalse();
        assertThat(result.executionExitConfirmed()).isTrue();
        assertThat(source.listeners).hasValue(1);
    }

    /** An opaque periodic wrapper hides the runtime query; its unsupported adoption still times out. */
    @ParameterizedTest
    @CsvSource({"1,true", "1,false", "25,true", "25,false", "100,true", "100,false"})
    void anOpaquePeriodicWrapperRemainsUnsupportedAndTimesOut(long timeoutMillis, boolean fixedRate) throws Exception {
        ParRuntime runtime = runtime(pool(1));
        ListeningScheduledExecutorService scheduler = scheduledPool();
        CountDownLatch ticked = new CountDownLatch(1);
        ListenableFuture<?> source = fixedRate
                ? scheduler.scheduleAtFixedRate(ticked::countDown, 0, 1, TimeUnit.DAYS)
                : scheduler.scheduleWithFixedDelay(ticked::countDown, 0, 1, TimeUnit.DAYS);
        assertThat(ticked.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(source.isDone()).isFalse();

        TaskGroupResult<Void> result = runtime.group("widened-periodic", Duration.ofMillis(timeoutMillis))
                .adopt(TaskKey.named("periodic"), source)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        assertThat(source.isCancelled()).isTrue();
        assertThat(result.executionExitConfirmed()).isTrue();
    }

    @Test
    void adoptDeclarationsShareNameUniquenessStageAndThreadConfinementWithPar() throws Exception {
        ParRuntime runtime = runtime(pool(1));
        GroupStep step = runtime.group("names", TIMEOUT).adopt(FIRST, SettableFuture.create());
        assertThatThrownBy(() -> step.adopt(FIRST, SettableFuture.<String>create()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate name 'first'");
        GroupStep ran = runtime.group("par-then-adopt", TIMEOUT).par(FIRST, io(runtime), () -> null);
        assertThatThrownBy(() -> ran.adopt(FIRST, SettableFuture.<String>create()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate name 'first'");

        GroupStart start = runtime.group("stale", TIMEOUT);
        GroupStep advanced = start.adopt(FIRST, SettableFuture.create());
        assertThatThrownBy(() -> start.adopt(SECOND, SettableFuture.<String>create()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no longer current");
        GroupStep next = advanced.adopt(SECOND, SettableFuture.create());
        assertThat(next).isNotNull();
        assertThatThrownBy(() -> advanced.adopt(TaskKey.<String>named("third"), SettableFuture.<String>create()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no longer current");

        GroupStart confinedStart = runtime.group("confined-start", TIMEOUT);
        GroupStep confinedStep = runtime.group("confined-step", TIMEOUT).adopt(FIRST, SettableFuture.create());
        AtomicReference<Throwable> fromStart = new AtomicReference<>();
        AtomicReference<Throwable> fromStep = new AtomicReference<>();
        Thread other = new Thread(() -> {
            try {
                GroupStep unused = confinedStart.adopt(FIRST, SettableFuture.<String>create());
            } catch (Throwable failure) {
                fromStart.set(failure);
            }
            try {
                GroupStep unused = confinedStep.adopt(SECOND, SettableFuture.<String>create());
            } catch (Throwable failure) {
                fromStep.set(failure);
            }
        });
        other.start();
        other.join(TIMEOUT.toMillis());
        assertThat(fromStart.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("thread");
        assertThat(fromStep.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("thread");
    }

    @Test
    void anAdoptingGroupStopsHoldingTheRuntimeOnceItsSourcesSettle() throws Exception {
        ParRuntime runtime = runtime(pool(1));

        TaskGroupResult<Void> result = runtime.group("settled", TIMEOUT)
                .adopt(FIRST, Futures.immediateFuture("first"))
                .runAll();

        TerminationAssertions.assertScopeSucceeded(result.termination());
        runtime.close();
        assertThat(runtime.awaitQuiescence(TIMEOUT)).isTrue();
    }

    @Test
    void guavaFutureShapesAreAdoptedAndCancelledThroughTheGroup() throws Exception {
        ExecutorService io = pool(2);
        ParRuntime runtime = runtime(io);
        ListeningExecutorService listening = MoreExecutors.listeningDecorator(io);
        CountDownLatch blocking = new CountDownLatch(1);
        CountDownLatch pipelineStarted = new CountDownLatch(1);
        AtomicBoolean pipelineResourceClosed = new AtomicBoolean();
        ListenableFuture<String> task = listening.submit(() -> {
            blocking.await();
            return "task";
        });
        FluentFuture<String> chained =
                FluentFuture.from(Futures.immediateFuture("chain")).transform(String::toUpperCase, directExecutor());
        ClosingFuture<String> closing = ClosingFuture.submit(
                closer -> {
                    closer.eventuallyClose(() -> pipelineResourceClosed.set(true), directExecutor());
                    pipelineStarted.countDown();
                    new CountDownLatch(1).await();
                    return "pipeline";
                },
                io);
        assertThat(pipelineStarted.await(5, TimeUnit.SECONDS)).isTrue();
        ListenableFuture<String> pipeline = closing.finishToFuture();

        TaskKey<String> chainedKey = TaskKey.named("chained");
        TaskGroupResult<Void> result = runtime.group("shapes", Duration.ofMillis(200))
                .adopt(chainedKey, chained)
                .adopt(TaskKey.<String>named("task"), io(runtime), task)
                .adopt(TaskKey.<String>named("pipeline"), io(runtime), pipeline)
                .runAll();

        TerminationAssertions.assertScopeCancelled(result.termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
        TerminationAssertions.assertSuccess(result.resultOf(chainedKey).termination());
        assertThat(task.isCancelled()).isTrue();
        assertThat(pipeline.isCancelled()).isTrue();
        Awaitility.await().atMost(5, TimeUnit.SECONDS).untilTrue(pipelineResourceClosed);
        blocking.countDown();
    }

    @Test
    void anAttributedSourceAwaitedOnItsOwnPoolIsAnExecutorSelfLoop() {
        ExecutorService io = pool(4);
        ParRuntime runtime = runtime(io);
        ListeningExecutorService listening = MoreExecutors.listeningDecorator(io);
        TaskKey<String> loaded = TaskKey.named("loaded");

        List<String> values = io(runtime)
                .batch("outer", TIMEOUT)
                .map(
                        Collections.singletonList("outer"),
                        value -> runtime.groupInheriting("inner")
                                .adopt(loaded, io(runtime), listening.submit(() -> value))
                                .runAll()
                                .valuesOrThrow()
                                .valueOf(loaded))
                .runAll()
                .valuesOrThrow();

        assertThat(values).containsExactly("outer");
        List<ExecutorDependencyReport.Component> cycles =
                runtime.executorDependencyReport().cyclicComponents();
        assertThat(cycles).hasSize(1);
        assertThat(cycles.get(0).cycle()).containsExactly(ImmutableSet.of(ParId.of("io")));
        assertThat(cycles.get(0).toString()).isEqualTo("Component[members=1, cycle=1]");
        assertThat(runtime.executorDependencyReport().dependencies())
                .singleElement()
                .satisfies(edge -> {
                    assertThat(edge.from()).containsExactly(ParId.of("io"));
                    assertThat(edge.to()).isEqualTo(edge.from());
                });
    }

    @Test
    void aCompletedSourceStillRecordsItsDeclaredProducer() {
        ParRuntime runtime = runtime(pool(2));
        TaskKey<String> key = TaskKey.named("loaded");
        List<String> values = io(runtime)
                .batch("outer", TIMEOUT)
                .map(
                        Collections.singletonList("outer"),
                        value -> runtime.groupInheriting("inner")
                                .adopt(key, io(runtime), Futures.immediateFuture(value))
                                .runAll()
                                .valuesOrThrow()
                                .valueOf(key))
                .runAll()
                .valuesOrThrow();
        assertThat(values).containsExactly("outer");
        assertThat(runtime.executorDependencyReport().dependencies())
                .singleElement()
                .satisfies(edge -> {
                    assertThat(edge.from()).containsExactly(ParId.of("io"));
                    assertThat(edge.to()).isEqualTo(edge.from());
                });
    }

    @Test
    void anUnattributedSourceRecordsNoExecutorWait() {
        ExecutorService io = pool(4);
        ParRuntime runtime = runtime(io);
        ListeningExecutorService listening = MoreExecutors.listeningDecorator(io);
        TaskKey<String> loaded = TaskKey.named("loaded");

        io(runtime)
                .batch("outer", TIMEOUT)
                .map(
                        Collections.singletonList("outer"),
                        value -> runtime.groupInheriting("inner")
                                .adopt(loaded, listening.submit(() -> value))
                                .runAll()
                                .valuesOrThrow()
                                .valueOf(loaded))
                .runAll()
                .valuesOrThrow();

        assertThat(runtime.executorDependencyReport().dependencies()).isEmpty();
        assertThat(runtime.executorDependencyReport().cyclicComponents()).isEmpty();
    }

    @Test
    void aSourceQueuedBehindItsOwnWaiterRecordsAWaitCycleAndEndsAtTheDeadline() {
        ExecutorService io = pool(1);
        ParRuntime runtime = runtime(io);
        ListeningExecutorService listening = MoreExecutors.listeningDecorator(io);
        AtomicReference<ListenableFuture<String>> queued = new AtomicReference<>();
        TaskKey<String> loaded = TaskKey.named("loaded");

        TaskBatchResult<ScopeTermination> outer = io(runtime)
                .batch("outer", TIMEOUT)
                .map(Collections.singletonList("outer"), value -> {
                    ListenableFuture<String> source = listening.submit(() -> value);
                    queued.set(source);
                    return runtime.group("inner", Duration.ofMillis(400))
                            .adopt(loaded, io(runtime), source)
                            .runAll()
                            .termination();
                })
                .runAll();

        assertThat(outer.valuesOrThrow())
                .allSatisfy(scope ->
                        TerminationAssertions.assertScopeCancelled(scope, CancellationReason.Kind.DEADLINE_EXCEEDED));
        assertThat(Objects.requireNonNull(queued.get()).isCancelled()).isTrue();
        assertThat(runtime.executorDependencyReport().cyclicComponents()).hasSize(1);
    }
}

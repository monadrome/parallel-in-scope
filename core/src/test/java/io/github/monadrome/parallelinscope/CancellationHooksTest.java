package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.google.common.base.Ticker;
import com.google.common.base.Verify;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link Checkpoints#onCancellation} and the interrupt windows of the blocking adapters.
 *
 * <p>Tokens here are resolved but not bound unless a test says so: cancelling them commits the
 * state and notifies listeners, but cancels no execution future, so the engine sends no interrupt.
 * Anything that wakes an adapter in these tests is therefore its own window.
 */
@Timeout(20)
class CancellationHooksTest {

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    // ---- onCancellation ----

    @Test
    void anAbortRunsOnceOnTheCancellingThread() throws Exception {
        MultiTaskContext scope = scope();
        AtomicInteger closes = new AtomicInteger();
        AtomicReference<Thread> closedOn = new AtomicReference<>();
        Thread canceller = new Thread(() -> scope.cancellationToken().cancel());
        runInTask(scope, () -> {
            Checkpoints.Registration registration = Checkpoints.onCancellation(() -> {
                closes.incrementAndGet();
                closedOn.set(Thread.currentThread());
            });
            canceller.start();
            Uninterruptibles.joinUninterruptibly(canceller);
            scope.cancellationToken().timeoutCancel();
            registration.close();
        });
        assertThat(closes).hasValue(1);
        assertThat(closedOn.get()).isSameAs(canceller);
    }

    @Test
    void rollbackHelpsTheArmedAbortButLeavesTheWaitWindowToTheBroadcaster() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            var observations = worker.submit(() -> {
                var token = CancellationToken.create();
                token.addStateListener(ignored -> token.cancelForStartupFailure());
                var hooks = new CancellationHooks(token, "handoff");
                var interrupted = new ArrayList<Boolean>();
                try (var window = hooks.openWindow();
                        var abort = hooks.addAbort(
                                () -> interrupted.add(Thread.currentThread().isInterrupted()))) {
                    token.cancel();
                    interrupted.add(Thread.currentThread().isInterrupted());
                } finally {
                    hooks.close();
                }
                return interrupted;
            });
            // Rollback ran the abort once. The original delivery then interrupted the open window.
            assertThat(observations.get(3, TimeUnit.SECONDS)).containsExactly(false, true);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void anAbortRegisteredOnACancelledScopeRunsAtOnceAndReturnsNormally() throws Exception {
        MultiTaskContext scope = scope();
        AtomicReference<Thread> closedOn = new AtomicReference<>();
        runInTask(scope, () -> {
            scope.cancellationToken().cancel();
            Checkpoints.onCancellation(() -> closedOn.set(Thread.currentThread()));
        });
        assertThat(closedOn.get()).isSameAs(Thread.currentThread());
    }

    @Test
    void anAbortRegisteredAfterTheDeadlinePassedRecordsTheTimeoutAndRunsAtOnce() throws Exception {
        ManualClock clock = new ManualClock();
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofMillis(30)).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        AtomicBoolean closed = new AtomicBoolean();
        runInTask(scope, () -> {
            // The deadline passes with the timer late, so nothing has recorded it yet.
            clock.advanceWithoutFiring(Duration.ofMillis(31));
            assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.RUNNING);
            Checkpoints.onCancellation(() -> closed.set(true));
        });
        assertThat(closed).isTrue();
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
    }

    @Test
    void expiryDuringRegistrationFiresTheNewAbortBeforeReturning() throws Exception {
        var ticker = mock(Ticker.class);
        var scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofNanos(1)).spec(), 1)
                .ticker(ticker));
        List<Thread> closedOn = new ArrayList<>();
        runInTask(scope, () -> {
            // Entry sees a live deadline. The first read after adding the hook sees expiry.
            doReturn(0L, 1L).when(ticker).read();
            try (var ignored = Checkpoints.onCancellation(() -> closedOn.add(Thread.currentThread()))) {
                assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
                assertThat(closedOn).containsExactly(Thread.currentThread());
            }
        });
    }

    @Test
    void aDelayedAlarmCannotClaimAnAbortRegisteredAfterCheckpointExpiry() throws Exception {
        ManualClock clock = new ManualClock();
        Duration timeout = Duration.ofMillis(30);
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", timeout).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        SettableFuture<Void> work = PreparedStates.bindSingleton(
                scope.cancellationToken(), Futures.immediateVoidFuture(), clock.scheduler());
        TaskExecutionContext task = spy(new TaskExecutionContext(scope, 0, clock.read()));
        TaskExecutionContext previous = TaskExecutionContext.install(task);
        ExecutorService timer = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<Thread> early = new AtomicReference<>();
            Checkpoints.onCancellation(() -> early.set(Thread.currentThread()));
            clock.advanceWithoutFiring(timeout);
            assertThatThrownBy(Checkpoints::checkpoint).isInstanceOf(CheckpointCancellation.class);
            assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
            assertThat(work.isDone()).isFalse();
            assertThat(early.get()).isNull();

            List<Thread> closedOn = new CopyOnWriteArrayList<>();
            AutoCloseable late = () -> closedOn.add(Thread.currentThread());
            CancellationHooks hooks = task.cancellationHooks();
            CancellationHooks gate = mock(CancellationHooks.class, delegatesTo(hooks));
            doReturn(gate).when(task).cancellationHooks();
            // If the late hook becomes visible, let the alarm claim it before the registering thread can recheck.
            doAnswer(call -> {
                        CancellationHooks.Abort registration = hooks.addAbort(late);
                        timer.submit(() -> clock.advance(Duration.ZERO)).get(5, TimeUnit.SECONDS);
                        return registration;
                    })
                    .when(gate)
                    .addAbort(late);

            try (var ignored = Checkpoints.onCancellation(late)) {
                assertThat(closedOn).containsExactly(Thread.currentThread());
                // A locally fired abort need never enter the queue. Deliver the pending alarm in that case.
                timer.submit(() -> clock.advance(Duration.ZERO)).get(5, TimeUnit.SECONDS);
                assertThat(early.get()).isNotNull().isNotSameAs(Thread.currentThread());
                assertThat(work.isCancelled()).isTrue();
                assertThat(closedOn).containsExactly(Thread.currentThread());
            }
        } finally {
            task.closeCancellationHooks();
            TaskExecutionContext.restore(previous);
            timer.shutdownNow();
        }
    }

    @Test
    void aClosedRegistrationNeverRuns() throws Exception {
        MultiTaskContext scope = scope();
        AtomicBoolean closed = new AtomicBoolean();
        runInTask(scope, () -> {
            Checkpoints.Registration registration = Checkpoints.onCancellation(() -> closed.set(true));
            registration.close();
            registration.close();
            scope.cancellationToken().cancel();
        });
        assertThat(closed).isFalse();
    }

    @Test
    void aForgottenRegistrationEndsWhenTheExecutionEnds() throws Exception {
        MultiTaskContext shared = scope();
        AtomicBoolean closed = new AtomicBoolean();
        runInTask(shared, () -> Checkpoints.onCancellation(() -> closed.set(true)));
        // A sibling sharing the batch token later causes the commit.
        shared.cancellationToken().failFastCancel();
        assertThat(closed).isFalse();
    }

    @Test
    void aSuccessfulCommitRunsNoAbort() throws Exception {
        CancellationToken token = CancellationToken.create();
        CancellationHooks hooks = new CancellationHooks(token, "task");
        AtomicBoolean closed = new AtomicBoolean();
        hooks.addAbort(() -> closed.set(true));
        SettableFuture<Integer> member = SettableFuture.create();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            ListenableFuture<?> bound = ScopeJoin.bind(
                    token, ImmutableList.of(member), Futures.immediateFuture(null), timer, JoinPolicy.FAIL_FAST);
            member.set(1);
            assertThat(bound.isDone()).isTrue();
            assertThat(token.state()).isEqualTo(CancellationToken.State.COMPLETED);
            assertThat(closed).isFalse();
        } finally {
            timer.shutdownNow();
            hooks.close();
        }
    }

    @Test
    void anAbortThatThrowsIsLoggedAtFineAndDoesNotEscape() throws Exception {
        Logger logger = Logger.getLogger(CancellationHooks.class.getName());
        List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        Handler handler = collecting(records);
        Level previous = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            MultiTaskContext scope = scope();
            runInTask(scope, () -> {
                Checkpoints.onCancellation(() -> {
                    throw new IllegalStateException("socket already closed");
                });
                scope.cancellationToken().cancel();
            });
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
        assertThat(records).hasSize(1);
        assertThat(records.get(0).getLevel()).isEqualTo(Level.FINE);
        assertThat(records.get(0).getThrown()).isNull();
        assertThat(records.get(0).getMessage())
                .endsWith(IllegalStateException.class.getName())
                .doesNotContain("socket already closed");
    }

    @Test
    void outsideAScopedTaskOnCancellationRegistersNothing() {
        AtomicBoolean closed = new AtomicBoolean();
        Checkpoints.Registration registration = Checkpoints.onCancellation(() -> closed.set(true));
        registration.close();
        assertThat(closed).isFalse();
    }

    @Test
    void aBatchFailFastClosesTheResourceOfASiblingStuckInAnUninterruptibleCall() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            CountDownLatch blocked = new CountDownLatch(1);
            CountDownLatch released = new CountDownLatch(1);
            TaskBatchResult<Integer> batch = runtime.par(ParId.of("io"))
                    .batch("io", Duration.ofSeconds(10))
                    .closeGrace(Duration.ofSeconds(5))
                    .map(Arrays.asList(0, 1), i -> {
                        if (i == 1) {
                            Uninterruptibles.awaitUninterruptibly(blocked);
                            throw new IllegalStateException("sibling failed");
                        }
                        try (Checkpoints.Registration abort = Checkpoints.onCancellation(released::countDown)) {
                            blocked.countDown();
                            // Ignores interrupts: only the abort can end this wait.
                            Uninterruptibles.awaitUninterruptibly(released);
                        }
                        Checkpoints.checkpoint();
                        return i;
                    })
                    .runAll();
            TerminationAssertions.assertCancelled(
                    batch.results().get(0).termination(), CancellationReason.Kind.ABORTED_BY_FAIL_FAST);
            assertThat(batch.executionExitConfirmed()).isTrue();
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void theFailureThatFollowsAnAbortIsLoggedAtFine() throws Exception {
        Logger logger = Logger.getLogger(ExecutionPhaseHintFuture.class.getName());
        List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        Handler handler = collecting(records);
        Level previous = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ManualClock clock = new ManualClock();
        Duration timeout = Duration.ofMillis(100);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), executor)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler())
                .build();
        try {
            AtomicBoolean aborted = new AtomicBoolean();
            TaskBatchResult<Integer> batch = runtime.par(ParId.of("io"))
                    .batch("io", timeout)
                    .closeGrace(Duration.ofSeconds(5))
                    .<Integer, Integer>map(Collections.singletonList(0), i -> {
                        try (Checkpoints.Registration abort = Checkpoints.onCancellation(() -> aborted.set(true))) {
                            // The abort runs before future cancellation. Wait for the timer thread to
                            // finish both steps so the resource failure really is late.
                            CompletableFuture.runAsync(() -> clock.advance(timeout), executor)
                                    .join();
                        }
                        // What a client does when its socket is closed under it.
                        throw new IllegalStateException("stream closed");
                    })
                    .runAll();
            assertThat(aborted).isTrue();
            TerminationAssertions.assertCancelled(
                    batch.results().get(0).termination(), CancellationReason.Kind.DEADLINE_EXCEEDED);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !records.isEmpty());
            assertThat(records.get(0).getLevel()).isEqualTo(Level.FINE);
            assertThat(records.get(0).getThrown()).isNull();
            assertThat(records.get(0).getMessage())
                    .endsWith(IllegalStateException.class.getName())
                    .doesNotContain("stream closed");
        } finally {
            runtime.close();
            executor.shutdownNow();
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
    }

    /**
     * Regression: the abort runs in the commit's listener, before the cascade cancels the execution
     * future, so the guarded call's resource failure can settle the future first. It must still be
     * attributed as the cancellation, not as a user failure. The token is not bound, so no cascade
     * exists at all: the future can only settle from its execution.
     */
    @Test
    void aFailureCausedByAnAbortIsAttributedAsTheCancellation() throws Exception {
        TaskTermination<Integer> termination = settleAfterAbort(() -> {
            throw new IllegalStateException("socket closed");
        });
        // An element reads the request source as its enclosing scope's cancellation.
        TerminationAssertions.assertCancelled(termination, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    @Test
    void anErrorAfterAnAbortStaysAFailure() throws Exception {
        TaskTermination<Integer> termination = settleAfterAbort(() -> {
            throw new AssertionError("broken invariant");
        });
        assertThat(termination.kind()).isEqualTo(TaskTermination.Kind.FAILED);
    }

    /**
     * Regression: the frozen batch result of an element whose aborted call returned a value reads
     * the cancellation, carries no value, and does not trip the result invariants.
     */
    @Test
    void aBatchElementThatReturnsAfterItsAbortFreezesAsCancelled() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(1);
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            SettableFuture<Void> disconnect = SettableFuture.create();
            CountDownLatch registered = new CountDownLatch(1);
            Thread canceller = new Thread(() -> {
                Uninterruptibles.awaitUninterruptibly(registered);
                disconnect.set(null);
            });
            canceller.start();
            CountDownLatch released = new CountDownLatch(1);
            TaskBatchResult<Integer> batch = runtime.par(ParId.of("io"))
                    .batch("io", Duration.ofSeconds(10))
                    .cancelOn(disconnect)
                    .map(Collections.singletonList(0), i -> {
                        Checkpoints.onCancellation(released::countDown);
                        registered.countDown();
                        Uninterruptibles.awaitUninterruptibly(released);
                        return 7;
                    })
                    .runAll();
            canceller.join();
            ImmediateResult<Integer> element = batch.results().get(0);
            TerminationAssertions.assertCancelled(
                    element.termination(), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
            assertThat(element.throwable()).isInstanceOf(LeanCancellationException.class);
            assertThat(batch.completions().get(0)).isNotNull();
            assertThat(java.util.Objects.requireNonNull(batch.completions().get(0))
                            .result())
                    .isNull();
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    /** Regression: a call that returns normally after its resource was closed is not a success. */
    @Test
    void aValueReturnedAfterAnAbortIsAttributedAsTheCancellation() throws Exception {
        TaskTermination<Integer> termination = settleAfterAbort(() -> 7);
        TerminationAssertions.assertCancelled(termination, CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    /**
     * Runs a prepared execution that registers an abort and then runs {@code afterAbort} once the
     * abort has closed its resource; cancels the unbound token; returns the settled termination.
     */
    private static TaskTermination<Integer> settleAfterAbort(java.util.concurrent.Callable<Integer> afterAbort)
            throws Exception {
        MultiTaskContext scope = scope();
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        ExecutionPhaseHintFuture<Integer> future =
                TaskSubmissions.prepare(new TaskExecutionContext(scope, 0, System.nanoTime()), () -> {
                    try (Checkpoints.Registration abort = Checkpoints.onCancellation(closed::countDown)) {
                        registered.countDown();
                        Uninterruptibles.awaitUninterruptibly(closed);
                        return afterAbort.call();
                    }
                });
        Thread worker = new Thread(future);
        worker.start();
        Uninterruptibles.awaitUninterruptibly(registered);
        // A request source, as cancelOn commits it.
        scope.cancellationToken().cancelFromCaller();
        worker.join(5000L);
        assertThat(future.isDone()).isTrue();
        assertThat(future.isCancelled())
                .as("the future settled from its execution, not a cascade")
                .isFalse();
        return Task.settleTermination("task", scope.cancellationToken(), future);
    }

    /**
     * The member whose failure triggers fail-fast keeps its failure even when a sibling's abort
     * ran: an abort only runs after a cancellation is committed, so the aborted sibling's failure
     * is never the trigger, and the group still reports the genuine failure.
     */
    @Test
    void aGroupWithAnAbortedSiblingStillReportsTheTriggeringFailure() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            Par par = runtime.par(ParId.of("io"));
            IllegalStateException business = new IllegalStateException("business failure");
            CountDownLatch registered = new CountDownLatch(1);
            CountDownLatch closed = new CountDownLatch(1);
            TaskKey<Integer> aborted = TaskKey.named("aborted");
            TaskKey<Integer> failing = TaskKey.named("failing");
            TaskGroupResult<Void> result = runtime.group("g", Duration.ofSeconds(10))
                    .closeGrace(Duration.ofSeconds(5))
                    .par(aborted, par, () -> {
                        try (Checkpoints.Registration abort = Checkpoints.onCancellation(closed::countDown)) {
                            registered.countDown();
                            Uninterruptibles.awaitUninterruptibly(closed);
                            throw new IllegalStateException("socket closed");
                        }
                    })
                    .par(failing, par, () -> {
                        Uninterruptibles.awaitUninterruptibly(registered);
                        throw business;
                    })
                    .runAll();
            assertThat(result.termination().kind()).isEqualTo(ScopeTermination.Kind.FAILED);
            assertThatThrownBy(result::orThrow).isSameAs(business);
            assertThat(result.resultOf(aborted).termination().kind()).isEqualTo(TaskTermination.Kind.CANCELLED);
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    /**
     * A group member whose abort holds the group's cancellation until the member's call has
     * returned settles from its execution, not from the cascade. Its value, or its exception, is
     * attributed as the cancellation.
     */
    @Test
    void aGroupMemberThatSettlesAfterItsAbortIsAttributedAsTheCancellation() throws Exception {
        TerminationAssertions.assertCancelled(
                groupMemberAfterAbort(() -> 7), CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
        TerminationAssertions.assertCancelled(
                groupMemberAfterAbort(() -> {
                    throw new IllegalStateException("socket closed");
                }),
                CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE);
    }

    private static TaskTermination<Integer> groupMemberAfterAbort(java.util.concurrent.Callable<Integer> afterAbort)
            throws Exception {
        CountDownLatch memberRan = new CountDownLatch(1);
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
                    @Override
                    protected void afterExecute(Runnable task, @Nullable Throwable failure) {
                        memberRan.countDown();
                    }
                };
        ParRuntime runtime =
                ParRuntime.builder().register(ParId.of("io"), executor).build();
        try {
            SettableFuture<Void> disconnect = SettableFuture.create();
            CountDownLatch registered = new CountDownLatch(1);
            CountDownLatch closed = new CountDownLatch(1);
            AtomicBoolean settledFirst = new AtomicBoolean();
            CountDownLatch abortReturned = new CountDownLatch(1);
            Thread canceller = new Thread(() -> {
                Uninterruptibles.awaitUninterruptibly(registered);
                disconnect.set(null);
            });
            canceller.start();
            TaskKey<Integer> member = TaskKey.named("member");
            TaskGroupResult<Void> result = runtime.group("g", Duration.ofSeconds(10))
                    .closeGrace(Duration.ofSeconds(5))
                    .cancelOn(disconnect)
                    .par(member, runtime.par(ParId.of("io")), () -> {
                        try (Checkpoints.Registration abort = Checkpoints.onCancellation(() -> {
                            closed.countDown();
                            // Holds the commit until the member's execution has settled its future.
                            settledFirst.set(Uninterruptibles.awaitUninterruptibly(memberRan, 5, TimeUnit.SECONDS));
                            abortReturned.countDown();
                        })) {
                            registered.countDown();
                            Uninterruptibles.awaitUninterruptibly(closed);
                            return afterAbort.call();
                        }
                    })
                    .runAll();
            Uninterruptibles.joinUninterruptibly(canceller, 5, TimeUnit.SECONDS);
            assertThat(abortReturned.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(settledFirst).as("the member settled before the cascade").isTrue();
            return result.resultOf(member).termination();
        } finally {
            runtime.close();
            executor.shutdownNow();
        }
    }

    @Test
    void cancellationKeepsTheCallerInterruptAcrossAnAbortDiagnostic() {
        var token = CancellationToken.create();
        var hooks = new CancellationHooks(token, "resource");
        Logger logger = Logger.getLogger(CancellationHooks.class.getName());
        var previous = logger.getFilter();
        try (var log = new FailureLog(CancellationHooks.class, Level.FINE)) {
            logger.setFilter(record -> {
                Thread.interrupted();
                return true;
            });
            hooks.addAbort(() -> {
                throw new IllegalStateException("resource");
            });
            Thread.currentThread().interrupt();
            token.cancel();
            assertThat(Thread.interrupted()).isTrue();
            assertThat(log.messages())
                    .containsExactly(
                            "cancellation abort of task 'resource' failed with java.lang.IllegalStateException");
        } finally {
            logger.setFilter(previous);
            hooks.close();
        }
    }

    @Test
    void aHookWhoseDeliveryFailsDoesNotStopTheOtherHooks() throws Exception {
        CancellationToken token = CancellationToken.create();
        CancellationHooks hooks = new CancellationHooks(token, "task");
        AtomicReference<CancellationHooks.WaitWindow> window = new AtomicReference<>();
        // Hooks fire in registration order: the failing window first, then the abort.
        Thread refusing = new Thread(() -> window.set(hooks.openWindow())) {
            @Override
            public void interrupt() {
                throw new SecurityException("interrupt refused");
            }
        };
        refusing.start();
        refusing.join();
        AtomicBoolean closed = new AtomicBoolean();
        hooks.addAbort(() -> closed.set(true));
        token.cancel();
        assertThat(closed).as("the abort after the failing window still fired").isTrue();
        hooks.close();
    }

    @Test
    void aTimedAdapterThrowsForAnAncestorFailFastThatHasNotReachedItsTokenYet() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken group = new CancellationToken(null, Long.MAX_VALUE, clock.ticker());
        MultiTaskContext member = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("member", Duration.ofSeconds(30)).spec(), 1)
                .cancellationParent(group)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        CancellationToken token = member.cancellationToken();
        CancellationToken child = new CancellationToken(token);
        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        TokenPublicationGate.pauseAfterCommit(CancellationToken.State.FAIL_FAST, group, committed, release, resumed);
        ExecutorService publisher = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch waiting = new CountDownLatch(1);
            var decision = publisher.submit(() -> {
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                group.failFastCancel();
                return true;
            });
            Semaphore unavailable = new Semaphore(0) {
                @Override
                public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
                    waiting.countDown();
                    assertThat(committed.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(token.state()).isEqualTo(CancellationToken.State.RUNNING);
                    clock.advanceWithoutFiring(Duration.ofSeconds(31));
                    throw new InterruptedException("wait interrupted before propagation");
                }
            };
            try {
                assertThatThrownBy(() -> runInTask(
                                member, () -> Checkpoints.checkTryAcquire(unavailable, Duration.ofSeconds(60))))
                        .isInstanceOf(CheckpointCancellation.class)
                        .hasCauseInstanceOf(InterruptedException.class);
                assertThat(Thread.interrupted()).isTrue();
                assertThat(token.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
                assertThat(token.originState()).isEqualTo(CancellationToken.State.FAIL_FAST);
                assertThat(child.state()).isEqualTo(CancellationToken.State.RUNNING);
                assertThat(resumed.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(decision.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(resumed.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(child.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
            assertThat(child.originState()).isEqualTo(CancellationToken.State.FAIL_FAST);
        } finally {
            publisher.shutdownNow();
        }
    }

    @Test
    void aTimedAdapterSeesTheAncestorFailFastDuringDeliveryEvenAfterItsOwnDeadline() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken group = new CancellationToken(null, Long.MAX_VALUE, clock.ticker());
        MultiTaskContext member = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("member", Duration.ofSeconds(30)).spec(), 1)
                .cancellationParent(group)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        Semaphore unavailable = new Semaphore(0);
        CancellationToken memberChild =
                new CancellationToken(member.cancellationToken(), Long.MAX_VALUE, clock.ticker());
        List<CancellationToken.State> atDelivery = new ArrayList<>();
        AtomicBoolean adapterFinishedInsideListener = new AtomicBoolean();
        CountDownLatch adapterDone = new CountDownLatch(1);
        AtomicReference<Boolean> result = new AtomicReference<>();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                runInTask(member, () -> {
                    try {
                        result.set(Checkpoints.checkTryAcquire(unavailable, Duration.ofSeconds(60)));
                    } catch (Throwable failure) {
                        thrown.set(failure);
                    }
                });
            } catch (Exception e) {
                thrown.set(e);
            } finally {
                adapterDone.countDown();
            }
        });
        // Register before the adapter opens its wait window so we can advance the clock
        // and wake the worker while delivery is paused. Assert the observations afterwards
        // because the token isolates listener failures.
        member.cancellationToken().addStateListener(state -> {
            atDelivery.add(group.state());
            atDelivery.add(member.cancellationToken().state());
            atDelivery.add(memberChild.state());
            clock.advanceWithoutFiring(Duration.ofSeconds(31));
            worker.interrupt();
            adapterFinishedInsideListener.set(Uninterruptibles.awaitUninterruptibly(adapterDone, 10, TimeUnit.SECONDS));
        });
        worker.start();
        try {
            await().atMost(5, TimeUnit.SECONDS).until(unavailable::hasQueuedThreads);
            group.failFastCancel();
        } finally {
            unavailable.release();
            worker.join(5000L);
        }
        assertThat(worker.isAlive()).isFalse();
        assertThat(atDelivery)
                .containsExactly(
                        CancellationToken.State.FAIL_FAST,
                        CancellationToken.State.PROPAGATED_CANCELLED,
                        CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(adapterFinishedInsideListener).isTrue();
        assertThat(result.get())
                .as("timed adapter reported a timeout for the group's fail-fast")
                .isNull();
        assertThat(thrown.get())
                .isInstanceOf(CheckpointCancellation.class)
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(member.cancellationToken().state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(member.cancellationToken().originState()).isEqualTo(CancellationToken.State.FAIL_FAST);
        assertThat(memberChild.state()).isEqualTo(CancellationToken.State.PROPAGATED_CANCELLED);
        assertThat(memberChild.originState()).isEqualTo(CancellationToken.State.FAIL_FAST);
    }

    // ---- wait windows ----

    @Test
    void aNonDeadlineCancellationWakesAWaitingAdapterThroughItsWindow() throws Exception {
        MultiTaskContext scope = scope();
        Throwable thrown = blockThenCancel(
                scope,
                () -> Checkpoints.checkTake(new ArrayBlockingQueue<Integer>(1)),
                scope.cancellationToken()::cancel);
        assertThat(thrown).isInstanceOf(CheckpointCancellation.class).hasCauseInstanceOf(InterruptedException.class);
    }

    @Test
    void aNonDeadlineCancellationMakesATimedAdapterThrowRatherThanReportATimeout() throws Exception {
        MultiTaskContext scope = scope();
        Throwable thrown = blockThenCancel(
                scope,
                () -> Checkpoints.checkTryAcquire(new Semaphore(0), Duration.ofSeconds(20)),
                scope.cancellationToken()::failFastCancel);
        assertThat(thrown).isInstanceOf(CheckpointCancellation.class);
    }

    @Test
    void anInterruptSentThroughAWindowLandsBeforeTheAdapterReturns() throws Exception {
        MultiTaskContext scope = scope();
        BlockingQueue<Integer> queue = new ArrayBlockingQueue<>(1);
        CountDownLatch interruptEntered = new CountDownLatch(1);
        CountDownLatch releaseInterrupt = new CountDownLatch(1);
        AtomicReference<Integer> taken = new AtomicReference<>();
        AtomicBoolean interruptedOnReturn = new AtomicBoolean();
        AtomicBoolean returned = new AtomicBoolean();
        HeldInterruptThread worker = new HeldInterruptThread(interruptEntered, releaseInterrupt, () -> {
            try {
                runInTask(scope, () -> {
                    try {
                        taken.set(Checkpoints.checkTake(queue));
                    } catch (LeanCancellationException cancelled) {
                        taken.set(-1);
                    }
                    returned.set(true);
                    interruptedOnReturn.set(Thread.interrupted());
                });
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        worker.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> worker.getState() == Thread.State.TIMED_WAITING);
        // The canceller wins the window and is held between INTERRUPTING and INTERRUPTED.
        Thread canceller = new Thread(scope.cancellationToken()::cancel);
        canceller.start();
        assertThat(interruptEntered.await(5, TimeUnit.SECONDS)).isTrue();
        // The awaited event arrives while the interrupt is still in flight.
        queue.add(7);
        Thread.sleep(100L);
        assertThat(returned)
                .as("adapter returned while its window interrupt was in flight")
                .isFalse();
        releaseInterrupt.countDown();
        worker.join(5000L);
        canceller.join(5000L);
        assertThat(returned).isTrue();
        assertThat(interruptedOnReturn)
                .as("the window interrupt landed inside the adapter call")
                .isTrue();
    }

    @Test
    void aWindowClosedBeforeTheCancellationSendsNoInterrupt() throws Exception {
        BlockingQueue<Integer> queue = new ArrayBlockingQueue<>(1);
        CompletableFuture<Integer> done = CompletableFuture.completedFuture(7);
        List<ThrowingAdapter> adapters = Arrays.asList(
                () -> {
                    queue.add(7);
                    assertThat(Checkpoints.checkTake(queue)).isEqualTo(7);
                },
                () -> assertThat(Checkpoints.checkTryAcquire(new Semaphore(1), Duration.ofSeconds(5)))
                        .isTrue(),
                () -> assertThat(Checkpoints.checkGet(done)).isEqualTo(7),
                () -> assertThat(Checkpoints.checkGet(done, Duration.ofSeconds(5)))
                        .isEqualTo(7));
        for (ThrowingAdapter adapter : adapters) {
            MultiTaskContext scope = scope();
            AtomicBoolean interruptedLater = new AtomicBoolean();
            runInTask(scope, () -> {
                try {
                    adapter.call();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                Thread canceller = new Thread(scope.cancellationToken()::cancel);
                canceller.start();
                Uninterruptibles.joinUninterruptibly(canceller);
                interruptedLater.set(Thread.currentThread().isInterrupted());
            });
            assertThat(interruptedLater).as("a closed window sent an interrupt").isFalse();
        }
    }

    @Test
    void anExecutionThatUsedAnAdapterLeavesNoListenerOnItsToken() throws Exception {
        MultiTaskContext scope = scope();
        int before = scope.cancellationToken().stateListenerCount();
        AtomicInteger during = new AtomicInteger();
        runInTask(scope, () -> {
            Checkpoints.checkSleep(Duration.ofMillis(1));
            Checkpoints.onCancellation(() -> {});
            during.set(scope.cancellationToken().stateListenerCount());
        });
        assertThat(during.get()).as("listeners while the execution runs").isGreaterThan(before);
        assertThat(scope.cancellationToken().stateListenerCount()).isEqualTo(before);
    }

    /**
     * Two aborts are still queued when the commit starts firing them. The first one blocks the
     * commit while the execution exits; the other one must then not run.
     */
    @Test
    void anAbortStillQueuedWhenTheExecutionExitsDoesNotRun() throws Exception {
        MultiTaskContext scope = scope();
        CountDownLatch firstRunning = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        AtomicInteger ranAfterExit = new AtomicInteger();
        AutoCloseable abort = () -> {
            if (started.getAndIncrement() == 0) {
                firstRunning.countDown();
                Uninterruptibles.awaitUninterruptibly(releaseFirst);
            } else {
                ranAfterExit.incrementAndGet();
            }
        };
        Thread canceller = new Thread(() -> scope.cancellationToken().cancel());
        try {
            runInTask(scope, () -> {
                Checkpoints.onCancellation(abort);
                Checkpoints.onCancellation(abort);
                canceller.start();
                Verify.verify(Uninterruptibles.awaitUninterruptibly(firstRunning, 5, TimeUnit.SECONDS));
            });
        } finally {
            releaseFirst.countDown();
            Uninterruptibles.joinUninterruptibly(canceller, 5, TimeUnit.SECONDS);
        }
        assertThat(canceller.isAlive()).isFalse();
        assertThat(ranAfterExit).as("aborts run after the execution exited").hasValue(0);
    }

    /** Each abort closes the other's registration, so exactly one of them runs. */
    @Test
    void aRegistrationClosedByAnotherAbortDuringTheCommitDoesNotRun() throws Exception {
        MultiTaskContext scope = scope();
        AtomicReference<Checkpoints.@Nullable Registration> first = new AtomicReference<>();
        AtomicReference<Checkpoints.@Nullable Registration> second = new AtomicReference<>();
        AtomicInteger runs = new AtomicInteger();
        runInTask(scope, () -> {
            first.set(Checkpoints.onCancellation(() -> {
                runs.incrementAndGet();
                Verify.verifyNotNull(second.get()).close();
            }));
            second.set(Checkpoints.onCancellation(() -> {
                runs.incrementAndGet();
                Verify.verifyNotNull(first.get()).close();
            }));
            scope.cancellationToken().cancel();
        });
        assertThat(runs).hasValue(1);
    }

    /** Execution exit releases every registration, including ones the task kept, and admits no more. */
    @Test
    void executionExitReleasesEveryRegistrationAndAdmitsNoMore() {
        CancellationHooks hooks = new CancellationHooks(CancellationToken.create(), "task");
        Checkpoints.Registration kept = hooks.addAbort(() -> {});
        hooks.addAbort(() -> {});
        hooks.openWindow();
        assertThat(hooks.registeredHookCount()).isEqualTo(3);
        hooks.close();
        assertThat(hooks.registeredHookCount()).as("hooks retained after exit").isZero();
        assertThatThrownBy(() -> hooks.addAbort(() -> {})).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> hooks.abortNow(() -> {})).isInstanceOf(IllegalStateException.class);
        kept.close();
    }

    /** Runs {@code adapter} in a task on a new thread, cancels with {@code cancel} once it waits. */
    private static @Nullable Throwable blockThenCancel(MultiTaskContext scope, ThrowingAdapter adapter, Runnable cancel)
            throws Exception {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                runInTask(scope, () -> {
                    try {
                        adapter.call();
                    } catch (Throwable failure) {
                        thrown.set(failure);
                    }
                });
            } catch (Exception e) {
                thrown.set(e);
            }
        });
        worker.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> worker.getState() == Thread.State.TIMED_WAITING);
        cancel.run();
        worker.join(5000L);
        assertThat(worker.isAlive()).isFalse();
        return thrown.get();
    }

    @FunctionalInterface
    private interface ThrowingAdapter {
        void call() throws Exception;
    }

    /** A thread whose {@code interrupt()} holds its caller until released, then interrupts. */
    private static final class HeldInterruptThread extends Thread {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        HeldInterruptThread(CountDownLatch entered, CountDownLatch release, Runnable body) {
            super(body);
            this.entered = entered;
            this.release = release;
        }

        @Override
        public void interrupt() {
            entered.countDown();
            Uninterruptibles.awaitUninterruptibly(release);
            super.interrupt();
        }
    }

    private static Handler collecting(List<LogRecord> records) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
    }

    private static MultiTaskContext scope() {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout("task", Duration.ofSeconds(30)).spec(), 1));
    }

    @SuppressWarnings("NullAway")
    private static void runInTask(MultiTaskContext context, Runnable action) throws Exception {
        new ScopedCallable<Void>(new TaskExecutionContext(context, 0, System.nanoTime()), () -> {
                    action.run();
                    return null;
                })
                .call();
    }
}

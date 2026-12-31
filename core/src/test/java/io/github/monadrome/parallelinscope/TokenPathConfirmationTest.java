package io.github.monadrome.parallelinscope;

import static io.github.monadrome.parallelinscope.CancellationToken.State.COMPLETED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.PROPAGATED_CANCELLED;
import static io.github.monadrome.parallelinscope.CancellationToken.State.RUNNING;
import static io.github.monadrome.parallelinscope.CancellationToken.State.TIMEOUT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.base.Ticker;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TokenPathConfirmationTest {
    @Test
    void aShorterChildKeepsExpiryConfirmedAfterCapping() {
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        var clock = new ManualClock();
        clock.advanceWithoutFiring(Duration.ofNanos(cutoff - 10));
        var parent = new CancellationToken(null, cutoff, clock.ticker(), clock.scheduler());
        var keeper = new CancellationToken(parent);
        var work = PreparedStates.bindSingleton(keeper, Futures.immediateVoidFuture(), clock.scheduler());
        var completed = PreparedStates.bindSingleton(parent, Futures.immediateVoidFuture(), clock.scheduler());
        assertTrue(completed.set(null));
        assertEquals(COMPLETED, parent.state());
        var child = new CancellationToken(parent, cutoff - 2);

        clock.advance(Duration.ofNanos(10));
        assertTrue(work.isCancelled());
        clock.advanceWithoutFiring(Duration.ofNanos(3));

        assertEquals(Duration.ZERO, child.remaining());
        var nested = PreparedStates.bindSingleton(child, Futures.immediateVoidFuture(), clock.scheduler());
        assertTrue(nested.isCancelled());
        assertEquals(TIMEOUT, child.state());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void aZeroWaitSampleCannotTurnIntoAnUnboundedWait() {
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        for (boolean timed : List.of(false, true)) {
            Ticker ticker = new Ticker() {
                int reads;

                @Override
                public long read() {
                    if (++reads == 1) {
                        return cutoff - 1;
                    }
                    return reads == 2 ? cutoff : Long.MIN_VALUE;
                }
            };
            var unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("wait").spec(), 1)
                    .deadlineCeilingNanos(cutoff)
                    .ticker(ticker)
                    .resolutionTimeNanos(0));
            var task = new TaskExecutionContext(unit, 0, 0);
            var previous = TaskExecutionContext.install(task);
            var latch = new CountDownLatch(1) {
                @Override
                public boolean await(long delay, TimeUnit unit) {
                    assertEquals(0L, delay);
                    return false;
                }

                @Override
                public void await() {
                    throw new AssertionError("unbounded retry after the cutoff");
                }
            };
            try {
                if (timed) {
                    assertFalse(Checkpoints.checkAwait(latch, Duration.ofSeconds(10)));
                } else {
                    var cancellation = assertThrows(CheckpointCancellation.class, () -> Checkpoints.checkAwait(latch));
                    assertThat(cancellation).hasMessageContaining("deadline expired");
                }
                assertEquals(TIMEOUT, unit.cancellationToken().state());
            } finally {
                task.closeCancellationHooks();
                TaskExecutionContext.restore(previous);
            }
        }
    }

    @Test
    void aNestedGroupReportsTheConfirmedCutoffAfterClockWrap() throws Exception {
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        try (var fixture = new GroupScheduleFixture()) {
            var outer = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("outer").spec(), 1)
                    .deadlineCeilingNanos(cutoff)
                    .ticker(fixture.clock.ticker()));
            var task = new TaskExecutionContext(outer, 0, 0);
            var previous = TaskExecutionContext.install(task);
            try {
                fixture.clock.advanceWithoutFiring(Duration.ofNanos(cutoff));
                assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint);
                fixture.clock.advanceWithoutFiring(Duration.ofNanos(2));
                var timeout = Duration.ofNanos(7);
                var unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                                BatchOptions.timeout("inner", timeout).spec(), 1)
                        .structuralParent(outer));
                var result = fixture.runtime
                        .group("late group", timeout)
                        .par(GroupScheduleFixture.FIRST, fixture.direct, () -> "unused")
                        .runAll();
                var empty = fixture.runtime.group("late empty", timeout).runAll();
                assertAll(
                        () -> assertEquals(cutoff, unit.cancellationToken().deadlineNanos()),
                        () -> assertEquals(Duration.ZERO, unit.remaining()),
                        () -> assertEquals(
                                cutoff, unit.forSnapshot(2).cancellationToken().deadlineNanos()),
                        () -> assertEquals(cutoff, result.deadlineNanos()),
                        () -> assertEquals(cutoff, empty.deadlineNanos()),
                        () -> assertTrue(fixture.handoffs.isEmpty()));
            } finally {
                task.closeCancellationHooks();
                TaskExecutionContext.restore(previous);
            }
        }
    }

    @Test
    void completedInlineWorkStillOwesItsSubmissionAtRollback() throws Exception {
        var clock = new ManualClock();
        var token = new CancellationToken(null, 7, clock.ticker());
        var value = Futures.immediateFuture(42);
        var submission = new SettlementPromise();
        var all = ScopeJoin.bind(token, List.of(value), submission, clock.scheduler());
        assertEquals(COMPLETED, token.state());
        assertFalse(submission.isDone());
        assertEquals(1, clock.pendingHandles());

        token.cancelForStartupFailure();

        assertTrue(submission.wasInterrupted());
        assertTrue(all.isCancelled());
        assertEquals(COMPLETED, token.state());
        assertEquals(42, Futures.getDone(value));
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void checkpointConfirmsEveryLiveLevelBeforeReturningTrue() {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
        var middle = new CancellationToken(parent);
        var nested = new CancellationToken(middle);
        var work = PreparedStates.bindSingleton(nested, Futures.immediateVoidFuture(), clock.scheduler());
        clock.advanceWithoutFiring(Duration.ofNanos(7));
        parent.confirmDeadline();
        assertEquals(TIMEOUT, parent.state());
        assertEquals(RUNNING, middle.state());
        assertEquals(RUNNING, nested.state());

        assertTrue(nested.confirmCancellation());
        assertEquals(PROPAGATED_CANCELLED, middle.state());
        assertEquals(PROPAGATED_CANCELLED, nested.state());
        assertEquals(TIMEOUT, nested.originState());
        assertFalse(work.isDone());
        clock.advance(Duration.ZERO);
        assertTrue(work.isCancelled());
    }

    @Test
    void sharedAlarmAbortsTheNestedResourceBeforeInterruptingTheOuterWindow() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            var observations = worker.submit(() -> {
                var clock = new ManualClock();
                var outer = new CancellationToken(null, 7, clock.ticker(), clock.scheduler());
                var child = new CancellationToken(outer);
                var work = PreparedStates.bindSingleton(child, Futures.immediateVoidFuture(), clock.scheduler());
                var waiting = new CancellationHooks(outer, "outer");
                var nested = new CancellationHooks(child, "inline");
                var interrupted = new ArrayList<Boolean>();
                try (var window = waiting.openWindow();
                        var abort = nested.addAbort(
                                () -> interrupted.add(Thread.currentThread().isInterrupted()))) {
                    clock.advance(Duration.ofNanos(7));
                    interrupted.add(Thread.currentThread().isInterrupted());
                    assertTrue(work.isCancelled());
                    assertEquals(TIMEOUT, outer.state());
                    assertEquals(PROPAGATED_CANCELLED, child.state());
                } finally {
                    nested.close();
                    waiting.close();
                }
                return interrupted;
            });
            assertEquals(List.of(false, true), observations.get(5, SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void enclosingCancellationReleasesAChildWhoseOwnListenerIsStillRunning() {
        var pair = PreparedStates.parentChild();
        var counts = new ArrayList<Integer>();
        pair.child().addStateListener(state -> {
            counts.add(pair.parent().linkedChildCount());
            pair.parent().cancel();
            counts.add(pair.parent().linkedChildCount());
        });

        pair.child().cancel();

        assertEquals(List.of(1, 0), counts);
        assertEquals(CancellationToken.State.CANCELLED, pair.child().state());
    }

    @Test
    void aCompetingAlarmCannotReenterTheWinningCallbackPass() {
        var clock = new ManualClock();
        var group = new CancellationToken(null, 11, clock.ticker(), clock.scheduler());
        var member = new CancellationToken(group, 7);
        member.escalateTimeoutToGroup();
        var groupWork = PreparedStates.bindSingleton(group, Futures.immediateVoidFuture(), clock.scheduler());
        var task = PreparedStates.bindSingleton(member, Futures.immediateVoidFuture(), clock.scheduler());
        var hooks = new CancellationHooks(member, "member");
        var events = new ArrayList<String>();
        AutoCloseable callback = () -> {
            events.add("begin");
            if (events.size() == 1) {
                clock.advance(Duration.ofNanos(4));
            }
            events.add("end");
        };
        try (var one = hooks.addAbort(callback);
                var two = hooks.addAbort(callback)) {
            clock.advance(Duration.ofNanos(7));
            assertEquals(List.of("begin", "end", "begin", "end"), events);
            assertTrue(groupWork.isCancelled());
            assertTrue(task.isCancelled());
            assertEquals(TIMEOUT, group.state());
            assertEquals(TIMEOUT, member.state());
        } finally {
            hooks.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCallerLimitCannotHideAShorterMembersTimeout(boolean timed) {
        var ticker = new Ticker() {
            int reads;

            @Nullable
            Runnable onWait;

            @Override
            public long read() {
                // Let the entry check pass. Confirm the other member's timeout
                // as the adapter samples the budget for its first JDK wait.
                if (onWait != null && ++reads == 2) {
                    onWait.run();
                }
                return reads < 2 ? 0 : 30;
            }
        };
        var group = new CancellationToken(null, 100, ticker);
        var shorter = new CancellationToken(group, 30);
        shorter.escalateTimeoutToGroup();
        var unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.inheritTimeout("waiting").spec(), 1)
                .cancellationParent(group)
                .deadlineCeilingNanos(100));
        var task = new TaskExecutionContext(unit, 0, 0);
        var previous = TaskExecutionContext.install(task);
        try {
            ticker.onWait = shorter::confirmDeadline;
            CheckpointCancellation cancellation;
            if (timed) {
                cancellation = assertThrows(
                        CheckpointCancellation.class,
                        () -> Checkpoints.checkAwait(new CountDownLatch(1), Duration.ZERO));
            } else {
                cancellation = assertThrows(CheckpointCancellation.class, () -> Checkpoints.checkSleep(Duration.ZERO));
            }
            assertThat(cancellation.getMessage()).doesNotContain("deadline expired");
            assertEquals(TIMEOUT, shorter.state());
            assertEquals(TIMEOUT, group.state());
            assertEquals(PROPAGATED_CANCELLED, unit.cancellationToken().state());
            assertFalse(unit.cancellationToken().deadlineExpired());
        } finally {
            task.closeCancellationHooks();
            TaskExecutionContext.restore(previous);
        }
    }

    @Test
    void anUnsuccessfulCallerWaitCannotHideCancellationWhileAnAbortIsRunning() throws Exception {
        for (boolean expired : List.of(false, true)) {
            var clock = new ManualClock();
            var scopeBudget = Duration.ofSeconds(1);
            var parent = new CancellationToken(null, scopeBudget.toNanos(), clock.ticker());
            var unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("child").spec(), 1)
                    .cancellationParent(parent)
                    .deadlineCeilingNanos(scopeBudget.toNanos()));
            var task = new TaskExecutionContext(unit, 0, 0);
            var previous = TaskExecutionContext.install(task);
            var signal = SettableFuture.<Void>create();
            parent.cancelOn(signal);
            var broadcaster = Executors.newSingleThreadExecutor();
            var insideAbort = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var delivered = new CompletableFuture<Boolean>();
            var latch = new CountDownLatch(1) {
                @Override
                public boolean await(long timeout, TimeUnit timeUnit) throws InterruptedException {
                    broadcaster.execute(() -> delivered.complete(signal.set(null)));
                    assertTrue(insideAbort.await(5, SECONDS));
                    if (expired) {
                        clock.advanceWithoutFiring(scopeBudget);
                    }
                    return super.await(timeout, timeUnit);
                }
            };
            try (var ignored = Checkpoints.onCancellation(() -> {
                insideAbort.countDown();
                release.await(10, SECONDS);
            })) {
                assertThrows(
                        CheckpointCancellation.class, () -> Checkpoints.checkAwait(latch, 50, TimeUnit.MILLISECONDS));
                assertEquals(PROPAGATED_CANCELLED, unit.cancellationToken().state());
                assertEquals(
                        CancellationToken.State.CANCELLED,
                        unit.cancellationToken().originState());
                assertFalse(delivered.isDone());
            } finally {
                release.countDown();
                task.closeCancellationHooks();
                TaskExecutionContext.restore(previous);
                broadcaster.shutdown();
                assertTrue(broadcaster.awaitTermination(5, SECONDS));
            }
            assertTrue(delivered.get(5, SECONDS));
        }
    }

    @Test
    void reentrantRollbackLeavesTheClaimedChildNotificationToTheParent() {
        var pair = PreparedStates.parentChild();
        var calls = new ArrayList<String>();
        pair.parent().addStateListener(state -> {
            calls.add("parent");
            pair.child().cancelForStartupFailure();
            calls.add("resume");
        });
        pair.child().addStateListener(state -> calls.add("child"));

        pair.parent().cancel();

        assertEquals(List.of("parent", "resume", "child"), calls);
        assertEquals(PROPAGATED_CANCELLED, pair.child().state());
        assertEquals(0, pair.parent().linkedChildCount());
    }

    @Test
    void startupRecoveryCanDeliverARequestPausedAfterPublication() throws Exception {
        var token = CancellationToken.create();
        var request = SettableFuture.<Void>create();
        token.cancelOn(request);
        var work = PreparedStates.bindSingleton(token, Futures.immediateVoidFuture(), new ManualClock().scheduler());
        var published = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var resumed = new CompletableFuture<Boolean>();
        var notifications = new ArrayList<Boolean>();
        token.addStateListener(state -> notifications.add(work.isDone()));
        TokenPublicationGate.pauseAfterCommit(CancellationToken.State.CANCELLED, token, published, release, resumed);
        var caller = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> signal = caller.submit(() -> request.set(null));
            assertTrue(published.await(5, SECONDS));
            assertTrue(notifications.isEmpty());
            token.cancelForStartupFailure();
            assertTrue(work.isCancelled());
            release.countDown();
            assertTrue(resumed.get(5, SECONDS));
            assertTrue(signal.get(5, SECONDS));
            assertTrue(token.cancelledByCaller());
            assertEquals(List.of(false), notifications);
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void startupRecoveryDeliversTheMemberAbortBeforeTheGroupBroadcast() {
        ManualClock clock = new ManualClock();
        CancellationToken group = new CancellationToken(null, 1, clock.ticker(), clock.scheduler());
        CancellationToken member = new CancellationToken(group);
        SettableFuture<Void> work =
                PreparedStates.bindSingleton(group, Futures.immediateVoidFuture(), clock.scheduler());
        List<CancellationToken.State> notifications = new ArrayList<>();
        member.addStateListener(notifications::add);

        // Startup can fail after the group publishes expiry but before the timer visits its members.
        clock.advanceWithoutFiring(Duration.ofNanos(1));
        group.confirmDeadline();
        assertEquals(TIMEOUT, group.state());
        assertEquals(RUNNING, member.state());
        assertTrue(notifications.isEmpty());

        member.cancelForStartupFailure();
        assertEquals(PROPAGATED_CANCELLED, member.state());
        assertEquals(TIMEOUT, member.originState());
        assertEquals(List.of(PROPAGATED_CANCELLED), notifications);
        assertFalse(work.isDone());

        clock.advance(Duration.ZERO);
        assertTrue(work.isCancelled());
        assertEquals(List.of(PROPAGATED_CANCELLED), notifications);
    }

    @Test
    void completionDuringPathConfirmationLeavesTheNestedScopeItsOwnDeadline() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken outer = new CancellationToken(null, 1, clock.ticker(), clock.scheduler());
        CancellationToken branch = new CancellationToken(outer);
        CancellationToken middle = new CancellationToken(branch);
        CancellationToken nested = new CancellationToken(middle);
        SettableFuture<Void> outerWork =
                PreparedStates.bindSingleton(outer, Futures.immediateVoidFuture(), clock.scheduler());
        SettableFuture<String> task =
                PreparedStates.bindAwaitingAll(middle, 1, clock.scheduler()).get(0);
        SettableFuture<Void> nestedWork =
                PreparedStates.bindSingleton(nested, Futures.immediateVoidFuture(), clock.scheduler());

        CountDownLatch committed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> resumed = new CompletableFuture<>();
        TokenPublicationGate.pauseAfterCommit(PROPAGATED_CANCELLED, branch, committed, release, resumed);
        clock.advanceWithoutFiring(Duration.ofNanos(1));
        outer.confirmDeadline();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> confirmed = worker.submit(nested::confirmCancellation);
            assertTrue(committed.await(5, SECONDS));
            // The path already includes middle. Its last future can settle under AWAIT_ALL
            // while the execution that opened the nested scope is still running.
            assertEquals(RUNNING, middle.state());
            assertEquals(1, middle.linkedChildCount());
            assertTrue(task.cancel(true));
            assertEquals(COMPLETED, middle.state());
            assertEquals(0, middle.linkedChildCount());

            release.countDown();
            assertTrue(resumed.get(5, SECONDS));
            assertFalse(confirmed.get(5, SECONDS));
            assertEquals(RUNNING, nested.state());
            assertFalse(nestedWork.isDone());
            assertEquals(1, outer.linkedChildCount());

            clock.advance(Duration.ZERO);
            assertTrue(outerWork.isCancelled());
            assertEquals(0, outer.linkedChildCount());
            assertEquals(COMPLETED, middle.state());
            assertEquals(TIMEOUT, nested.state());
            assertTrue(nestedWork.isCancelled());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void aLateExplicitBudgetCannotReviveExpiryAfterParentCompletion() {
        var clock = new ManualClock();
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        var parent = new CancellationToken(null, cutoff, clock.ticker(), clock.scheduler());
        var live = new CancellationToken(parent);
        var pending = PreparedStates.bindSingleton(live, Futures.immediateVoidFuture(), clock.scheduler());
        ScopeJoin.bind(
                parent, List.of(Futures.immediateVoidFuture()), Futures.immediateVoidFuture(), clock.scheduler());
        assertEquals(COMPLETED, parent.state());
        clock.advance(Duration.ofNanos(cutoff));
        assertTrue(pending.isCancelled());
        assertEquals(TIMEOUT, live.state());

        // The next relative timeout produces a numerically earlier cutoff on the other side of wrap.
        clock.advanceWithoutFiring(Duration.ofNanos(2));
        long requested = MultiTaskContext.resolveDeadlineNanos(Duration.ofNanos(7), cutoff, clock.read());
        assertTrue(requested < cutoff);
        var late = new CancellationToken(parent, requested);
        assertEquals(cutoff, late.deadlineNanos());
        assertEquals(Duration.ZERO, late.remaining());
        var task = PreparedStates.bindSingleton(late, Futures.immediateVoidFuture(), clock.scheduler());
        assertTrue(task.isCancelled());
        assertEquals(TIMEOUT, late.state());
        assertEquals(COMPLETED, parent.state());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void expiryDuringATickerReadSurvivesSignedWrap() {
        var clock = new ManualClock();
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        var ticker = new Ticker() {
            boolean crossCutoff;

            @Override
            public long read() {
                if (crossCutoff) {
                    crossCutoff = false;
                    clock.advance(Duration.ofNanos(cutoff));
                    clock.advanceWithoutFiring(Duration.ofNanos(2));
                }
                return clock.read();
            }
        };
        var token = new CancellationToken(null, cutoff, ticker, clock.scheduler());
        var task = PreparedStates.bindSingleton(token, Futures.immediateVoidFuture(), clock.scheduler());

        ticker.crossCutoff = true;
        Duration remaining = token.remaining();

        assertTrue(task.isCancelled());
        assertEquals(Long.MIN_VALUE, clock.read());
        assertEquals(Duration.ZERO, remaining);
    }

    @Test
    void defaultCleanupCannotRegainTimeAfterConfirmedExpiry() {
        var clock = new ManualClock();
        var token = new CancellationToken(null, Deadlines.LATEST_FINITE_DEADLINE, clock.ticker(), clock.scheduler());
        clock.advanceWithoutFiring(Duration.ofNanos(Deadlines.LATEST_FINITE_DEADLINE));
        token.confirmDeadline();
        clock.advanceWithoutFiring(Duration.ofNanos(2));

        assertEquals(Long.MIN_VALUE, clock.read());
        assertEquals(Duration.ZERO, token.remaining());
        assertEquals(0L, ExecutionExitTracker.closeGraceBudgetNanos(null, token));
        assertEquals(7L, ExecutionExitTracker.closeGraceBudgetNanos(Duration.ofNanos(7), token));
    }

    @Test
    void confirmedExpirySurvivesTheSignedClockWrapForEveryInheritingScope() {
        ManualClock clock = new ManualClock();
        long cutoff = Deadlines.LATEST_FINITE_DEADLINE;
        CancellationToken parent = new CancellationToken(null, cutoff, clock.ticker(), clock.scheduler());
        CancellationToken child = new CancellationToken(parent);
        clock.advanceWithoutFiring(Duration.ofNanos(cutoff));
        assertTrue(child.deadlineExpired());
        child.confirmDeadline();
        assertEquals(TIMEOUT, parent.state());

        // Two forward ticks cross the signed range. A fresh subtraction would revive the budget.
        clock.advanceWithoutFiring(Duration.ofNanos(2));
        assertEquals(Long.MIN_VALUE, clock.read());
        assertEquals(Duration.ZERO, parent.remaining());
        assertEquals(Duration.ZERO, child.remaining());
    }
}

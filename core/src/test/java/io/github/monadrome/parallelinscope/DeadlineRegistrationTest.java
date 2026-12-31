package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Ticker;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DeadlineRegistrationTest {
    @Test
    void aFailedAlarmAllocationCannotStrandTheNextRegistration() throws Exception {
        var clock = new ManualClock();
        var parent = new CancellationToken(null, 7, clock.ticker());
        var failed = new CancellationToken(parent);
        var unavailable = new OutOfMemoryError("alarm allocation failed");
        // Fail construction itself, before any scheduler call can fail.
        var alarm = Class.forName(Deadline.class.getName() + "$Alarm");
        try (var ignored = mockConstruction(alarm, (value, context) -> {
            throw unavailable;
        })) {
            assertThatThrownBy(() -> ScopeJoin.bind(
                            failed, List.of(SettableFuture.create()), Futures.immediateVoidFuture(), clock.scheduler()))
                    .hasRootCause(unavailable);
        } finally {
            failed.releaseDeadline();
        }
        var sibling = new CancellationToken(parent);
        var work = SettableFuture.<Void>create();
        bindOnAnotherThread(sibling, work, clock);
        assertEquals(1, clock.pendingHandles());
        assertTrue(work.set(null));
        assertEquals(State.COMPLETED, sibling.state());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void aChildJoiningAnActiveAlarmRechecksExpiryBeforeAcceptingSuccess() {
        var clock = new ManualClock();
        Ticker ticker = mock(Ticker.class);
        var parent = new CancellationToken(null, 7, ticker);
        var child = new CancellationToken(parent);
        var parentWork = SettableFuture.<Void>create();
        var ready = Futures.immediateVoidFuture();
        ScopeJoin.bind(parent, List.of(parentWork), ready, clock.scheduler());
        assertEquals(1, clock.pendingHandles());

        // The first bind check sees time left. Joining the live alarm skips timer installation
        // and its final clock sample, so registration must catch the cutoff itself.
        when(ticker.read()).thenReturn(6L, 7L);
        var submission = SettableFuture.<Void>create();
        var work = ScopeJoin.bind(child, List.of(ready), submission, clock.scheduler());

        assertEquals(State.TIMEOUT, parent.state());
        assertEquals(State.PROPAGATED_CANCELLED, child.state());
        assertTrue(submission.isCancelled());
        assertTrue(work.isCancelled());
        assertFalse(parentWork.isDone());
        clock.advance(Duration.ofNanos(7));
        assertTrue(parentWork.isCancelled());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void aZeroSchedulingDelayCannotReviveAcrossClockWrap() {
        long due = Deadlines.LATEST_FINITE_DEADLINE;
        Ticker ticker = mock(Ticker.class);
        // The initial bind and registration see time left. The delay sample reaches equality.
        when(ticker.read()).thenReturn(due - 1, due - 1, due, Long.MIN_VALUE);
        var clock = new ManualClock();
        var token = new CancellationToken(null, due, ticker);
        var ready = Futures.immediateVoidFuture();

        ScopeJoin.bind(token, List.of(ready), ready, clock.scheduler());

        assertEquals(State.TIMEOUT, token.state());
        assertTrue(token.remaining().isZero());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void aSlowRejectionCannotExtendTheSharedFallbackDeadline() {
        var clock = new ManualClock();
        var primary = mock(ScheduledExecutorService.class);
        when(primary.schedule(any(Runnable.class), eq(100L), eq(TimeUnit.NANOSECONDS)))
                .thenAnswer(ignored -> {
                    clock.advanceWithoutFiring(Duration.ofNanos(90));
                    throw new RejectedExecutionException();
                });
        var parent = new CancellationToken(null, 100, clock.ticker(), primary);
        var first = new CancellationToken(parent);
        var second = new CancellationToken(parent);
        var one = SettableFuture.<Void>create();
        var two = SettableFuture.<Void>create();
        var ready = Futures.immediateVoidFuture();

        ScopeJoin.bind(first, List.of(one), ready, clock.scheduler());
        clock.advance(Duration.ofNanos(5));
        ScopeJoin.bind(second, List.of(two), ready, clock.scheduler());
        assertEquals(1, clock.pendingHandles());
        clock.advance(Duration.ofNanos(4));
        assertFalse(one.isDone());
        assertFalse(two.isDone());
        clock.advance(Duration.ofNanos(1));

        assertTrue(one.isCancelled());
        assertTrue(two.isCancelled());
        assertEquals(State.TIMEOUT, parent.state());
        assertEquals(0, clock.pendingHandles());
    }

    @Test
    void aRejectedBindingCannotKeepItsSiblingsTimerAlive() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken parent = new CancellationToken(null, 7, clock.ticker());
        CancellationToken rejected = new CancellationToken(parent);
        ScheduledExecutorService retired = Executors.newSingleThreadScheduledExecutor();
        retired.shutdown();
        SettableFuture<Void> pending = SettableFuture.create();
        try {
            assertThrows(
                    RejectedExecutionException.class,
                    () -> ScopeJoin.bind(rejected, List.of(pending), Futures.immediateVoidFuture(), retired));
            assertFalse(pending.isDone());

            // A sibling can settle before the rejected caller starts admission recovery.
            CancellationToken sibling = new CancellationToken(parent);
            SettableFuture<Void> work = SettableFuture.create();
            bindOnAnotherThread(sibling, work, clock);
            assertEquals(1, clock.pendingHandles());
            assertTrue(work.set(null));
            assertEquals(State.COMPLETED, sibling.state());
            assertEquals(0, clock.pendingHandles());
        } finally {
            rejected.cancel();
        }
    }

    @Test
    void aFailedTimerReleaseStillLetsAnotherThreadBindALateChild() throws Exception {
        ManualClock clock = new ManualClock();
        CancellationToken parent = new CancellationToken(null, 7, clock.ticker());
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> handle = mock(ScheduledFuture.class);
        when(timer.schedule(any(Runnable.class), eq(7L), eq(TimeUnit.NANOSECONDS)))
                .thenAnswer(ignored -> handle);
        when(handle.cancel(false)).thenThrow(new IllegalStateException("release failed"));
        var ready = Futures.immediateVoidFuture();
        ScopeJoin.bind(parent, List.of(ready), ready, timer);
        verify(handle).cancel(false);
        assertEquals(State.COMPLETED, parent.state());

        // A reentrant registration on this thread would miss a leaked monitor hold.
        CancellationToken child = new CancellationToken(parent);
        SettableFuture<Void> work = SettableFuture.create();
        bindOnAnotherThread(child, work, clock);
        assertEquals(1, clock.pendingHandles());
        clock.advance(Duration.ofNanos(7));
        assertEquals(State.TIMEOUT, child.state());
        assertTrue(work.isCancelled());
        assertEquals(State.COMPLETED, parent.state());
    }

    // Bound both a leaked monitor hold and a missed signal after scheduler rejection.
    private static void bindOnAnotherThread(CancellationToken child, SettableFuture<Void> work, ManualClock clock)
            throws Exception {
        var bind = new FutureTask<>(
                () -> ScopeJoin.bind(child, List.of(work), Futures.immediateVoidFuture(), clock.scheduler()));
        Thread binder = new Thread(bind, "late-child-binder");
        binder.setDaemon(true);
        binder.start();
        try {
            var all = bind.get(5, TimeUnit.SECONDS);
            assertFalse(all.isDone());
        } finally {
            bind.cancel(true);
        }
    }

    @Test
    void aFallbackAlarmConfirmsExpiryEvenIfItsOnlyRegistrantRetiredDuringInstallation() {
        ManualClock domain = new ManualClock();
        ScheduledExecutorService retired = Executors.newSingleThreadScheduledExecutor();
        retired.shutdown();
        CancellationToken parent = new CancellationToken(null, 7, domain.ticker(), retired);
        CancellationToken first = new CancellationToken(parent);
        SettableFuture<Void> pending = SettableFuture.create();
        ManualClock live = new ManualClock();
        ScheduledExecutorService fallback = mock(ScheduledExecutorService.class);
        when(fallback.schedule(any(Runnable.class), eq(7L), eq(TimeUnit.NANOSECONDS)))
                .thenAnswer(call -> {
                    Runnable alarm = call.getArgument(0);
                    var handle = live.scheduler().schedule(alarm, 7, TimeUnit.NANOSECONDS);
                    first.cancel();
                    assertTrue(pending.isCancelled());
                    // The retired domain clock is frozen. Only the fallback timer can report expiry.
                    live.advance(Duration.ofNanos(7));
                    return handle;
                });

        ScopeJoin.bind(first, List.of(pending), Futures.immediateVoidFuture(), fallback);
        assertEquals(State.CANCELLED, first.state());
        assertEquals(0, domain.read());
        assertEquals(7, live.read());
        assertEquals(State.RUNNING, parent.state());
        CancellationToken sibling = new CancellationToken(parent);
        assertEquals(Duration.ZERO, sibling.remaining());
        SettableFuture<Void> submission = SettableFuture.create();
        ScopeJoin.bind(sibling, List.of(Futures.immediateVoidFuture()), submission, live.scheduler());
        assertTrue(submission.isCancelled());
        assertEquals(State.TIMEOUT, parent.state());
        assertEquals(State.PROPAGATED_CANCELLED, sibling.state());
        assertEquals(0, live.pendingHandles());
    }
}

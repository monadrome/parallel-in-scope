package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Direct contract test of the shared close mechanism: counts, bounded waits, the zero-grace close,
 * and interruption during a close wait.
 */
class ExecutionExitTrackerTest {

    @Test
    void emptyTrackerIsDoneWithoutReleases() {
        assertThat(ExecutionExitTracker.empty().isDone()).isTrue();
        assertThat(ExecutionExitTracker.create(0).isDone()).isTrue();
    }

    @Test
    void theEmptyTrackerPublishesItsExitDuringConstruction() throws Exception {
        // The enum holder can already be initialized by another test in this JVM.
        // Exercise its construction path afresh without mutating the shared instance.
        var constructor = ExecutionExitTracker.class.getDeclaredConstructor(int.class);
        constructor.setAccessible(true);
        var fresh = constructor.newInstance(0);

        assertThat(fresh.executionExit().isDone()).isTrue();
        assertThat(fresh.executionExit().isCancelled()).isFalse();
        assertThat(fresh.unexitedExecutionSummary()).isEmpty();
    }

    @Test
    void emptyTrackerFactoryReusesOneDoneInstance() {
        ExecutionExitTracker first = ExecutionExitTracker.empty();
        ExecutionExitTracker second = ExecutionExitTracker.empty();

        assertThat(first).isSameAs(second);
        assertThat(ExecutionExitTracker.create(0)).isSameAs(first);
        assertThat(first.isDone()).isTrue();
        assertThat(second.isDone()).isTrue();
    }

    @Test
    void createRejectsANegativeTaskCount() {
        assertThatThrownBy(() -> ExecutionExitTracker.create(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outstandingExecutionsKeepTheSignalPendingUntilTheLastRelease() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(2);
        ExecutionRecord first = tracker.register(context("first"));
        ExecutionRecord second = tracker.register(context("second"));

        assertThat(tracker.isDone()).isFalse();
        assertThat(first.claim()).isTrue();
        first.exited();
        assertThat(tracker.isDone()).isFalse();
        assertThat(second.claim()).isTrue();
        second.exited();
        assertThat(tracker.isDone()).isTrue();
    }

    @Test
    void awaitBoundedNonPositiveBudgetPerformsASingleCheck() throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context("task"));

        assertThat(tracker.awaitBounded(0L)).isFalse();
        assertThat(tracker.awaitBounded(-1L)).isFalse();

        assertThat(slot.claim()).isTrue();
        slot.exited();
        assertThat(tracker.awaitBounded(0L)).isTrue();
        assertThat(tracker.awaitBounded(-1L)).isTrue();
    }

    @Test
    void awaitBoundedZeroBudgetDoesNotConsumeAnInterrupt() throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));

        Thread.currentThread().interrupt();
        try {
            assertThat(tracker.awaitBounded(0L)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void awaitBoundedPositiveBudgetReportsAnElapsedBudget() throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));

        // The registered execution never exits, so the small budget elapses and the wait
        // reports false instead of hanging or reporting completion.
        assertThat(tracker.awaitBounded(Duration.ofMillis(20).toNanos())).isFalse();
    }

    @Test
    void awaitBoundedPositiveBudgetWaitsForAndReportsCompletion() throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        ExecutionRecord slot = tracker.register(context("task"));
        assertThat(slot.claim()).isTrue();
        slot.exited();

        assertThat(tracker.awaitBounded(Duration.ofSeconds(10).toNanos())).isTrue();
    }

    @Test
    void awaitExecutionExitZeroTimeoutIsASingleCheck() throws Exception {
        ExecutionExitTracker pending = ExecutionExitTracker.create(1);
        pending.register(context("task"));
        assertThat(pending.awaitExecutionExit(Duration.ZERO)).isFalse();

        ExecutionExitTracker done = ExecutionExitTracker.create(1);
        ExecutionRecord doneSlot = done.register(context("task"));
        assertThat(doneSlot.claim()).isTrue();
        doneSlot.exited();
        assertThat(done.awaitExecutionExit(Duration.ZERO)).isTrue();
    }

    @Test
    void zeroGraceCloseCancelsWithoutWaiting() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));
        AtomicBoolean cancelled = new AtomicBoolean(false);

        ExecutionExitTracker.cancelAndAwaitExecutionExit(
                () -> cancelled.set(true), tracker, 0L, BindingLifetime.DEFAULT);

        assertThat(cancelled).isTrue();
    }

    @Test
    void zeroGraceSkipsTheCallersInterruptCheckWhenAnExecutionIsOutstanding() throws Exception {
        var tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));
        var cancelled = new AtomicBoolean();
        var queried = new AtomicBoolean();
        var close = new FutureTask<>(() -> {
            ExecutionExitTracker.cancelAndAwaitExecutionExit(
                    () -> cancelled.set(true), tracker, 0L, BindingLifetime.DEFAULT);
            return queried.get();
        });
        // An interrupt query can invoke application code even before the first blocking wait.
        Thread caller = new Thread(close) {
            @Override
            public boolean isInterrupted() {
                if (cancelled.get()) {
                    queried.set(true);
                }
                return super.isInterrupted();
            }
        };
        caller.start();
        try {
            assertThat(close.get(3, TimeUnit.SECONDS)).isFalse();
            assertThat(cancelled).isTrue();
        } finally {
            close.cancel(true);
            caller.join(3000L);
        }
    }

    @Test
    void failedCancellationStillAttemptsTheWaitAndRevokesEvenIfTheWaitFails() throws Exception {
        var tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));
        var bindings = new BindingLifetime();
        var refusal = new AssertionError("cancellation failed");
        var waitFailure = new AssertionError("interrupt query failed");
        var cancelled = new AtomicBoolean();
        var close = new FutureTask<Void>(() -> {
            ExecutionExitTracker.cancelAndAwaitExecutionExit(
                    () -> {
                        cancelled.set(true);
                        throw refusal;
                    },
                    tracker,
                    1L,
                    bindings);
            return null;
        });
        var caller = new Thread(close) {
            @Override
            public boolean isInterrupted() {
                if (cancelled.compareAndSet(true, false)) {
                    throw waitFailure;
                }
                return super.isInterrupted();
            }
        };
        try (var log = new FailureLog(ParRuntime.class)) {
            caller.start();
            caller.join(5000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(log.messages()).containsExactly("Scope cleanup failed with java.lang.AssertionError");
        }
        assertThatThrownBy(() -> close.get(1, TimeUnit.SECONDS)).hasCauseReference(refusal);
        assertThat(cancelled).isFalse();
        assertThat(refusal.getSuppressed()).isEmpty();
        assertThat(bindings.closed()).isTrue();
    }

    @Test
    void closeGraceWaitLeavesOutstandingExecutionsWhenItElapses() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        tracker.register(context("stuck"));
        ExecutionExitTracker.cancelAndAwaitExecutionExit(
                () -> {}, tracker, Duration.ofMillis(20).toNanos(), BindingLifetime.DEFAULT);

        assertThat(tracker.isDone()).isFalse();
        assertThat(tracker.unexitedExecutionSummary()).containsEntry("stuck", 1);
    }

    @Test
    void interruptionDuringACloseWaitRestoresTheFlagAndStopsQuietly() throws Exception {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(1);
        tracker.register(context("task"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                ExecutionExitTracker.cancelAndAwaitExecutionExit(
                        () -> {}, tracker, Duration.ofSeconds(10).toNanos(), BindingLifetime.DEFAULT);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        waiter.start();
        Thread.sleep(200L);
        waiter.interrupt();
        waiter.join(5000L);

        assertThat(failure.get()).isNull();
        assertThat(waiter.isInterrupted())
                .as("the interrupt flag is restored, not swallowed, by the close wait")
                .isTrue();
    }

    @Test
    void awaitSettledUninterruptiblyDistinguishesSettledFailedAndElapsed() throws Exception {
        SettableFuture<String> done = SettableFuture.create();
        done.set("value");
        SettableFuture<String> pending = SettableFuture.create();
        long start = System.nanoTime();

        assertThat(ExecutionExitTracker.awaitSettledUninterruptibly(done, 0L, start, null))
                .isTrue();
        assertThat(ExecutionExitTracker.awaitSettledUninterruptibly(pending, 0L, start, null))
                .isFalse();
        assertThat(ExecutionExitTracker.awaitSettledUninterruptibly(
                        pending, Duration.ofMillis(50).toNanos(), start, null))
                .isFalse();

        // A failure discovered during the wait is settled, unless the caller declared the future
        // cannot fail — then it is an implementation defect the wait reports.
        SettableFuture<String> lateFailure = SettableFuture.create();
        failAfter(100L, lateFailure);
        assertThat(ExecutionExitTracker.awaitSettledUninterruptibly(
                        lateFailure, Duration.ofSeconds(10).toNanos(), System.nanoTime(), null))
                .isTrue();
        SettableFuture<String> declaredCannotFail = SettableFuture.create();
        failAfter(100L, declaredCannotFail);
        assertThatThrownBy(() -> ExecutionExitTracker.awaitSettledUninterruptibly(
                        declaredCannotFail,
                        Duration.ofSeconds(10).toNanos(),
                        System.nanoTime(),
                        "declared cannot fail"))
                .isInstanceOf(AssertionError.class);

        // A value published during the uninterruptible wait is also a successful wait.
        SettableFuture<String> lateDone = SettableFuture.create();
        Thread finisher = new Thread(() -> {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException interrupted) {
                // test-owned thread; the wait below returns regardless
            }
            lateDone.set("late");
        });
        finisher.setDaemon(true);
        finisher.start();
        assertThat(ExecutionExitTracker.awaitSettledUninterruptibly(
                        lateDone, Duration.ofSeconds(10).toNanos(), System.nanoTime(), null))
                .isTrue();
        finisher.join(5000L);
    }

    private static void failAfter(long delayMillis, SettableFuture<String> future) {
        Thread failer = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException interrupted) {
                future.setException(interrupted);
                return;
            }
            future.setException(new IllegalStateException("boom"));
        });
        failer.setDaemon(true);
        failer.start();
    }

    @Test
    void awaitSettledReportsSettlementAndElapsedBudget() throws Exception {
        SettableFuture<String> done = SettableFuture.create();
        done.set("value");
        SettableFuture<String> pending = SettableFuture.create();
        long start = System.nanoTime();

        assertThat(ExecutionExitTracker.awaitSettled(done, 0L, start, null)).isTrue();
        assertThat(ExecutionExitTracker.awaitSettled(pending, 0L, start, null)).isFalse();
        assertThat(ExecutionExitTracker.awaitSettled(
                        pending, Duration.ofMillis(50).toNanos(), start, null))
                .isFalse();

        // A future that settles during the wait is a successful wait, not a spent budget.
        SettableFuture<String> lateDone = SettableFuture.create();
        Thread finisher = new Thread(() -> {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                // test-owned thread; the wait below returns regardless
            }
            lateDone.set("late");
        });
        finisher.setDaemon(true);
        finisher.start();
        assertThat(ExecutionExitTracker.awaitSettled(
                        lateDone, Duration.ofSeconds(10).toNanos(), System.nanoTime(), null))
                .isTrue();
        finisher.join(5000L);
    }

    @Test
    void stuckExecutionSummaryCountsOutstandingExecutionsByName() {
        ExecutionExitTracker tracker = ExecutionExitTracker.create(3);
        ExecutionRecord first = tracker.register(context("worker"));
        tracker.register(context("worker"));
        tracker.register(context("other"));

        assertThat(first.claim()).isTrue();
        first.exited();
        assertThat(tracker.unexitedExecutionSummary())
                .containsEntry("worker", 1)
                .containsEntry("other", 1);
    }

    private static MultiTaskContext context(String taskName) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout(taskName, Duration.ofSeconds(30)).spec(), 1));
    }
}

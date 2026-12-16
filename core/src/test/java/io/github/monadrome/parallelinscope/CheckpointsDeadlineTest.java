package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.Ticker;
import com.google.common.base.Verify;
import com.google.common.util.concurrent.Uninterruptibles;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.awaitility.core.ConditionTimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deadline-aware blocking adapters: an untimed adapter or a sleep throws the cancellation when the
 * scope's deadline passes first; a timed adapter waits the shorter of its timeout and the deadline
 * and then returns its ordinary timeout result, with the deadline recorded on the scope.
 *
 * <p>The scopes here are resolved but never bound, so no deadline timer exists: every deadline is
 * observed by the adapter itself on the scope's clock.
 */
@Timeout(60)
class CheckpointsDeadlineTest {

    private static final Duration DEADLINE = Duration.ofMillis(150);
    private static final Duration LONG = Duration.ofSeconds(20);

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Test
    void everyUntimedAdapterThrowsTheDeadlineCancellationWithoutATimer() throws Exception {
        ExecutorService running = Executors.newSingleThreadExecutor();
        Thread stuck = new Thread(() -> sleepQuietly(LONG));
        stuck.setDaemon(true);
        stuck.start();
        try {
            assertDeadlineCancellation(() -> Checkpoints.checkAwait(new CountDownLatch(1)));
            assertDeadlineCancellation(() -> Checkpoints.checkTake(new ArrayBlockingQueue<Integer>(1)));
            assertDeadlineCancellation(() -> Checkpoints.checkPut(fullQueue(), 2));
            assertDeadlineCancellation(() -> Checkpoints.checkGet(new CompletableFuture<Integer>()));
            assertDeadlineCancellation(() -> Checkpoints.checkJoin(stuck));
            running.execute(() -> sleepQuietly(LONG));
            assertDeadlineCancellation(() -> Checkpoints.checkAwaitTermination(running));
            assertDeadlineCancellation(() -> Checkpoints.checkSleep(LONG));
        } finally {
            running.shutdownNow();
            stuck.interrupt();
        }
    }

    @Test
    void everyTimedAdapterReturnsItsTimeoutResultAtTheDeadlineAndRecordsIt() throws Exception {
        ReentrantLock held = heldByAnotherThread();
        ReentrantLock conditionLock = new ReentrantLock();
        Condition condition = conditionLock.newCondition();
        ExecutorService running = Executors.newSingleThreadExecutor();
        Thread stuck = new Thread(() -> sleepQuietly(LONG));
        stuck.setDaemon(true);
        stuck.start();
        try {
            assertTimedResult(() -> Checkpoints.checkAwait(new CountDownLatch(1), LONG), false);
            assertTimedResult(() -> Checkpoints.checkTryAcquire(new Semaphore(0), LONG), false);
            assertTimedResult(() -> Checkpoints.checkTryAcquire(new Semaphore(0), 2, LONG), false);
            assertTimedResult(() -> Checkpoints.checkTryLock(held, LONG), false);
            running.execute(() -> sleepQuietly(LONG));
            assertTimedResult(() -> Checkpoints.checkAwaitTermination(running, LONG), false);
            assertTimedResult(
                    () -> {
                        conditionLock.lock();
                        try {
                            return Checkpoints.checkAwait(condition, LONG);
                        } finally {
                            conditionLock.unlock();
                        }
                    },
                    false);
            assertTimedResult(
                    () -> {
                        Checkpoints.checkJoin(stuck, LONG);
                        return stuck.isAlive();
                    },
                    true);
            assertTimedTimeout(() -> Checkpoints.checkGet(new CompletableFuture<Integer>(), LONG));
        } finally {
            running.shutdownNow();
            stuck.interrupt();
        }
    }

    @Test
    void zeroCallerTimeoutDoesNotRetryWhenTheEventArrivesJustAfterThePoll() {
        AtomicInteger polls = new AtomicInteger();
        CountDownLatch latch = new CountDownLatch(1) {
            @Override
            public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                assertThat(timeout).isZero();
                polls.incrementAndGet();
                boolean ready = super.await(timeout, unit);
                countDown();
                return ready;
            }
        };

        assertThat(Checkpoints.checkAwait(latch, Duration.ZERO)).isFalse();
        assertThat(polls).hasValue(1);
        assertThat(latch.getCount()).isZero();
        assertThat(Checkpoints.checkAwait(latch, Duration.ZERO)).isTrue();
    }

    @Test
    void aTimedAdapterWhoseOwnTimeoutIsShorterReturnsAtItsTimeoutAndLeavesTheScopeRunning() throws Exception {
        MultiTaskContext scope = scope(LONG);
        long started = System.nanoTime();
        AtomicReference<Boolean> acquired = new AtomicReference<>();
        runInTask(scope, () -> acquired.set(Checkpoints.checkTryAcquire(new Semaphore(0), Duration.ofMillis(50))));
        assertThat(acquired.get()).isFalse();
        assertThat(elapsedMillis(started)).isLessThan(LONG.toMillis() / 2);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    @Test
    void theCallAfterATimedAdapterReportedTheDeadlineThrows() throws Exception {
        MultiTaskContext scope = scope(DEADLINE);
        AtomicReference<Throwable> next = new AtomicReference<>();
        runInTask(scope, () -> {
            assertThat(Checkpoints.checkTryAcquire(new Semaphore(0), LONG)).isFalse();
            Thread.interrupted();
            try {
                Checkpoints.checkTryAcquire(new Semaphore(0), LONG);
            } catch (Throwable failure) {
                next.set(failure);
            }
        });
        assertThat(next.get()).isInstanceOf(CheckpointCancellation.class);
    }

    @Test
    void anUntimedAdapterWithoutADeadlineWaitsUntilTheEventArrives() throws Exception {
        MultiTaskContext unbounded = MultiTaskContext.resolve(
                MultiTaskContext.resolution(BatchOptions.inheritTimeout("task").spec(), 1)
                        .deadlineCeilingNanos(Long.MAX_VALUE));
        BlockingQueue<Integer> queue = new ArrayBlockingQueue<>(1);
        Thread producer = new Thread(() -> {
            sleepQuietly(Duration.ofMillis(100));
            queue.add(7);
        });
        producer.start();
        AtomicReference<Integer> taken = new AtomicReference<>();
        runInTask(unbounded, () -> taken.set(Checkpoints.checkTake(queue)));
        producer.join();
        assertThat(taken.get()).isEqualTo(7);
    }

    @Test
    void aSleepShorterThanTheDeadlineCompletesNormally() throws Exception {
        MultiTaskContext scope = scope(LONG);
        long started = System.nanoTime();
        runInTask(scope, () -> Checkpoints.checkSleep(Duration.ofMillis(30)));
        assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(30);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    @Test
    void aRealTimeWaitThatEndsBeforeTheScopeClockReachesTheDeadlineWaitsAgain() throws Exception {
        AtomicLong scopeNanos = new AtomicLong();
        Ticker ticker = new Ticker() {
            @Override
            public long read() {
                return scopeNanos.get();
            }
        };
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofMillis(40)).spec(), 1)
                .ticker(ticker));
        Thread clock = new Thread(() -> {
            // Real time runs ahead: the adapter's 40 ms real wait ends long before the scope clock
            // reaches its deadline, which it does only after three such waits.
            sleepQuietly(Duration.ofMillis(150));
            scopeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
        });
        clock.start();
        long started = System.nanoTime();
        assertThatThrownBy(() -> runInTask(scope, () -> Checkpoints.checkTake(new ArrayBlockingQueue<Integer>(1))))
                .isInstanceOf(CheckpointCancellation.class);
        clock.join();
        assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(150);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
    }

    @Test
    void untimedAdaptersUnderADeadlineReturnWhenTheEventArrivesFirst() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        BlockingQueue<Integer> full = fullQueue();
        ExecutorService finishing = Executors.newSingleThreadExecutor();
        finishing.execute(() -> sleepQuietly(Duration.ofMillis(50)));
        finishing.shutdown();
        Thread helper = new Thread(() -> {
            sleepQuietly(Duration.ofMillis(50));
            latch.countDown();
            full.poll();
        });
        helper.start();
        MultiTaskContext scope = scope(LONG);
        runInTask(scope, () -> {
            Checkpoints.checkAwait(latch);
            Checkpoints.checkPut(full, 2);
            Checkpoints.checkAwaitTermination(finishing);
        });
        helper.join();
        assertThat(full).containsExactly(2);
        assertThat(finishing.isTerminated()).isTrue();
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.RUNNING);
    }

    @Test
    void aTimedAdapterCalledAfterTheDeadlinePassedThrowsAtEntry() throws Exception {
        ManualClock clock = new ManualClock();
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofMillis(10)).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        runInTask(scope, () -> {
            clock.advanceWithoutFiring(Duration.ofMillis(20));
            try {
                Checkpoints.checkTryAcquire(new Semaphore(0), LONG);
            } catch (Throwable failure) {
                thrown.set(failure);
            }
        });
        assertThat(thrown.get()).isInstanceOf(CheckpointCancellation.class);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
    }

    @Test
    void anInterruptThatArrivesAtAnExpiredDeadlineEndsATimedWaitWithItsTimeoutResult() throws Exception {
        ManualClock clock = new ManualClock();
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofMillis(10)).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        Thread caller = Thread.currentThread();
        Thread interrupter = new Thread(() -> {
            org.awaitility.Awaitility.await()
                    .atMost(5, TimeUnit.SECONDS)
                    .until(() -> caller.getState() == Thread.State.TIMED_WAITING);
            // The deadline passes on the scope's clock with the timer late, and an interrupt then
            // wakes the wait, as the engine's own cancellation interrupt would.
            clock.advanceWithoutFiring(Duration.ofMillis(20));
            caller.interrupt();
        });
        AtomicReference<Boolean> acquired = new AtomicReference<>();
        AtomicReference<Boolean> flagSet = new AtomicReference<>();
        interrupter.start();
        runInTask(scope, () -> {
            acquired.set(Checkpoints.checkTryAcquire(new Semaphore(0), LONG));
            flagSet.set(Thread.interrupted());
        });
        interrupter.join();
        assertThat(acquired.get()).isFalse();
        assertThat(flagSet.get()).isTrue();
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
    }

    /**
     * Regression: when another source commits the cancellation first, a timed adapter must throw
     * even though the deadline has also passed by the time it handles its wake-up. The deadline
     * lost the commit, so the wait did not end because of it.
     */
    @Test
    void aTimedAdapterThrowsForAnEarlierNonDeadlineCancellationEvenIfTheDeadlineAlsoPassed() throws Exception {
        ManualClock clock = new ManualClock();
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofSeconds(30)).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        Thread caller = Thread.currentThread();
        Thread canceller = new Thread(() -> {
            org.awaitility.Awaitility.await()
                    .atMost(5, TimeUnit.SECONDS)
                    .until(() -> caller.getState() == Thread.State.TIMED_WAITING);
            // The deadline passes with the timer late, so nothing records it; then fail-fast
            // commits and its window interrupt wakes the adapter.
            clock.advanceWithoutFiring(Duration.ofSeconds(31));
            scope.cancellationToken().failFastCancel();
        });
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicReference<Boolean> result = new AtomicReference<>();
        canceller.start();
        runInTask(scope, () -> {
            try {
                result.set(Checkpoints.checkTryAcquire(new Semaphore(0), LONG));
            } catch (Throwable failure) {
                thrown.set(failure);
            }
        });
        // Both outcomes leave the interrupt flag set; clear it so the join below cannot fail.
        Thread.interrupted();
        canceller.join();
        assertThat(result.get())
                .as("timed adapter reported a timeout for a fail-fast")
                .isNull();
        assertThat(thrown.get()).isInstanceOf(CheckpointCancellation.class);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.FAIL_FAST);
    }

    @Test
    void aTimedAdapterWaitsAgainWhenRealTimeRunsAheadOfTheScopeClock() throws Exception {
        AtomicLong scopeNanos = new AtomicLong();
        Ticker ticker = new Ticker() {
            @Override
            public long read() {
                return scopeNanos.get();
            }
        };
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofMillis(40)).spec(), 1)
                .ticker(ticker));
        Semaphore permits = new Semaphore(0);
        Thread releaser = new Thread(() -> {
            // Several 40 ms real-time waits end before the scope clock moves at all.
            sleepQuietly(Duration.ofMillis(150));
            permits.release();
        });
        releaser.start();
        AtomicReference<Boolean> acquired = new AtomicReference<>();
        runInTask(scope, () -> acquired.set(Checkpoints.checkTryAcquire(permits, LONG)));
        releaser.join();
        assertThat(acquired.get()).isTrue();
    }

    /**
     * The interrupt that a deadline commit on another thread sends through the window clears the
     * flag when it ends the JDK wait; the timed adapter must set it again as it reports the timeout.
     */
    @Test
    void aDeadlineCommittedOnAnotherThreadEndsATimedWaitWithTheInterruptFlagSet() throws Exception {
        ManualClock clock = new ManualClock();
        MultiTaskContext scope = MultiTaskContext.resolve(MultiTaskContext.resolution(
                        BatchOptions.timeout("task", Duration.ofSeconds(10)).spec(), 1)
                .ticker(clock.ticker())
                .timeoutScheduler(clock.scheduler()));
        Thread caller = Thread.currentThread();
        Thread timer = new Thread(() -> {
            org.awaitility.Awaitility.await()
                    .atMost(5, TimeUnit.SECONDS)
                    .until(() -> caller.getState() == Thread.State.TIMED_WAITING);
            // The deadline passes and TIMEOUT commits on this thread, as the deadline timer does.
            clock.advanceWithoutFiring(Duration.ofSeconds(11));
            scope.cancellationToken().timeoutCancel();
        });
        AtomicReference<Boolean> acquired = new AtomicReference<>();
        AtomicReference<Boolean> flagSet = new AtomicReference<>();
        timer.start();
        runInTask(scope, () -> {
            acquired.set(Checkpoints.checkTryAcquire(new Semaphore(0), LONG));
            flagSet.set(Thread.interrupted());
        });
        timer.join();
        assertThat(acquired.get()).isFalse();
        assertThat(flagSet.get())
                .as("interrupt flag after the deadline ended the wait")
                .isTrue();
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
    }

    @Test
    void anUntimedJoinUnderADeadlineBlocksInsteadOfSpinning() throws Exception {
        MultiTaskContext scope = scope(LONG);
        CountDownLatch release = new CountDownLatch(1);
        Thread target = new Thread(() -> Uninterruptibles.awaitUninterruptibly(release));
        target.start();
        Thread caller = Thread.currentThread();
        AtomicBoolean waitedInJoin = new AtomicBoolean();
        Thread observer = new Thread(() -> {
            try {
                org.awaitility.Awaitility.await()
                        .atMost(5, TimeUnit.SECONDS)
                        .until(() -> caller.getState() != Thread.State.RUNNABLE);
                waitedInJoin.set(true);
            } catch (ConditionTimeoutException spun) {
                // Leave waitedInJoin false; the assertion below reports it.
            } finally {
                release.countDown();
            }
        });
        observer.start();
        runInTask(scope, () -> Checkpoints.checkJoin(target));
        observer.join();
        assertThat(target.isAlive()).isFalse();
        assertThat(waitedInJoin).as("the adapter blocked instead of spinning").isTrue();
    }

    /**
     * A wait that ignores the window interrupt still ends some time after a cancellation commits.
     * The adapter must then throw at once rather than start another JDK wait.
     */
    @Test
    void aWaitThatIgnoresTheInterruptThrowsAsSoonAsItEndsAfterACancellation() throws Exception {
        MultiTaskContext scope = scope(LONG);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger waits = new AtomicInteger();
        Future<Integer> uninterruptible = new UninterruptibleFuture(waits, entered, release);
        Thread canceller = new Thread(() -> {
            try {
                Verify.verify(Uninterruptibles.awaitUninterruptibly(entered, 5, TimeUnit.SECONDS));
                // The window interrupt reaches the call, which ignores it and keeps waiting.
                scope.cancellationToken().failFastCancel();
            } finally {
                release.countDown();
            }
        });
        canceller.start();
        AtomicReference<@Nullable Throwable> thrown = new AtomicReference<>();
        try {
            runInTask(scope, () -> {
                try {
                    Checkpoints.checkGet(uninterruptible);
                } catch (Throwable failure) {
                    thrown.set(failure);
                }
            });
        } finally {
            // The restored window interrupt must not break the join below.
            Thread.interrupted();
            Uninterruptibles.joinUninterruptibly(canceller, 5, TimeUnit.SECONDS);
        }
        assertThat(thrown.get()).isInstanceOf(CheckpointCancellation.class);
        assertThat(waits).as("JDK waits started").hasValue(1);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.FAIL_FAST);
    }

    /**
     * A cancellation that commits after the entry check but before the adapter opens its window
     * is caught by the re-check, and the window it opened is released. The scope's clock commits
     * the cancellation while the entry check reads it.
     */
    @Test
    void aCancellationBetweenTheEntryCheckAndTheWindowThrowsAndReleasesTheWindow() throws Exception {
        AtomicReference<@Nullable MultiTaskContext> holder = new AtomicReference<>();
        AtomicInteger reads = new AtomicInteger();
        Ticker ticker = new Ticker() {
            @Override
            public long read() {
                MultiTaskContext scope = holder.get();
                if (scope != null && reads.incrementAndGet() == 1) {
                    scope.cancellationToken().failFastCancel();
                }
                return 0L;
            }
        };
        MultiTaskContext scope = MultiTaskContext.resolve(
                MultiTaskContext.resolution(BatchOptions.timeout("task", LONG).spec(), 1)
                        .ticker(ticker));
        AtomicReference<@Nullable Throwable> thrown = new AtomicReference<>();
        AtomicInteger hooksAfter = new AtomicInteger(-1);
        runInTask(scope, () -> {
            holder.set(scope);
            try {
                Checkpoints.checkTryAcquire(new Semaphore(0), LONG);
            } catch (Throwable failure) {
                thrown.set(failure);
            }
            hooksAfter.set(Verify.verifyNotNull(TaskExecutionContext.current())
                    .cancellationHooks()
                    .registeredHookCount());
        });
        assertThat(reads.get()).as("the entry check read the scope clock").isPositive();
        assertThat(thrown.get()).isInstanceOf(CheckpointCancellation.class);
        assertThat(hooksAfter).as("windows left open").hasValue(0);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.FAIL_FAST);
    }

    @Test
    void outsideAScopedTaskAdaptersBehaveAsTheJdkCall() throws Exception {
        assertThat(Checkpoints.checkTryAcquire(new Semaphore(0), Duration.ofMillis(20)))
                .isFalse();
        assertThatThrownBy(() -> Checkpoints.checkGet(new CompletableFuture<Integer>(), Duration.ofMillis(20)))
                .isInstanceOf(TimeoutException.class);
        long started = System.nanoTime();
        Checkpoints.checkSleep(Duration.ofMillis(20));
        assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(20);
    }

    private static void assertDeadlineCancellation(ThrowingCallable adapter) throws Exception {
        MultiTaskContext scope = scope(DEADLINE);
        long started = System.nanoTime();
        assertThatThrownBy(() -> runInTask(scope, () -> {
                    try {
                        adapter.call();
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Throwable checked) {
                        throw new AssertionError(checked);
                    }
                }))
                .isInstanceOf(CheckpointCancellation.class);
        assertThat(elapsedMillis(started)).isLessThan(LONG.toMillis() / 2);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
        Thread.interrupted();
    }

    private static void assertTimedResult(TimedCall adapter, boolean expected) throws Exception {
        MultiTaskContext scope = scope(DEADLINE);
        long started = System.nanoTime();
        AtomicReference<Boolean> result = new AtomicReference<>();
        runInTask(scope, () -> {
            try {
                result.set(adapter.call());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertThat(result.get()).isEqualTo(expected);
        assertThat(elapsedMillis(started)).isLessThan(LONG.toMillis() / 2);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
        Thread.interrupted();
    }

    private static void assertTimedTimeout(ThrowingCallable adapter) throws Exception {
        MultiTaskContext scope = scope(DEADLINE);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        runInTask(scope, () -> {
            try {
                adapter.call();
            } catch (Throwable failure) {
                thrown.set(failure);
            }
        });
        assertThat(thrown.get()).isInstanceOf(TimeoutException.class);
        assertThat(scope.cancellationToken().state()).isEqualTo(CancellationToken.State.TIMEOUT);
        Thread.interrupted();
    }

    @FunctionalInterface
    private interface TimedCall {
        boolean call() throws Exception;
    }

    /**
     * A future whose first timed get signals {@code entered}, blocks ignoring interrupts until
     * released, and then times out; any later get times out at once.
     */
    private static final class UninterruptibleFuture implements Future<Integer> {
        private final AtomicInteger waits;
        private final CountDownLatch entered;
        private final CountDownLatch release;

        UninterruptibleFuture(AtomicInteger waits, CountDownLatch entered, CountDownLatch release) {
            this.waits = waits;
            this.entered = entered;
            this.release = release;
        }

        @Override
        public Integer get(long timeout, TimeUnit unit) throws TimeoutException {
            if (waits.incrementAndGet() == 1) {
                entered.countDown();
                Verify.verify(Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS));
            }
            throw new TimeoutException();
        }

        @Override
        public Integer get() {
            throw new UnsupportedOperationException("untimed get");
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return false;
        }
    }

    private static MultiTaskContext scope(Duration timeout) {
        return MultiTaskContext.resolve(MultiTaskContext.resolution(
                BatchOptions.timeout("task", timeout).spec(), 1));
    }

    private static BlockingQueue<Integer> fullQueue() {
        BlockingQueue<Integer> queue = new ArrayBlockingQueue<>(1);
        queue.add(1);
        return queue;
    }

    private static ReentrantLock heldByAnotherThread() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        CountDownLatch locked = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            locked.countDown();
            sleepQuietly(LONG);
        });
        holder.setDaemon(true);
        holder.start();
        locked.await();
        return lock;
    }

    private static void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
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

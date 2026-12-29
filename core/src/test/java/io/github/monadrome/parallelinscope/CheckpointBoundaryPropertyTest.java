package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationToken.State;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Installs the context directly so that an entry checkpoint cannot consume the test event. */
class CheckpointBoundaryPropertyTest {
    enum Entry {
        OUTSIDE,
        RUNNING,
        CANCELLED,
        EXPIRED
    }

    private static final class Context implements AutoCloseable {
        final ManualClock clock = new ManualClock();
        final TaskExecutionContext task;
        final CancellationToken token;
        final @Nullable TaskExecutionContext previous;
        final List<State> decisions = new ArrayList<>();

        Context(Entry entry) {
            MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                            BatchOptions.inheritTimeout("task").spec(), 1)
                    .deadlineCeilingNanos(10)
                    .ticker(clock.ticker()));
            task = new TaskExecutionContext(unit, 0, 0);
            token = unit.cancellationToken();
            token.addStateListener(decisions::add);
            previous = entry == Entry.OUTSIDE ? TaskExecutionContext.current() : TaskExecutionContext.install(task);
            if (entry == Entry.CANCELLED) token.cancel();
            if (entry == Entry.EXPIRED) advance(10);
        }

        void advance(long nanos) {
            clock.advanceWithoutFiring(Duration.ofNanos(nanos));
        }

        @Override
        public void close() {
            Thread.interrupted();
            task.closeCancellationHooks();
            TaskExecutionContext.restore(previous);
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void budgetReadsPreserveTheStackInterruptAndPendingExpiry(Entry entry) {
        try (Context outer = new Context(Entry.RUNNING)) {
            outer.advance(7);
            try (Context inner = new Context(entry)) {
                Duration expected = Duration.ofNanos(entry == Entry.OUTSIDE ? 3 : entry == Entry.EXPIRED ? 0 : 10);
                for (boolean interrupted : List.of(false, true)) {
                    if (interrupted) Thread.currentThread().interrupt();
                    assertEquals(Optional.of(expected), Checkpoints.remaining());
                    assertEquals(interrupted, Thread.currentThread().isInterrupted());
                    assertEquals(entry == Entry.CANCELLED ? List.of(State.CANCELLED) : List.of(), inner.decisions);
                    assertEquals(entry == Entry.CANCELLED ? State.CANCELLED : State.RUNNING, inner.token.state());
                }
            }
            assertEquals(Optional.of(Duration.ofNanos(3)), Checkpoints.remaining());
            assertTrue(outer.decisions.isEmpty());
        }
        assertEquals(Optional.empty(), Checkpoints.remaining());
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void checkpointMarkersRequireACommittedDecision(Entry entry) {
        for (boolean interrupt : List.of(false, true)) {
            for (boolean raw : List.of(false, true)) {
                String input = "interrupt=" + interrupt + " raw=" + raw;
                try (Context context = new Context(entry)) {
                    Executable check = raw ? Checkpoints::rawCheckpoint : Checkpoints::checkpoint;
                    if (interrupt) Thread.currentThread().interrupt();
                    if (entry == Entry.CANCELLED || entry == Entry.EXPIRED) {
                        assertThrows(CheckpointCancellation.class, check, input);
                    } else if (raw && interrupt) {
                        assertThrowsExactly(LeanCancellationException.class, check, input);
                    } else assertDoesNotThrow(check, input);
                    assertEquals(interrupt, Thread.currentThread().isInterrupted(), input);
                    assertEquals(
                            entry == Entry.EXPIRED
                                    ? State.TIMEOUT
                                    : entry == Entry.CANCELLED ? State.CANCELLED : State.RUNNING,
                            context.token.state(),
                            input);
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void onlyAnOuterCancellationBypassesTheCheckpoint(Entry entry) {
        CancellationException original = new LeanCancellationException("original");
        for (Throwable thrown :
                List.of(original, new Exception(original), new InterruptedException(), new AssertionError())) {
            String input = thrown.getClass().getName();
            try (Context context = new Context(entry)) {
                Executable propagate = () -> Checkpoints.propagateCancellation(thrown);
                boolean direct = thrown instanceof CancellationException;
                if (direct) assertSame(original, assertThrows(CancellationException.class, propagate, input), input);
                else if (entry == Entry.CANCELLED || entry == Entry.EXPIRED)
                    assertThrows(CheckpointCancellation.class, propagate, input);
                else assertDoesNotThrow(propagate, input);
                assertFalse(Thread.currentThread().isInterrupted(), input);
                State expected = entry == Entry.CANCELLED
                        ? State.CANCELLED
                        : entry == Entry.EXPIRED && !direct ? State.TIMEOUT : State.RUNNING;
                assertEquals(expected, context.token.state(), input);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Entry.class,
            names = {"CANCELLED", "EXPIRED"})
    void evenReadyResourcesAreUntouchedOnRejectedEntry(Entry entry) {
        Object item = new Object();
        ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(2);
        queue.add(item);
        ReentrantLock lock = new ReentrantLock();
        Semaphore permits = new Semaphore(2);
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch latch = new CountDownLatch(0) {
            @Override
            public void await() {
                reads.incrementAndGet();
            }

            @Override
            public boolean await(long time, TimeUnit unit) {
                reads.incrementAndGet();
                return true;
            }
        };
        FutureTask<Object> value = new FutureTask<Object>(() -> item) {
            @Override
            public Object get() {
                reads.incrementAndGet();
                return item;
            }

            @Override
            public Object get(long time, TimeUnit unit) {
                reads.incrementAndGet();
                return item;
            }
        };
        value.run();
        Map<String, Executable> calls = Map.of(
                "take", () -> Checkpoints.checkTake(queue),
                "put", () -> Checkpoints.checkPut(queue, new Object()),
                "lock", () -> Checkpoints.checkTryLock(lock, Duration.ZERO),
                "permits", () -> Checkpoints.checkTryAcquire(permits, 2, Duration.ZERO),
                "await", () -> Checkpoints.checkAwait(latch),
                "poll latch", () -> Checkpoints.checkAwait(latch, Duration.ZERO),
                "get", () -> Checkpoints.checkGet(value),
                "poll future", () -> Checkpoints.checkGet(value, Duration.ZERO));
        calls.forEach((name, call) -> {
            try (Context context = new Context(entry)) {
                assertThrows(CheckpointCancellation.class, call, name);
                assertEquals(entry == Entry.EXPIRED ? State.TIMEOUT : State.CANCELLED, context.token.state(), name);
                assertEquals(List.of(item), new ArrayList<>(queue), name);
                assertEquals(2, permits.availablePermits(), name);
                assertFalse(lock.isLocked(), name);
                assertEquals(0, reads.get(), name);
            } finally {
                if (lock.isHeldByCurrentThread()) lock.unlock();
            }
        });
    }

    @ParameterizedTest
    @EnumSource(TimeUnit.class)
    void durationAndUnitOverloadsMatchSingleJdkAttempts(TimeUnit unit) throws Exception {
        long perUnit = unit.toNanos(1);
        long largePositive = Math.max(1, TimeUnit.MINUTES.toNanos(1) / perUnit);
        for (long amount :
                new long[] {Long.MIN_VALUE / 86400, -MAX / perUnit, -1, 0, 1, largePositive, MAX / perUnit, MAX / 86400
                }) {
            BigInteger exact = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(perUnit));
            BigInteger[] parts = exact.divideAndRemainder(BigInteger.TEN.pow(9));
            Duration duration = Duration.ofSeconds(parts[0].longValueExact(), parts[1].longValueExact());
            long bounded = exact.min(BigInteger.valueOf(MAX))
                    .max(BigInteger.valueOf(Long.MIN_VALUE))
                    .longValueExact();
            for (boolean ready : List.of(true, false)) {
                if (!ready && amount > 0) continue;
                int initial = ready ? 3 : 1;
                Semaphore jdk = new Semaphore(initial);
                boolean acquired = jdk.tryAcquire(2, bounded, TimeUnit.NANOSECONDS);
                Object value = new Object();
                CompletableFuture<Object> reference = new CompletableFuture<>();
                if (ready) reference.complete(value);
                else assertThrows(TimeoutException.class, () -> reference.get(bounded, TimeUnit.NANOSECONDS));

                for (long cap : List.of(MAX, 10L, 3L)) {
                    try (Context context = new Context(cap == MAX ? Entry.OUTSIDE : Entry.RUNNING)) {
                        if (cap != MAX) context.advance(10 - cap);
                        for (boolean byDuration : List.of(true, false)) {
                            String input =
                                    "amount=" + amount + " ready=" + ready + " cap=" + cap + " duration=" + byDuration;
                            BudgetProbe permitBudget = new BudgetProbe(bounded, cap, input + " semaphore");
                            Semaphore actual = new Semaphore(initial) {
                                @Override
                                public boolean tryAcquire(int permits, long timeout, TimeUnit timeUnit)
                                        throws InterruptedException {
                                    permitBudget.record(timeout, timeUnit);
                                    assertEquals(2, permits, input);
                                    return super.tryAcquire(permits, 0, TimeUnit.NANOSECONDS);
                                }
                            };
                            boolean taken = byDuration
                                    ? Checkpoints.checkTryAcquire(actual, 2, duration)
                                    : Checkpoints.checkTryAcquire(actual, 2, amount, unit);
                            assertEquals(acquired, taken, input);
                            assertEquals(jdk.availablePermits(), actual.availablePermits(), input);
                            assertEquals(1, permitBudget.attempts, input);

                            BudgetProbe readBudget = new BudgetProbe(bounded, cap, input + " future");
                            FutureTask<Object> future = new FutureTask<Object>(() -> value) {
                                @Override
                                public Object get() {
                                    throw new AssertionError("unbounded read " + input);
                                }

                                @Override
                                public Object get(long timeout, TimeUnit timeUnit)
                                        throws ExecutionException, InterruptedException, TimeoutException {
                                    readBudget.record(timeout, timeUnit);
                                    return super.get(0, TimeUnit.NANOSECONDS);
                                }
                            };
                            if (ready) {
                                future.run();
                                assertSame(
                                        reference.get(bounded, TimeUnit.NANOSECONDS),
                                        byDuration
                                                ? Checkpoints.checkGet(future, duration)
                                                : Checkpoints.checkGet(future, amount, unit),
                                        input);
                            } else {
                                assertThrows(
                                        TimeoutException.class,
                                        () -> {
                                            if (byDuration) Checkpoints.checkGet(future, duration);
                                            else Checkpoints.checkGet(future, amount, unit);
                                        },
                                        input);
                            }
                            assertEquals(1, readBudget.attempts, input);
                            assertEquals(State.RUNNING, context.token.state(), input);
                        }
                    }
                }
            }
        }
    }

    private static final long MAX = Long.MAX_VALUE;

    /** Checks the forwarded timeout before a zero-time JDK poll, even when a conversion has the wrong sign. */
    private static final class BudgetProbe {
        final long caller;
        final long cap;
        final String input;
        final long start = System.nanoTime();
        int attempts;

        BudgetProbe(long bounded, long cap, String input) {
            this.caller = Math.max(0, bounded);
            this.cap = cap;
            this.input = input;
        }

        void record(long timeout, TimeUnit unit) {
            long now = System.nanoTime();
            assertEquals(1, ++attempts, input);
            // The manual scope clock stays fixed. Only the caller's budget can age between
            // these two real-clock samples or saturate when converted to an absolute deadline.
            long least = caller == MAX ? MAX : Math.max(0, caller - (now - start));
            long most = caller > 0 && now >= MAX - caller ? MAX : caller;
            long lower = Math.min(least, cap);
            long upper = Math.min(most, cap);
            long forwarded = unit.toNanos(timeout);
            assertTrue(
                    forwarded >= lower && forwarded <= upper,
                    () -> input + " expected " + lower + ".." + upper + " ns but got " + forwarded);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void earlyTimeoutsRetryWithExactlyTheRemainingScopeBudget(boolean supplyValue) throws Exception {
        for (int first : List.of(1, 3, 5)) {
            String input = "first=" + first;
            try (Context context = new Context(Entry.RUNNING)) {
                Object value = new Object();
                List<Long> budgets = new ArrayList<>();
                FutureTask<Object> future = new FutureTask<Object>(() -> value) {
                    @Override
                    public Object get() {
                        throw new AssertionError("unbounded wait");
                    }

                    @Override
                    public Object get(long timeout, TimeUnit unit) throws TimeoutException {
                        budgets.add(unit.toNanos(timeout));
                        if (budgets.size() == 3 && supplyValue) return value;
                        if (budgets.size() > 3) throw new AssertionError("extra attempt");
                        context.advance(budgets.size() == 1 ? first : budgets.size() == 2 ? 2 : 8 - first);
                        throw new TimeoutException();
                    }
                };
                if (supplyValue) assertSame(value, Checkpoints.checkGet(future), input);
                else assertThrows(CheckpointCancellation.class, () -> Checkpoints.checkGet(future), input);
                assertEquals(List.of(10L, 10L - first, 8L - first), budgets, input);
                assertEquals(supplyValue ? State.RUNNING : State.TIMEOUT, context.token.state(), input);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"expiry", "request", "failFast", "parent", "parentTimeout"})
    void onlyAnExpiryWinnerCanEndATimedWaitNormally(String source) {
        for (boolean timed : List.of(false, true)) {
            for (boolean interrupt : List.of(false, true)) {
                String input = "timed=" + timed + " interrupt=" + interrupt;
                ManualClock clock = new ManualClock();
                CancellationToken parent = new CancellationToken(null, 10, clock.ticker());
                MultiTaskContext unit = MultiTaskContext.resolve(MultiTaskContext.resolution(
                                BatchOptions.inheritTimeout("child").spec(), 1)
                        .cancellationParent(parent)
                        .deadlineCeilingNanos(10));
                TaskExecutionContext task = new TaskExecutionContext(unit, 0, 0);
                CancellationToken token = unit.cancellationToken();
                SettableFuture<Void> request = SettableFuture.create();
                token.cancelOn(request);
                InterruptedException wake = new InterruptedException();
                AtomicInteger attempts = new AtomicInteger();
                FutureTask<Object> future = new FutureTask<Object>(() -> null) {
                    @Override
                    public Object get() {
                        throw new AssertionError("expected a bounded wait");
                    }

                    @Override
                    public Object get(long timeout, TimeUnit timeUnit) throws TimeoutException, InterruptedException {
                        if (attempts.incrementAndGet() > 1) throw new AssertionError(input);
                        if (source.equals("parent")) parent.cancel();
                        if (source.equals("parentTimeout")) {
                            clock.advanceWithoutFiring(Duration.ofNanos(10));
                            parent.timeoutCancel();
                        }
                        if (source.equals("request")) request.set(null);
                        if (source.equals("failFast")) token.failFastCancel();
                        if (!source.equals("parentTimeout")) clock.advanceWithoutFiring(Duration.ofNanos(10));
                        // Model an adapter consuming the interrupt or ignoring it and reporting no result.
                        Thread.interrupted();
                        if (interrupt) throw wake;
                        throw new TimeoutException();
                    }
                };
                TaskExecutionContext previous = TaskExecutionContext.install(task);
                try {
                    Executable call = () -> {
                        if (timed) Checkpoints.checkGet(future, Duration.ofSeconds(60));
                        else Checkpoints.checkGet(future);
                    };
                    if (timed && (source.equals("expiry") || source.equals("parentTimeout")))
                        assertThrows(TimeoutException.class, call, input);
                    else {
                        CheckpointCancellation cancellation = assertThrows(CheckpointCancellation.class, call, input);
                        if (interrupt) assertSame(wake, cancellation.getCause(), input);
                    }
                    if (interrupt) assertTrue(Thread.currentThread().isInterrupted(), input);
                    State expected = source.equals("expiry")
                            ? State.TIMEOUT
                            : source.equals("request")
                                    ? State.CANCELLED
                                    : source.startsWith("parent") ? State.PROPAGATED_CANCELLED : State.FAIL_FAST;
                    assertEquals(expected, token.state(), input);
                    if (source.startsWith("parent")) {
                        assertEquals(
                                source.equals("parentTimeout") ? State.TIMEOUT : State.CANCELLED,
                                token.originState(),
                                input);
                    }
                    assertEquals(source.equals("request"), token.cancelledByCaller(), input);
                    assertEquals(1, attempts.get(), input);
                    assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint, input);
                    assertEquals(0, task.cancellationHooks().registeredHookCount(), input);
                } finally {
                    Thread.interrupted();
                    task.closeCancellationHooks();
                    TaskExecutionContext.restore(previous);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1, 0})
    void onePollCannotConsumeTheEventWhichArrivesAfterIt(long callerBudget) {
        for (int releases = 1; releases <= 4; releases++) {
            try (Context context = new Context(Entry.RUNNING)) {
                AtomicInteger calls = new AtomicInteger();
                CountDownLatch latch = new CountDownLatch(releases) {
                    @Override
                    public boolean await(long time, TimeUnit unit) throws InterruptedException {
                        calls.incrementAndGet();
                        boolean ready = super.await(time, unit);
                        countDown();
                        return ready;
                    }
                };
                for (int attempt = 1; attempt <= releases; attempt++) {
                    String input = "releases=" + releases + " attempt=" + attempt;
                    assertFalse(Checkpoints.checkAwait(latch, callerBudget, TimeUnit.NANOSECONDS), input);
                    assertEquals(attempt, calls.get(), input);
                    assertEquals(releases - attempt, latch.getCount(), input);
                    assertEquals(State.RUNNING, context.token.state(), input);
                }
                assertTrue(Checkpoints.checkAwait(latch, Duration.ZERO));
                assertEquals(releases + 1, calls.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void successfulAcquisitionIsDeliveredEvenWhenCancellationFollowsTheDebit(boolean cancel) {
        for (int permits = 1; permits <= 3; permits++) {
            try (Context context = new Context(Entry.RUNNING)) {
                Semaphore semaphore = new Semaphore(3) {
                    @Override
                    public boolean tryAcquire(int count, long timeout, TimeUnit unit) throws InterruptedException {
                        boolean acquired = super.tryAcquire(count, timeout, unit);
                        if (acquired && cancel) context.token.cancel();
                        return acquired;
                    }
                };
                assertTrue(Checkpoints.checkTryAcquire(semaphore, permits, Duration.ZERO));
                try {
                    assertEquals(3 - permits, semaphore.availablePermits());
                    assertEquals(0, context.task.cancellationHooks().registeredHookCount());
                    if (cancel) assertThrows(CheckpointCancellation.class, Checkpoints::checkpoint);
                    else Checkpoints.checkpoint();
                } finally {
                    semaphore.release(permits);
                }
                assertEquals(3, semaphore.availablePermits());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void anInterruptedWaitRestoresTheFlagAndPreservesItsCause(Entry event) {
        for (boolean timed : List.of(false, true)) {
            try (Context context = new Context(event == Entry.OUTSIDE ? Entry.OUTSIDE : Entry.RUNNING)) {
                InterruptedException wake = new InterruptedException();
                CountDownLatch latch = new CountDownLatch(1) {
                    @Override
                    public void await() throws InterruptedException {
                        throw wake;
                    }

                    @Override
                    public boolean await(long timeout, TimeUnit unit) throws InterruptedException {
                        if (event == Entry.CANCELLED) context.token.cancel();
                        if (event == Entry.EXPIRED) context.advance(10);
                        Thread.interrupted();
                        throw wake;
                    }
                };
                if (timed && event == Entry.EXPIRED) {
                    assertFalse(Checkpoints.checkAwait(latch, Duration.ofSeconds(60)));
                } else {
                    Executable await = () -> {
                        if (timed) Checkpoints.checkAwait(latch, Duration.ofSeconds(60));
                        else Checkpoints.checkAwait(latch);
                    };
                    LeanCancellationException translated =
                            assertThrows(LeanCancellationException.class, await, "timed=" + timed);
                    assertEquals(
                            event == Entry.CANCELLED || event == Entry.EXPIRED,
                            translated instanceof CheckpointCancellation);
                    assertSame(wake, translated.getCause());
                }
                assertTrue(Thread.currentThread().isInterrupted(), "timed=" + timed);
                assertEquals(
                        event == Entry.CANCELLED
                                ? State.CANCELLED
                                : event == Entry.EXPIRED ? State.TIMEOUT : State.RUNNING,
                        context.token.state());
            }
        }
    }

    @Test
    void foreignOutcomesLeaveNoWaitWindowOrCancellationOnTheReader() throws Exception {
        Exception businessTimeout = new TimeoutException();
        List<ListenableFuture<Object>> cases = List.of(
                Futures.immediateFuture(null),
                Futures.immediateFuture(businessTimeout),
                Futures.immediateFailedFuture(businessTimeout),
                Futures.immediateFailedFuture(new InterruptedException()),
                Futures.immediateCancelledFuture());
        for (int rotation = 0; rotation < cases.size(); rotation++) {
            try (Context context = new Context(Entry.RUNNING)) {
                for (int i = 0; i < cases.size(); i++) {
                    int index = (i + rotation) % cases.size();
                    String input = "rotation=" + rotation + " case=" + index;
                    ListenableFuture<Object> future = cases.get(index);
                    if (index < 2) assertSame(Futures.getDone(future), Checkpoints.checkGet(future), input);
                    else if (future.isCancelled())
                        assertThrows(CancellationException.class, () -> Checkpoints.checkGet(future), input);
                    else
                        assertSame(
                                assertThrows(ExecutionException.class, () -> Futures.getDone(future))
                                        .getCause(),
                                assertThrows(ExecutionException.class, () -> Checkpoints.checkGet(future), input)
                                        .getCause(),
                                input);
                    assertFalse(Checkpoints.checkAwait(new CountDownLatch(1), Duration.ZERO), input);
                    assertEquals(0, context.task.cancellationHooks().registeredHookCount(), input);
                    assertEquals(State.RUNNING, context.token.state(), input);
                    Checkpoints.checkpoint();
                }
                context.token.cancel();
                assertFalse(Thread.currentThread().isInterrupted());
                context.task.closeCancellationHooks();
                assertEquals(1, context.token.stateListenerCount());
            }
        }
    }
}

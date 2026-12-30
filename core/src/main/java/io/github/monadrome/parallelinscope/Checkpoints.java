package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import org.jspecify.annotations.Nullable;

/**
 * Cancellation checkpoints: the points where task code observes that its scope was cancelled.
 *
 * <p>A scope is cancelled by its deadline, a failing sibling under fail-fast, a {@code cancelOn}
 * source, an enclosing scope, or a decided race. The cancellation is recorded once on the scope,
 * and every result reads its reason from there. Task code observes it only at a checkpoint: {@link
 * #checkpoint()}, the blocking adapters in this class ({@code checkSleep}, {@code checkTake},
 * {@code checkGet}, and so on), and the aborts registered with {@link #onCancellation}. A cancelled
 * task produces a {@link LeanCancellationException}. Thread interruption is supported, and the
 * adapters translate it, but task code needs no interruption handling to observe cancellation.
 *
 * <p><b>Deadline-aware waits.</b> Inside a scoped task with a deadline, a blocking adapter never
 * waits past that deadline, and reads it on the scope's own clock, so it does not depend on any
 * timer firing on time:
 *
 * <ul>
 *   <li>An adapter without a timeout waits at most the remaining deadline. If the deadline passes
 *       first, it records the timeout on the scope and throws the cancellation.
 *   <li>An adapter with a timeout waits at most the shorter of that timeout and the remaining
 *       deadline, and then returns its ordinary timeout result ({@code false}, {@link
 *       TimeoutException}, or a still-alive thread) whichever was shorter. If the deadline passed,
 *       the timeout is recorded on the scope first, so the next checkpoint throws.
 *   <li>{@link #checkSleep(Duration)} sleeps at most the remaining deadline and throws the
 *       cancellation if the deadline cut the sleep short.
 *   <li>Any other cancellation that arrives while an adapter waits wakes it, and the adapter throws
 *       the cancellation, including an adapter with a timeout.
 * </ul>
 *
 * <p>Every adapter first checks the scope and throws at once if it is already cancelled or its
 * deadline has already passed. Without a deadline, and outside any scoped task, an adapter behaves
 * as the JDK call it wraps. A timed JDK wait measures real time while a scope may run on another
 * clock; when the wait ends before the scope's clock says the deadline passed, the adapter waits
 * again for the time still left.
 *
 * <p>A waiting adapter is woken by an interrupt that the library sends to that adapter's thread
 * only while the adapter call is in progress; the interrupt always lands before the call returns.
 *
 * <p><b>Cancellation acknowledgement.</b> An exception thrown after this class reads the current
 * token as committed, including the deadline backstop above, is the execution's acknowledgement of
 * that cancellation. The task's outcome is attributed from the token, never from the exception.
 * When the task's future has already settled as cancelled, the execution engine records an
 * acknowledgement that carries no suppressed exceptions at debug level instead of reporting it
 * as a late failure; an acknowledgement carrying a suppressed exception, for example a failing
 * {@code close()}, is still reported at warn level. Only this class can produce an acknowledgement: a {@link
 * LeanCancellationException} constructed or wrapped by user code is reported like any other late
 * failure. An interrupt translated while the token is not committed is not an acknowledgement:
 * the exception has the same type and cause, and the task's outcome stays a user failure.
 *
 * <p>Blocking adapters restore the interrupt flag and translate {@link InterruptedException} into
 * {@link LeanCancellationException}, retaining the interruption as the cause.
 *
 * <p>The {@code Duration} overloads of the blocking adapters convert through the same saturated
 * deadline arithmetic the execution engine uses: a positive duration past about 292 years means
 * "no limit", and a negative duration — representable or not — means "already elapsed", so the
 * adapter makes at most one attempt and returns the same outcome the underlying JDK call gives a
 * negative timeout ({@code false}, an immediate return, or {@link TimeoutException}); a
 * lock-based call may still block briefly while reacquiring its monitor.
 */
public final class Checkpoints {

    /** Wait budget meaning "no limit"; the adapter uses the untimed JDK call when one exists. */
    private static final long UNBOUNDED = Long.MAX_VALUE;

    private static final Registration NO_REGISTRATION = () -> {};

    private Checkpoints() {}

    /**
     * Undoes one {@link #onCancellation} registration.
     *
     * <p>{@link #close()} is idempotent, thread-safe, and never throws. Closing after the abort
     * already ran has no effect.
     */
    public interface Registration extends AutoCloseable {
        /** Prevents the abort from running if it has not started yet. */
        @Override
        void close();
    }

    /**
     * Closes {@code abort} once if the current task's scope is cancelled while this registration
     * is open.
     *
     * <p>Beta: the shape of this method may still change in a 0.x release.
     *
     * <p>Use it to stop a call that does not respond to interruption, such as a socket read, a
     * JDBC query, or an HTTP call, by closing the resource it is blocked on:
     *
     * <pre>{@code
     * Call call = client.newCall(request);
     * try (Checkpoints.Registration abort = Checkpoints.onCancellation(call::cancel);
     *      Response response = call.execute()) {
     *     return parse(response);
     * }
     * }</pre>
     *
     * <ul>
     *   <li>Every cancellation source closes it: the deadline, a failing sibling, {@code cancelOn},
     *       an enclosing scope, and a decided race. A scope that succeeds never closes it.
     *   <li>If the scope is already cancelled, or its deadline has already passed, {@code abort} is
     *       closed at once on the calling thread, and this method still returns normally. The
     *       guarded call then fails on the closed resource.
     *   <li>Otherwise {@code abort} is closed on the thread that cancels the scope: a timer, a
     *       sibling task, the code completing a {@code cancelOn} source, or a race winner. It must be
     *       fast and must not block; it delays the cancellation of every other task in the scope.
     *       It must also be safe to call while the task's own thread is using the resource.
     *   <li>{@code abort} must leave the resource unusable, as {@code close()} does. A one-shot
     *       abort that only stops a call already in progress does nothing if the cancellation
     *       arrives before the call starts, and the call then blocks for its own timeout.
     *   <li>An exception thrown by {@code abort} is logged at debug level and never changes the task's result.
     *   <li>The registration ends when it is closed or when the task's execution ends, whichever
     *       comes first; an abort that has already started may still be finishing then.
     *   <li>After an abort has run, an exception the task's execution then exits with is logged at debug
     *       level instead of being reported as a late failure,
     *       unless it carries a suppressed exception.
     *   <li>Outside any scoped task this method registers nothing and returns a registration whose
     *       {@code close()} does nothing.
     * </ul>
     *
     * @param abort the resource to close on cancellation; a method reference such as {@code
     *     call::cancel} also fits
     * @return the registration; close it when the guarded call is done
     */
    public static Registration onCancellation(AutoCloseable abort) {
        checkNotNull(abort, "abort cannot be null");
        TaskExecutionContext task = TaskExecutionContext.current();
        if (task == null) {
            return NO_REGISTRATION;
        }
        CancellationToken token = task.multiTaskContext().cancellationToken();
        CancellationHooks hooks = task.cancellationHooks();
        // An already-cancelled registration belongs to this thread. Publishing it
        // first would let a delayed broadcast claim it before this call returns.
        if (token.confirmCancellation() || commitExpiredDeadline(token)) {
            hooks.abortNow(abort);
            return NO_REGISTRATION;
        }
        CancellationHooks.Abort registration = hooks.addAbort(abort);
        /* Re-read after adding: a commit whose listener already ran cannot see this hook. The abort
         * fires at most once, so a commit racing this read is harmless. */
        if (token.confirmCancellation() || commitExpiredDeadline(token)) {
            registration.fire();
        }
        return registration;
    }

    /**
     * Checks the current scope's cancellation token unconditionally.
     *
     * <p>This is the primary cooperative-cancellation checkpoint for user code inside a scoped task:
     * it throws whenever the enclosing scope has been cancelled or its deadline has expired.
     * Outside any scoped task it is a no-op; use {@link #rawCheckpoint()} when the thread's
     * interrupt status should be honored without a scope.
     *
     * @throws LeanCancellationException if the current scope is cancelled
     */
    public static void checkpoint() {
        checkCancellationToken();
    }

    /**
     * Returns the remaining budget of the current scoped task.
     *
     * <p>Outside any scoped task the result is empty. Inside one it holds the current task's resolved
     * remaining deadline: always non-negative — an elapsed deadline reports {@link Duration#ZERO} —
     * and exactly {@code Duration.ofNanos(Long.MAX_VALUE)} when the scope has no deadline. Every
     * explicit timeout remains finite, even an astronomical one; only inheritance can carry the
     * no-deadline sentinel. The value reads the running task's own budget, so a nested task reports
     * its own tighter budget, already capped by every ancestor.
     *
     * <p>This is a read-only query: it does not throw for a cancelled token, does not consume or
     * alter the calling thread's interrupt status, and neither cancels nor mutates anything. A
     * positive budget does not prove the scope is still uncancelled — fail-fast may already be
     * committed — so guard work with {@link #checkpoint()} when cancellation must be observed. A
     * zero or near-zero budget means the deadline is spent; passing it to a client that reads zero
     * as "wait forever" would invert the budget, so the application should refuse that call instead.
     *
     * @return the remaining budget of the current scoped task, or empty outside one
     */
    public static Optional<Duration> remaining() {
        MultiTaskContext unit = currentContext();
        CancellationToken token = unit == null ? null : unit.cancellationToken();
        return token == null ? Optional.empty() : Optional.of(token.remaining());
    }

    /**
     * Checks the current cancellation token and the current thread's interrupt status. A token is not
     * required when this method is used as a raw interrupt checkpoint.
     *
     * <p>An observed interrupt is translated into {@link LeanCancellationException} with the
     * interrupt flag restored first: this method is not the sole consumer of the signal, so the
     * thread owner's interruption policy still observes it afterward — the same treatment every
     * blocking adapter in this class gives {@link InterruptedException}. The interruption is a
     * cancellation acknowledgement only when the current token is committed at that point;
     * otherwise the exception reports an interrupt of unknown origin and the task's outcome stays a
     * user failure.
     *
     * @throws LeanCancellationException if the current scope is cancelled or the thread is interrupted
     */
    public static void rawCheckpoint() {
        checkCancellationToken();
        if (Thread.interrupted()) {
            throw interrupted("cancel during running by interruption", null);
        }
    }

    /**
     * Waits until the latch reaches zero, at most until the current scope's deadline.
     *
     * @param latch the latch to await
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static void checkAwait(CountDownLatch latch) {
        awaitUntil(
                UNBOUNDED,
                false,
                nanos -> {
                    if (nanos == UNBOUNDED) {
                        latch.await();
                        return true;
                    }
                    return latch.await(nanos, NANOSECONDS);
                },
                "Cancel during latch await by interruption");
    }

    /**
     * Waits up to the given duration, capped by the current scope's deadline, for the latch to reach
     * zero.
     *
     * @param latch the latch to await
     * @param timeout the maximum time to wait
     * @return {@code true} if the latch reached zero, or {@code false} when the wait ended first
     */
    public static boolean checkAwait(CountDownLatch latch, Duration timeout) {
        return checkAwait(latch, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Waits up to the given timeout, capped by the current scope's deadline, for the latch to reach
     * zero.
     *
     * @param latch the latch to await
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code true} if the latch reached zero, or {@code false} when the wait ended first
     */
    public static boolean checkAwait(CountDownLatch latch, long timeout, TimeUnit unit) {
        return awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> latch.await(nanos, NANOSECONDS),
                "Cancel during latch await by interruption");
    }

    /**
     * Waits up to the given duration, capped by the current scope's deadline, for the condition to be
     * signaled. This is a one-shot signal adapter; it does not evaluate a predicate. Callers waiting
     * for a state must recheck that state in a loop while holding the associated lock.
     *
     * @param condition the condition to await
     * @param timeout the maximum time to wait
     * @return {@code false} if the wait ended before being signaled; otherwise {@code true}
     */
    public static boolean checkAwait(Condition condition, Duration timeout) {
        return checkAwait(condition, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Waits up to the given timeout, capped by the current scope's deadline, for the condition to be
     * signaled. This is a one-shot signal adapter; it does not evaluate a predicate. Callers waiting
     * for a state must recheck that state in a loop while holding the associated lock.
     *
     * @param condition the condition to await
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code false} if the wait ended before being signaled; otherwise {@code true}
     */
    @SuppressWarnings("WaitNotInLoop")
    public static boolean checkAwait(Condition condition, long timeout, TimeUnit unit) {
        return awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> condition.await(nanos, NANOSECONDS),
                "Cancel during condition await by interruption");
    }

    /**
     * Waits for the thread to terminate, at most until the current scope's deadline.
     *
     * <p>For {@code CompletableFuture.join()} or another future, use {@link #checkGet(Future)}.
     *
     * @param thread the thread whose termination to await
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static void checkJoin(Thread thread) {
        awaitUntil(
                UNBOUNDED,
                false,
                nanos -> {
                    if (nanos == UNBOUNDED) {
                        thread.join();
                    } else {
                        NANOSECONDS.timedJoin(thread, nanos);
                    }
                    return !thread.isAlive();
                },
                "Cancel during thread join by interruption");
    }

    /**
     * Waits up to the given duration, capped by the current scope's deadline, for the thread to
     * terminate. As with {@link Thread#join(long)}, check {@link Thread#isAlive()} afterwards.
     *
     * @param thread the thread whose termination to await
     * @param timeout the maximum time to wait
     */
    public static void checkJoin(Thread thread, Duration timeout) {
        checkJoin(thread, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Waits up to the given timeout, capped by the current scope's deadline, for the thread to
     * terminate. As with {@link Thread#join(long)}, check {@link Thread#isAlive()} afterwards.
     *
     * @param thread the thread whose termination to await
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     */
    public static void checkJoin(Thread thread, long timeout, TimeUnit unit) {
        awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> {
                    NANOSECONDS.timedJoin(thread, nanos);
                    return !thread.isAlive();
                },
                "Cancel during thread join by interruption");
    }

    /**
     * Waits for and returns the future result, at most until the current scope's deadline.
     *
     * @param <V> the future result type
     * @param future the future to await
     * @return the completed future value
     * @throws ExecutionException if the future completed exceptionally
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static <V> V checkGet(Future<V> future) throws ExecutionException {
        Wait wait = Wait.begin(UNBOUNDED, false);
        try {
            for (; ; ) {
                long nanos = wait.nextNanos();
                if (nanos == UNBOUNDED) {
                    return future.get();
                }
                try {
                    return future.get(nanos, NANOSECONDS);
                } catch (TimeoutException waitEnded) {
                    wait.ended();
                }
            }
        } catch (InterruptedException e) {
            throw interrupted("Cancel during future get by interruption", e);
        } finally {
            wait.close();
        }
    }

    /**
     * Waits up to the given duration, capped by the current scope's deadline, for the future result.
     *
     * @param <V> the future result type
     * @param future the future to await
     * @param timeout the maximum time to wait
     * @return the completed future value
     * @throws ExecutionException if the future completed exceptionally
     * @throws TimeoutException if the wait ended before the future completed
     */
    public static <V> V checkGet(Future<V> future, Duration timeout) throws ExecutionException, TimeoutException {
        return checkGet(future, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Waits up to the given timeout, capped by the current scope's deadline, for the future result.
     *
     * @param <V> the future result type
     * @param future the future to await
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return the completed future value
     * @throws ExecutionException if the future completed exceptionally
     * @throws TimeoutException if the wait ended before the future completed
     */
    public static <V> V checkGet(Future<V> future, long timeout, TimeUnit unit)
            throws ExecutionException, TimeoutException {
        Wait wait = Wait.begin(unit.toNanos(timeout), true);
        try {
            for (; ; ) {
                try {
                    return future.get(wait.nextNanos(), NANOSECONDS);
                } catch (TimeoutException waitEnded) {
                    if (wait.ended()) {
                        throw waitEnded;
                    }
                }
            }
        } catch (InterruptedException e) {
            if (wait.absorbDeadlineInterrupt()) {
                throw new TimeoutException("the current scope's deadline ended the wait");
            }
            throw interrupted("Cancel during future get by interruption", e);
        } finally {
            wait.close();
        }
    }

    /**
     * Takes the head of the queue, waiting if necessary, at most until the current scope's deadline.
     *
     * @param <E> the queue element type
     * @param queue the queue from which to take an element
     * @return the head of the queue
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static <E> E checkTake(BlockingQueue<E> queue) {
        Wait wait = Wait.begin(UNBOUNDED, false);
        try {
            for (; ; ) {
                long nanos = wait.nextNanos();
                if (nanos == UNBOUNDED) {
                    return queue.take();
                }
                E head = queue.poll(nanos, NANOSECONDS);
                if (head != null) {
                    return head;
                }
                wait.ended();
            }
        } catch (InterruptedException e) {
            throw interrupted("Cancel during queue take by interruption", e);
        } finally {
            wait.close();
        }
    }

    /**
     * Adds an element to the queue, waiting for capacity if necessary, at most until the current
     * scope's deadline.
     *
     * @param <E> the queue element type
     * @param queue the queue to receive the element
     * @param element the element to enqueue
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static <E> void checkPut(BlockingQueue<E> queue, E element) {
        awaitUntil(
                UNBOUNDED,
                false,
                nanos -> {
                    if (nanos == UNBOUNDED) {
                        queue.put(element);
                        return true;
                    }
                    return queue.offer(element, nanos, NANOSECONDS);
                },
                "Cancel during queue put by interruption");
    }

    /**
     * Sleeps for the given duration, but never past the current scope's deadline.
     *
     * @param duration the duration to sleep
     * @throws LeanCancellationException if the scope is cancelled, its deadline cuts the sleep short,
     *     or the thread is interrupted
     */
    public static void checkSleep(Duration duration) {
        checkSleep(Deadlines.saturatedNanos(duration), NANOSECONDS);
    }

    /**
     * Sleeps for the given duration and unit, but never past the current scope's deadline.
     *
     * @param duration the duration to sleep
     * @param unit the unit of {@code duration}
     * @throws LeanCancellationException if the scope is cancelled, its deadline cuts the sleep short,
     *     or the thread is interrupted
     */
    public static void checkSleep(long duration, TimeUnit unit) {
        /* The sleep reaching its own end is the only way out besides an exception, so the wait
         * reports every attempt as unfinished and ends on the caller's limit. */
        awaitUntil(
                unit.toNanos(duration),
                false,
                nanos -> {
                    NANOSECONDS.sleep(nanos);
                    return false;
                },
                "Cancel during sleep by interruption");
    }

    /**
     * Attempts to acquire one permit within the given duration, capped by the current scope's
     * deadline.
     *
     * @param semaphore the semaphore from which to acquire
     * @param timeout the maximum time to wait
     * @return {@code true} if a permit was acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryAcquire(Semaphore semaphore, Duration timeout) {
        return checkTryAcquire(semaphore, 1, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Attempts to acquire one permit within the given timeout, capped by the current scope's
     * deadline.
     *
     * @param semaphore the semaphore from which to acquire
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code true} if a permit was acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryAcquire(Semaphore semaphore, long timeout, TimeUnit unit) {
        return checkTryAcquire(semaphore, 1, timeout, unit);
    }

    /**
     * Attempts to acquire the permits within the given duration, capped by the current scope's
     * deadline.
     *
     * @param semaphore the semaphore from which to acquire
     * @param permits the number of permits to acquire
     * @param timeout the maximum time to wait
     * @return {@code true} if the permits were acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryAcquire(Semaphore semaphore, int permits, Duration timeout) {
        return checkTryAcquire(semaphore, permits, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Attempts to acquire the permits within the given timeout, capped by the current scope's
     * deadline.
     *
     * @param semaphore the semaphore from which to acquire
     * @param permits the number of permits to acquire
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code true} if the permits were acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryAcquire(Semaphore semaphore, int permits, long timeout, TimeUnit unit) {
        return awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> semaphore.tryAcquire(permits, nanos, NANOSECONDS),
                "Cancel during semaphore acquisition by interruption");
    }

    /**
     * Attempts to acquire the lock within the given duration, capped by the current scope's
     * deadline.
     *
     * @param lock the lock to acquire
     * @param timeout the maximum time to wait
     * @return {@code true} if the lock was acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryLock(Lock lock, Duration timeout) {
        return checkTryLock(lock, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Attempts to acquire the lock within the given timeout, capped by the current scope's deadline.
     *
     * @param lock the lock to acquire
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code true} if the lock was acquired, or {@code false} when the wait ended first
     */
    public static boolean checkTryLock(Lock lock, long timeout, TimeUnit unit) {
        return awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> lock.tryLock(nanos, NANOSECONDS),
                "Cancel during lock acquisition by interruption");
    }

    /**
     * Waits for the executor to terminate, at most until the current scope's deadline.
     *
     * @param executor the executor whose termination to await
     * @throws LeanCancellationException if the scope is cancelled, its deadline passes first, or the
     *     thread is interrupted
     */
    public static void checkAwaitTermination(ExecutorService executor) {
        awaitUntil(
                UNBOUNDED,
                false,
                nanos -> executor.awaitTermination(nanos, NANOSECONDS),
                "Cancel during executor termination wait by interruption");
    }

    /**
     * Waits up to the given duration, capped by the current scope's deadline, for the executor to
     * terminate.
     *
     * @param executor the executor whose termination to await
     * @param timeout the maximum time to wait
     * @return {@code true} if the executor terminated, or {@code false} when the wait ended first
     */
    public static boolean checkAwaitTermination(ExecutorService executor, Duration timeout) {
        return checkAwaitTermination(executor, Deadlines.saturatedNanos(timeout), NANOSECONDS);
    }

    /**
     * Waits up to the given timeout, capped by the current scope's deadline, for the executor to
     * terminate.
     *
     * @param executor the executor whose termination to await
     * @param timeout the maximum time to wait
     * @param unit the unit of {@code timeout}
     * @return {@code true} if the executor terminated, or {@code false} when the wait ended first
     */
    public static boolean checkAwaitTermination(ExecutorService executor, long timeout, TimeUnit unit) {
        return awaitUntil(
                unit.toNanos(timeout),
                true,
                nanos -> executor.awaitTermination(nanos, NANOSECONDS),
                "Cancel during executor termination wait by interruption");
    }

    /**
     * Propagates cancellation exceptions produced by this package. A cancellation exception supplied
     * as {@code ex} takes precedence over the current token's state.
     *
     * <p>This method does not restore interruption for an ordinary InterruptedException. Its
     * catcher must rethrow it or restore the flag and retain the original cause when translating it.
     *
     * @param ex the exception to check
     * @throws CancellationException if {@code ex} is a cancellation exception or the current scope
     *     is cancelled
     */
    public static void propagateCancellation(Throwable ex) {
        if (ex instanceof CancellationException) throw (CancellationException) ex;
        checkCancellationToken();
    }

    /** One JDK wait attempt; returns whether the awaited event happened before the wait ended. */
    @FunctionalInterface
    private interface Attempt {
        /**
         * Waits at most {@code nanos}, or without a time limit when {@code nanos} is {@link
         * #UNBOUNDED} and the JDK call has an untimed form.
         */
        boolean await(long nanos) throws InterruptedException;
    }

    /**
     * Runs a boolean-shaped adapter: repeats {@code attempt} until it reports the event, the wait
     * ends, or a cancellation throws.
     *
     * @param callerNanos the caller's own timeout, or {@link #UNBOUNDED} for an untimed adapter
     * @param timed whether the adapter reports an ended wait as {@code false} rather than throwing
     *     at the deadline
     * @param interruptedMessage the message of the exception that translates an interrupt
     * @return {@code true} if the event happened, {@code false} if the wait ended first; for a timed
     *     adapter also when an interrupt ended the wait at an expired deadline, with the interrupt
     *     flag restored
     * @throws LeanCancellationException if the scope is cancelled at entry or while waiting, if the
     *     deadline ends an untimed wait or a sleep, or, with the {@link InterruptedException} as
     *     cause and the flag restored, if the thread is interrupted otherwise
     */
    private static boolean awaitUntil(long callerNanos, boolean timed, Attempt attempt, String interruptedMessage) {
        Wait wait = Wait.begin(callerNanos, timed);
        try {
            for (; ; ) {
                if (attempt.await(wait.nextNanos())) {
                    return true;
                }
                if (wait.ended()) {
                    return false;
                }
            }
        } catch (InterruptedException e) {
            if (wait.absorbDeadlineInterrupt()) {
                return false;
            }
            throw interrupted(interruptedMessage, e);
        } finally {
            wait.close();
        }
    }

    /**
     * The budget and the interrupt window of one blocking adapter call.
     *
     * <p>{@link #begin} checks the scope and opens the window; {@link #nextNanos()} gives the next
     * JDK wait; {@link #ended()} decides what a JDK wait that ran out of time means; {@link
     * #close()} closes the window before the adapter returns.
     */
    private static final class Wait {
        private final @Nullable CancellationToken token;
        private final CancellationHooks.@Nullable WaitWindow window;

        /** The caller's own limit on the {@link System#nanoTime()} clock; {@link #UNBOUNDED} for none. */
        private final long callerDeadline;

        /** Whether a deadline that ends the wait is reported as an ended wait instead of thrown. */
        private final boolean timed;

        private Wait(
                @Nullable CancellationToken token,
                CancellationHooks.@Nullable WaitWindow window,
                long callerDeadline,
                boolean timed) {
            this.token = token;
            this.window = window;
            this.callerDeadline = callerDeadline;
            this.timed = timed;
        }

        /**
         * Starts an adapter call: throws if the scope is already cancelled or expired, then opens the
         * interrupt window and checks the scope again, so a cancellation that commits between the
         * first check and the window is not missed.
         *
         * @param callerNanos the caller's own timeout; non-positive means already elapsed
         * @param timed whether the adapter has an ordinary timeout result
         */
        static Wait begin(long callerNanos, boolean timed) {
            checkCancellationToken();
            long callerDeadline = callerNanos == UNBOUNDED
                    ? UNBOUNDED
                    : callerNanos <= 0 ? System.nanoTime() : Deadlines.after(System.nanoTime(), callerNanos);
            TaskExecutionContext task = TaskExecutionContext.current();
            if (task == null) {
                return new Wait(null, null, callerDeadline, timed);
            }
            CancellationToken token = task.multiTaskContext().cancellationToken();
            CancellationHooks.WaitWindow window = task.cancellationHooks().openWindow();
            if (token.confirmCancellation()) {
                window.close();
                throw cancellation(token, "cancel during running", null);
            }
            return new Wait(token, window, callerDeadline, timed);
        }

        /** Returns zero at or beyond the caller's limit and {@link #UNBOUNDED} when it has none. */
        private long callerRemainingNanos() {
            return callerDeadline == UNBOUNDED ? UNBOUNDED : Math.max(0L, callerDeadline - System.nanoTime());
        }

        /** The next JDK wait: the shorter of the caller's time left and the scope's deadline. */
        long nextNanos() {
            long caller = callerRemainingNanos();
            CancellationToken current = token;
            long deadline = current == null ? UNBOUNDED : current.remainingForWaitNanos();
            return Math.min(caller, deadline);
        }

        /**
         * Decides what a JDK wait that ran out of time means.
         *
         * @return {@code true} when the adapter's own limit or, for a timed adapter, the deadline ended
         *     the wait; {@code false} when the adapter should wait again
         * @throws LeanCancellationException when the deadline ended an untimed wait or a sleep, or when
         *     another cancellation is already committed
         */
        boolean ended() {
            boolean callerLimitReached = callerRemainingNanos() == 0;
            CancellationToken current = token;
            boolean deadlineExpired = current != null && commitExpiredDeadline(current);
            if (callerLimitReached) {
                // An abort can hold up the window interrupt beyond the caller's limit.
                // Only a deadline is reported as an ordinary timeout.
                if (current != null && current.confirmCancellation() && !deadlineIsTheCancellation(current)) {
                    throw cancellation(current, "cancel during running", null);
                }
                return true;
            }
            if (current != null && deadlineExpired) {
                if (timed && deadlineIsTheCancellation(current)) {
                    return true;
                }
                throw cancellation(current, "cancel during running: deadline expired", null);
            }
            if (current != null && current.confirmCancellation()) {
                throw cancellation(current, "cancel during running", null);
            }
            /* The real-time wait ended before the scope's clock reached the deadline (a scope on
             * another clock): wait again for the time still left. */
            return false;
        }

        /**
         * For a timed adapter whose deadline has expired and is the recorded cancellation, treats the
         * interrupt that ended the wait as the deadline: restores the interrupt flag and returns
         * {@code true} so the adapter reports an ended wait. Commits {@code TIMEOUT} first when
         * nothing has been recorded yet. Returns {@code false} for an untimed adapter, a sleep, an
         * unexpired deadline, or a cancellation another source committed first; those translate the
         * interrupt and throw.
         */
        boolean absorbDeadlineInterrupt() {
            CancellationToken current = token;
            if (!timed || current == null || !commitExpiredDeadline(current) || !deadlineIsTheCancellation(current)) {
                return false;
            }
            Thread.currentThread().interrupt();
            return true;
        }

        /**
         * Whether the scope's recorded cancellation is its deadline: its own {@code TIMEOUT}, or a
         * propagated cancellation that originated in an ancestor's {@code TIMEOUT}. A fail-fast, a
         * {@code cancelOn} source, or a race decision that committed first is not, even when the
         * deadline has also passed since. Call after {@link #commitExpiredDeadline}, which records
         * an ancestor's decision that has not reached this token yet.
         */
        private static boolean deadlineIsTheCancellation(CancellationToken token) {
            return token.originState() == CancellationToken.State.TIMEOUT;
        }

        /** Closes the interrupt window; returns only once no window interrupt is in flight. */
        void close() {
            CancellationHooks.WaitWindow open = window;
            if (open != null) {
                open.close();
            }
        }
    }

    private static void checkCancellationToken() {
        CancellationToken token = currentToken();
        if (token == null) {
            return;
        }
        if (token.confirmCancellation()) {
            throw cancellation(token, "cancel during running", null);
        }
        if (commitExpiredDeadline(token)) {
            throw cancellation(token, "cancel during running: deadline expired", null);
        }
    }

    /**
     * Commits {@code TIMEOUT} when the token's deadline has expired but its timer has not run yet.
     *
     * <p>Clock backstop: an expired deadline is cancellation even when the timer thread has not
     * committed TIMEOUT yet (GC pause, busy scheduler). Committing the timeout here keeps
     * attribution on TIMEOUT instead of letting the race read as a user failure. The read is on the
     * token's own clock, the same domain its deadline was resolved in. When an ancestor has already
     * committed a cancellation that has not reached this token yet, that cancellation is recorded
     * instead.
     *
     * @param token the current token
     * @return {@code true} if the deadline has expired, whether or not this call won the commit
     */
    private static boolean commitExpiredDeadline(CancellationToken token) {
        if (!token.deadlineExpired()) {
            return false;
        }
        token.confirmDeadline();
        return true;
    }

    /**
     * Translates an observed interrupt; the interrupt-translation half of the single policy point.
     *
     * <p>Restores the interrupt flag first, then reads the current token, applying the same deadline
     * backstop as the token check. The result is a cancellation acknowledgement only when the token
     * is committed; otherwise it is an ordinary exception whose attribution stays a user failure.
     *
     * @param message the detail message
     * @param cause the translated interruption, or {@code null} when only the flag was observed
     * @return the exception to throw; never {@code null}
     */
    private static LeanCancellationException interrupted(String message, @Nullable InterruptedException cause) {
        Thread.currentThread().interrupt();
        CancellationToken token = currentToken();
        if (token != null && !token.confirmCancellation()) {
            commitExpiredDeadline(token);
        }
        return cancellation(token, message, cause);
    }

    /**
     * Constructs the exception a checkpoint throws, marking it as an acknowledgement only when
     * {@code token} is committed at the time of this read.
     *
     * @param token the current token, or {@code null} outside a scoped task
     * @param message the detail message
     * @param cause the translated interruption, or {@code null}
     * @return a {@link CheckpointCancellation} for a committed token, else a plain {@link
     *     LeanCancellationException}
     */
    private static LeanCancellationException cancellation(
            @Nullable CancellationToken token, String message, @Nullable Throwable cause) {
        if (token != null && token.state().shouldInterruptCurrentThread()) {
            return CheckpointCancellation.acknowledge(message, cause);
        }
        LeanCancellationException unacknowledged = new LeanCancellationException(message);
        if (cause != null) {
            unacknowledged.initCause(cause);
        }
        return unacknowledged;
    }

    private static @Nullable CancellationToken currentToken() {
        MultiTaskContext unit = currentContext();
        return unit == null ? null : unit.cancellationToken();
    }

    private static @Nullable MultiTaskContext currentContext() {
        TaskExecutionContext currentTask = TaskExecutionContext.current();
        return currentTask == null ? null : currentTask.multiTaskContext();
    }
}

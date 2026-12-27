package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.alibaba.ttl.threadpool.TtlExecutors;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.function.BooleanSupplier;

/**
 * Delivery of the runtime's diagnostic log messages on a runtime-owned executor. Every diagnostic
 * log station of one runtime delivers through its single instance.
 *
 * <p>An admitting thread never calls a logging handler, which may throw, block, or re-enter. A
 * failing handler drops the message, and so does a delivery the executor cannot start: a rejection
 * after the runtime's services shut down, or a failure creating the executor's thread, which runs
 * on the admitting thread and can be an {@link OutOfMemoryError}. Every {@link Throwable} is dropped
 * on both paths. A runtime drops concurrent records while its handler is busy. It never queues
 * those records or borrows a deadline worker to deliver them.
 */
final class Announcements {
    private final Executor delivery;

    /**
     * Creates the delivery for one runtime.
     *
     * @param delivery the runtime-owned executor that runs each message
     * @throws NullPointerException if {@code delivery} is null
     */
    Announcements(Executor delivery) {
        this.delivery = checkNotNull(delivery, "delivery cannot be null");
    }

    /**
     * At most one in-flight record per runtime. Use a fresh daemon so even an ordinary
     * inherited thread-local cannot follow the worker into a different request. Suppress
     * TTL inheritance at creation and restore the caller's values before starting delivery.
     */
    static Announcements isolated(ThreadFactory daemons, BooleanSupplier stopped) {
        ThreadFactory workers = TtlExecutors.getDisableInheritableThreadFactory(daemons);
        Semaphore available = new Semaphore(1);
        return new Announcements(command -> {
            if (!available.tryAcquire()) {
                return;
            }
            boolean started = false;
            try {
                // Capacity and an open delivery path must coexist. A prior check can go stale
                // while another handler holds the permit across shutdown.
                if (stopped.getAsBoolean()) {
                    return;
                }
                workers.newThread(() -> runOnce(command, available)).start();
                started = true;
            } finally {
                if (!started) {
                    available.release();
                }
            }
        });
    }

    private static void runOnce(Runnable command, Semaphore available) {
        try {
            command.run();
        } finally {
            available.release();
        }
    }

    /** Hands {@code message} to the delivery executor; never throws, whatever the message or executor does. */
    void deliver(Runnable message) {
        try {
            submit(message);
        } catch (Throwable deliveryFailure) {
            // A custom caller thread can even refuse to restore its interrupt.
            return;
        }
    }

    /** Creating the executor's worker can run application thread-local callbacks on this caller. */
    private void submit(Runnable message) {
        Thread caller = Thread.currentThread();
        boolean interrupted = caller.isInterrupted();
        try {
            delivery.execute(() -> {
                try {
                    message.run();
                } catch (Throwable handlerFailure) {
                    return;
                }
            });
        } catch (Throwable deliveryNotStarted) {
            // A thread factory implemented in another JVM language can throw a checked exception.
            interrupted |= deliveryNotStarted instanceof InterruptedException;
            throw deliveryNotStarted;
        } finally {
            if (interrupted && !caller.isInterrupted()) {
                caller.interrupt();
            }
        }
    }
}

package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.alibaba.ttl.threadpool.TtlExecutors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Best-effort diagnostic delivery for one runtime. The terminal caller must neither
 * run a logging handler nor invoke an application's thread-local inheritance hooks.
 * Drop overlapping records. Keep handlers off the timer and its action pool.
 */
final class Announcements implements AutoCloseable {
    private final Executor delivery;
    private final Runnable retire;

    /** An injected executor keeps ownership of its own lifecycle. */
    Announcements(Executor delivery) {
        checkNotNull(delivery, "delivery cannot be null");
        this.delivery = command -> preservingInterrupt(() -> delivery.execute(command));
        this.retire = () -> {};
    }

    private Announcements(Executor delivery, Runnable retire) {
        this.delivery = checkNotNull(delivery, "delivery cannot be null");
        this.retire = retire;
    }

    /**
     * Start the launcher at construction. Deferring thread creation invokes inheritance
     * hooks on a request. Dropping an unstarted thread pins a daemon ThreadGroup on older JDKs.
     */
    static Announcements isolated(ThreadFactory daemons, BooleanSupplier stopped) {
        ThreadFactory workers = TtlExecutors.getDisableInheritableThreadFactory(daemons);
        ThreadPoolExecutor launcher =
                new ThreadPoolExecutor(1, 1, 0, TimeUnit.NANOSECONDS, new ArrayBlockingQueue<>(1), workers);
        Announcements channel = bounded(launcher, workers, stopped, launcher::shutdown);
        try {
            preservingInterrupt(launcher::prestartCoreThread);
        } catch (Throwable refused) {
            // A refused startup disables diagnostics. Never retry creation on a request.
        }
        if (launcher.getPoolSize() == 0) {
            return new Announcements(ignored -> {}, () -> {});
        }
        return channel;
    }

    /** One permit covers handoff, worker construction and delivery. */
    private static Announcements bounded(
            Executor launcher, ThreadFactory workers, BooleanSupplier stopped, Runnable retire) {
        Semaphore available = new Semaphore(1);
        Executor delivery = command -> {
            if (!available.tryAcquire()) {
                return;
            }
            boolean accepted = false;
            try {
                // Capacity and an open delivery path must coexist. A prior check can go stale
                // while another handler holds the permit across shutdown.
                if (stopped.getAsBoolean()) {
                    return;
                }
                launcher.execute(() -> startWorker(workers, command, available));
                accepted = true;
            } finally {
                if (!accepted) {
                    available.release();
                }
            }
        };
        return new Announcements(delivery, retire);
    }

    private static void startWorker(ThreadFactory workers, Runnable command, Semaphore available) {
        try {
            workers.newThread(() -> runOnce(command, available)).start();
        } catch (Throwable refused) {
            // Even an Error must leave the launcher and capacity available for the next record.
            available.release();
        }
    }

    private static void runOnce(Runnable command, Semaphore available) {
        try {
            command.run();
        } finally {
            available.release();
        }
    }

    /** A delivery or handler failure, even an Error, loses only the diagnostic. */
    void deliver(Runnable message) {
        try {
            delivery.execute(() -> {
                try {
                    message.run();
                } catch (Throwable handlerFailure) {
                    return;
                }
            });
        } catch (Throwable deliveryFailure) {
            return;
        }
    }

    /** Stop the launcher without waiting for an accepted delivery. */
    @Override
    public void close() {
        retire.run();
    }

    private static void preservingInterrupt(Runnable action) {
        Thread caller = Thread.currentThread();
        boolean interrupted = caller.isInterrupted();
        try {
            action.run();
        } catch (Throwable failure) {
            // A thread factory implemented in another JVM language can throw a checked exception.
            interrupted |= failure instanceof InterruptedException;
            throw failure;
        } finally {
            if (interrupted && !caller.isInterrupted()) {
                caller.interrupt();
            }
        }
    }
}

package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.Monitor;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import org.jspecify.annotations.Nullable;

/**
 * One runtime-owned daemon for diagnostic records. It never runs deadlines, releases or user
 * tasks. Passing a record directly to the waiting worker avoids executor instrumentation that
 * could capture request state or call an application copier on the synchronous caller.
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

    private Announcements(Channel channel) {
        delivery = channel::offer;
        retire = channel::close;
    }

    /** Start at the composition root. A refused start disables delivery for this runtime. */
    static Announcements isolated(ThreadFactory daemons) {
        Channel channel = new Channel();
        Announcements announcements = new Announcements(channel);
        try {
            ThreadFactory workers = TtlExecutors.getDisableInheritableThreadFactory(daemons);
            preservingInterrupt(() -> workers.newThread(channel::run).start());
        } catch (Throwable refused) {
            channel.close();
        }
        return announcements;
    }

    /** Both fields are guarded by the monitor. Only the worker invokes a handler, outside it. */
    private static final class Channel {
        private final Monitor monitor = new Monitor();
        private boolean retired;
        private @Nullable Runnable record;
        private final Monitor.Guard ready = monitor.newGuard(() -> retired || record != null);

        void offer(Runnable message) {
            monitor.enter();
            try {
                if (!retired && record == null) {
                    record = message;
                }
            } finally {
                monitor.leave();
            }
        }

        void close() {
            monitor.enter();
            try {
                retired = true;
            } finally {
                monitor.leave();
            }
        }

        void run() {
            while (deliverNext()) {
                // The worker owns its interrupt policy between handlers.
                Thread.interrupted();
            }
        }

        private boolean deliverNext() {
            Runnable message;
            monitor.enterWhenUninterruptibly(ready);
            try {
                message = record;
            } finally {
                monitor.leave();
            }
            if (message == null) {
                return false;
            }
            // Keep the slot occupied until the handler returns, including across a concurrent close.
            message.run();
            monitor.enter();
            try {
                record = null;
                return !retired;
            } finally {
                monitor.leave();
            }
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

    /** Retire the channel without waiting for an accepted delivery. */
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

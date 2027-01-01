package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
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
        this.delivery = command -> ParRuntimeInterrupt.preserve(ignored -> {
            delivery.execute(command);
            return null;
        });
        this.retire = () -> {};
    }

    private Announcements(Channel channel) {
        delivery = channel::offer;
        retire = channel::close;
    }

    static Announcements isolated() {
        return ParRuntimeInterrupt.preserve(Announcements::isolated);
    }

    /** Share the builder's interrupt record with the next service started on this thread. */
    static Announcements isolated(ParRuntimeInterrupt caller) {
        ThreadGroup group = Thread.currentThread().getThreadGroup();
        // On older JDKs a failing childValue can strand a reservation in a disposable group.
        if (group.isDaemon()) {
            Channel disabled = new Channel();
            disabled.close();
            return new Announcements(disabled);
        }
        return isolated(
                command -> {
                    Thread worker = new Thread(group, command, "ParRuntime-announcements");
                    worker.setDaemon(true);
                    return worker;
                },
                caller);
    }

    /** Start at the composition root. A refused start disables delivery for this runtime. */
    static Announcements isolated(ThreadFactory daemons) {
        return ParRuntimeInterrupt.preserve(caller -> isolated(daemons, caller));
    }

    private static Announcements isolated(ThreadFactory daemons, ParRuntimeInterrupt caller) {
        Channel channel = new Channel();
        Announcements announcements = new Announcements(channel);
        try {
            ThreadFactory workers = TtlExecutors.getDisableInheritableThreadFactory(caller.observingCopies(daemons));
            caller.observe();
            workers.newThread(channel::run).start();
        } catch (Throwable refused) {
            caller.recordFailure(refused);
            channel.close();
        } finally {
            // TTL restoration runs after the inner factory returns and before executor inspection.
            caller.observe();
        }
        return announcements;
    }

    /** Only the worker waits. Completing the private signal never dispatches a listener. */
    private static final class Channel {
        // The worker keeps its first slot even if close detaches it before the worker starts.
        private SettableFuture<@Nullable Runnable> pending = SettableFuture.create();
        private final AtomicReference<@Nullable SettableFuture<@Nullable Runnable>> open =
                new AtomicReference<>(pending);

        void offer(Runnable message) {
            SettableFuture<@Nullable Runnable> slot = open.get();
            if (slot != null) {
                slot.set(message);
            }
        }

        void close() {
            SettableFuture<@Nullable Runnable> slot = open.getAndSet(null);
            if (slot != null) {
                // Wake an idle worker without overwriting a record that won the race.
                slot.set(null);
            }
        }

        void run() {
            while (deliverNext()) {
                // The worker owns its interrupt policy between handlers.
                Thread.interrupted();
            }
        }

        private boolean deliverNext() {
            Runnable message = Futures.getUnchecked(pending);
            if (message == null) {
                return false;
            }
            message.run();
            // Only reopen after delivery. A concurrent close permanently detaches the slot.
            SettableFuture<@Nullable Runnable> completed = pending;
            pending = SettableFuture.create();
            return open.compareAndSet(completed, pending);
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
}

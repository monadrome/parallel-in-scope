package io.github.monadrome.parallelinscope;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.alibaba.ttl.TtlRunnable;
import com.alibaba.ttl.threadpool.agent.TtlAgent;
import com.google.common.util.concurrent.ForwardingFuture.SimpleForwardingFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One scheduled handoff. A failed worker start leaves the same timer entry eligible to retry.
 * The handle completes when a worker accepts the alarm, even if the alarm itself blocks.
 */
final class DeadlineDispatch extends SimpleForwardingFuture<@Nullable Void> implements ScheduledFuture<@Nullable Void> {
    private static final Logger LOGGER = LoggerFactory.getLogger(DeadlineDispatch.class);
    private static final Runnable WARN =
            () -> LOGGER.warn("Deadline dispatch failed. Retrying until accepted or cancelled.");
    private static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final ScheduledFuture<?> attempts;

    private DeadlineDispatch(SettableFuture<@Nullable Void> accepted, ScheduledFuture<?> attempts) {
        super(accepted);
        this.attempts = attempts;
        // Also covers zero delay, where the first handoff can finish before schedule returns.
        accepted.addListener(() -> stop(attempts), directExecutor());
    }

    static ScheduledFuture<?> schedule(
            ScheduledExecutorService timer, Runnable handoff, Announcements announcements, long delay, TimeUnit unit) {
        SettableFuture<@Nullable Void> accepted = SettableFuture.create();
        // The timer serializes attempts, including failures during construction of a worker.
        Runnable attempt = new Runnable() {
            private boolean warned;

            @Override
            public void run() {
                if (accepted.isDone()) {
                    // Scheduling can throw after enqueueing but before returning a handle.
                    // Terminate any orphaned periodic entry on its first opportunity.
                    throw new CancellationException("deadline handoff already ended");
                }
                try {
                    handoff.run();
                } catch (Throwable unavailable) {
                    // Even copying an inherited value or starting a native thread can fail.
                    // Only worker submission runs here. The alarm runs on the worker.
                    if (!warned) {
                        warned = true;
                        announcements.deliver(WARN);
                    }
                    return;
                }
                accepted.set(null);
            }
        };
        return ParRuntimeInterrupt.withDeferredInterrupt(caller -> {
            if (TtlAgent.isTtlAgentLoaded()) {
                // The agent accepts an existing TTL wrapper. Capture once, before the last
                // interrupt handoff, so an application copier cannot rearm the queue entry.
                Runnable captured = TtlRunnable.get(attempt, false, true);
                caller.deferPending();
                return install(timer, delay, unit, captured, accepted);
            }
            return install(timer, delay, unit, attempt, accepted);
        });
    }

    private static DeadlineDispatch install(
            ScheduledExecutorService timer,
            long delay,
            TimeUnit unit,
            Runnable attempt,
            SettableFuture<@Nullable Void> accepted) {
        ScheduledFuture<?> attempts = null;
        try {
            attempts = timer.scheduleWithFixedDelay(attempt, unit.toNanos(delay), RETRY_NANOS, TimeUnit.NANOSECONDS);
            return new DeadlineDispatch(accepted, attempts);
        } catch (Throwable failure) {
            accepted.cancel(false);
            // A failed handle construction may never have installed the cancellation listener.
            if (attempts != null) {
                stop(attempts);
            }
            throw failure;
        }
    }

    private static void stop(ScheduledFuture<?> attempts) {
        ParRuntimeInterrupt.withDeferredInterrupt(ignored -> {
            attempts.cancel(false);
            return null;
        });
    }

    @Override
    public long getDelay(TimeUnit unit) {
        return attempts.getDelay(unit);
    }

    @Override
    public int compareTo(Delayed other) {
        return attempts.compareTo(other instanceof DeadlineDispatch ? ((DeadlineDispatch) other).attempts : other);
    }
}

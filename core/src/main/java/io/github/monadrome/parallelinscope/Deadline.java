package io.github.monadrome.parallelinscope;

import com.google.common.base.Ticker;
import com.google.common.util.concurrent.Monitor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * One absolute budget shared by independently bound scopes. Confirming expiry never waits for
 * timer installation or delivery. Only the alarm broadcasts to existing registrations.
 */
final class Deadline {
    final long due;
    final Ticker ticker;
    final @Nullable ScheduledExecutorService scheduler;
    private final @Nullable Deadline enclosing;
    private volatile boolean expired;

    // Serialize first registration and last release, including scheduler rejection. Neither
    // scheduler calls nor cancellation actions run with the membership monitor held.
    private final Monitor membership = new Monitor();
    private final Set<CancellationToken> participants = new LinkedHashSet<>();
    private boolean changing;
    private final Monitor.Guard stable = membership.newGuard(() -> !changing);
    private @Nullable Alarm current;

    Deadline(long due, Ticker ticker, @Nullable ScheduledExecutorService scheduler) {
        this(due, ticker, scheduler, null);
    }

    private Deadline(
            long due, Ticker ticker, @Nullable ScheduledExecutorService scheduler, @Nullable Deadline enclosing) {
        this.enclosing = enclosing;
        this.due = due;
        this.ticker = ticker;
        this.scheduler = scheduler;
    }

    /** Equal and later limits preserve this exact identity for timeout ownership. */
    Deadline cappedAt(long requested) {
        // After signed ticker wrap, even a new positive budget can look earlier than an expired cutoff.
        return requested < due && !confirmed() ? new Deadline(requested, ticker, scheduler, this) : this;
    }

    /** A completed parent cuts off cancellation propagation but its later cutoff still bounds this one. */
    private boolean confirmed() {
        for (Deadline limit = this; limit != null; limit = limit.enclosing) {
            if (limit.expired) {
                return true;
            }
        }
        return false;
    }

    long remaining() {
        if (confirmed()) {
            return 0L;
        }
        long now = ticker.read();
        // The alarm can confirm expiry while this sample crosses signed wrap.
        return confirmed() ? 0L : Deadlines.remaining(due, now);
    }

    /**
     * A zero sample used to arm a timer or bound a blocking call must survive a later
     * ticker wrap. Keep ordinary budget queries pure and leave the local decision
     * to the caller, which might still acquire a value without waiting.
     */
    long remainingForWait() {
        long delay = remaining();
        if (delay == 0L) {
            confirm();
        }
        return delay;
    }

    boolean elapsed() {
        return remaining() == 0;
    }

    void confirm() {
        expired = true;
    }

    /** False means expiry won admission, including a race with an already dispatched alarm. */
    boolean register(CancellationToken token, ScheduledExecutorService fallback) {
        Alarm alarm;
        membership.enterWhenUninterruptibly(stable);
        try {
            // A previous alarm may have taken the last of the budget to install or retire.
            if (expired || (due != Long.MAX_VALUE && elapsed())) {
                return false;
            }
            if (token.state() != CancellationToken.State.RUNNING || due == Long.MAX_VALUE) {
                return true;
            }
            if (current != null) {
                participants.add(token);
                return true;
            }
            // Allocate before publishing membership or making later binders wait.
            alarm = new Alarm();
            participants.add(token);
            changing = true;
            current = alarm;
        } finally {
            membership.leave();
        }

        ScheduledFuture<?> handle = null;
        try {
            handle = schedule(alarm, fallback);
        } catch (RejectedExecutionException rejected) {
            if (!token.state().shouldInterruptCurrentThread()) {
                throw rejected;
            }
        } finally {
            finishInstallation(alarm, handle);
        }
        // schedule() itself can span the cutoff, even when the alarm has yet to run.
        return !elapsed();
    }

    private void finishInstallation(Alarm alarm, @Nullable ScheduledFuture<?> handle) {
        membership.enter();
        try {
            if (handle != null && !participants.isEmpty()) {
                alarm.handle = handle;
                changing = false;
                return;
            }
            current = null;
            participants.clear();
        } finally {
            membership.leave();
        }
        revoke(handle);
    }

    /** A retired clock domain can reject work submitted through another live runtime. */
    @SuppressWarnings("ReferenceEquality")
    private @Nullable ScheduledFuture<?> schedule(Alarm alarm, ScheduledExecutorService fallback) {
        ScheduledExecutorService primary = scheduler == null ? fallback : scheduler;
        try {
            return arm(alarm, primary);
        } catch (RejectedExecutionException rejected) {
            if (primary != fallback) {
                try {
                    return arm(alarm, fallback);
                } catch (RejectedExecutionException bothRetired) {
                    throw rejected;
                }
            }
            throw rejected;
        }
    }

    /** A rejected attempt can consume the remaining budget before the fallback takes over. */
    private @Nullable ScheduledFuture<?> arm(Alarm alarm, ScheduledExecutorService timer) {
        long delay = remainingForWait();
        return delay == 0L ? null : timer.schedule(alarm, delay, TimeUnit.NANOSECONDS);
    }

    void unregister(CancellationToken token) {
        ScheduledFuture<?> handle;
        membership.enter();
        try {
            if (!participants.remove(token) || !participants.isEmpty() || changing || current == null) {
                return;
            }
            changing = true;
            handle = current.handle;
            current = null;
        } finally {
            membership.leave();
        }
        revoke(handle);
    }

    private void revoke(@Nullable ScheduledFuture<?> handle) {
        try {
            if (handle != null) {
                handle.cancel(false);
            }
        } finally {
            membership.enter();
            try {
                changing = false;
            } finally {
                membership.leave();
            }
        }
    }

    /** An already dispatched alarm from a retired registration cannot affect a later one. */
    private final class Alarm implements Runnable {
        private @Nullable ScheduledFuture<?> handle;

        @Override
        @SuppressWarnings("ReferenceEquality")
        public void run() {
            List<CancellationToken> targets;
            membership.enter();
            try {
                if (current != this) {
                    return;
                }
                confirm();
                targets = new ArrayList<>(participants);
            } finally {
                membership.leave();
            }
            CancellationToken.deliverExpiry(targets);
        }
    }
}

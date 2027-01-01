package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Verify.verifyNotNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/** Owns the timer and timeout workers. The runtime decides when admissions permit shutdown. */
final class ParRuntimeDeadlines {
    private final ScheduledExecutorService timerService;
    private final ExecutorService timeoutActionPool;
    final ScheduledExecutorService scheduler;

    /**
     * An injected scheduler stays borrowed and bypasses prestart. For an owned scheduler,
     * prestart starts the timer and one action worker in order. A failed start propagates
     * after both pools have received a shutdown attempt.
     */
    ParRuntimeDeadlines(
            @Nullable ScheduledExecutorService injected,
            Announcements announcements,
            @Nullable ThreadFactory custom,
            boolean prestart) {
        // Let the JDK handle a null replacement. Throwing from the pool's worker-exit
        // path would mask the original action failure before the uncaught handler sees it.
        ThreadFactory factory = custom == null ? defaultFactory() : custom;
        // A cached pool with one prestartable worker. All idle workers can retire.
        ThreadPoolExecutor actions =
                new ThreadPoolExecutor(1, Integer.MAX_VALUE, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), factory);
        actions.allowCoreThreadTimeOut(true);
        this.timeoutActionPool = actions;
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, factory);
        timer.setRemoveOnCancelPolicy(true);
        // An accepted alarm can still need a worker after the clock owner shuts down.
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        this.timerService = timer;
        if (injected != null) {
            scheduler = injected;
            return;
        }
        DispatchingScheduledExecutorService dispatcher =
                new DispatchingScheduledExecutorService(timer, actions, factory, announcements);
        scheduler = dispatcher;
        if (!prestart) {
            return;
        }
        try {
            dispatcher.startTimer();
            checkState(actions.prestartCoreThread(), "service thread factory refused the deadline worker");
        } catch (Throwable failure) {
            rollbackFailedStart(announcements);
            throw failure;
        }
    }

    private void rollbackFailedStart(Announcements announcements) {
        ParRuntimeInterrupt caller = new ParRuntimeInterrupt();
        Throwable timerFailure = tryShutdown(timerService, caller);
        Throwable actionFailure = tryShutdownActions(caller);
        caller.restore();
        if (timerFailure != null) {
            ParRuntime.warnShutdownFailure(announcements, timerFailure, actionFailure);
        } else if (actionFailure != null) {
            ParRuntime.warnShutdownFailure(announcements, actionFailure, null);
        }
    }

    /** Reject a stable denial before starting any owned service, including diagnostic delivery. */
    static void checkShutdownPermission() {
        // Older JDKs check this permission on shutdown, even in the caller's own group.
        SecurityManager manager = System.getSecurityManager();
        if (manager != null) {
            manager.checkPermission(new RuntimePermission("modifyThread"));
        }
    }

    /** Collect an action shutdown failure for joint reporting with a timer failure. */
    @Nullable
    Throwable tryShutdownActions(ParRuntimeInterrupt caller) {
        return tryShutdown(timeoutActionPool, caller);
    }

    private static @Nullable Throwable tryShutdown(ExecutorService service, ParRuntimeInterrupt caller) {
        try {
            shutdown(service, caller);
            return null;
        } catch (Throwable failure) {
            return failure;
        }
    }

    private static ThreadFactory defaultFactory() {
        // Keep the builder's group even if another thread first needs the timer.
        ThreadGroup group = Thread.currentThread().getThreadGroup();
        checkState(!group.isDaemon(), "build the runtime outside a daemon thread group");
        return new ThreadFactoryBuilder()
                .setThreadFactory(command -> new Thread(group, command, "ParRuntime-services"))
                .setPriority(Thread.NORM_PRIORITY)
                .setNameFormat("ParRuntime-services-%d")
                .setUncaughtExceptionHandler((worker, failure) -> CancellationTarget.warnFailure(
                        ParRuntime.LOGGER, "Runtime service worker failed with", failure))
                .setDaemon(true)
                .build();
    }

    @VisibleForTesting
    Executor actions() {
        return timeoutActionPool;
    }

    /**
     * Stop accepting new alarms while preserving delivery of accepted ones.
     * The caller restores any deferred interruption after cleanup.
     */
    void shutdownTimer(ParRuntimeInterrupt caller) {
        shutdown(timerService, caller);
    }

    /** Also called after a timer shutdown failure, with reporting owned by the caller. */
    void shutdownActions(ParRuntimeInterrupt caller) {
        shutdown(timeoutActionPool, caller);
    }

    private static void shutdown(ExecutorService service, ParRuntimeInterrupt caller) {
        caller.deferPending();
        try {
            service.shutdown();
        } catch (Throwable failure) {
            caller.recordFailure(failure);
            throw failure;
        }
    }

    /** A scheduled handle acknowledges worker handoff. Termination describes only the timer. */
    private static final class DispatchingScheduledExecutorService extends AbstractExecutorService
            implements ScheduledExecutorService {
        private final ScheduledExecutorService timer;
        private final Supplier<ScheduledExecutorService> memoizedTimerStartup;
        private final ExecutorService actions;
        private final ThreadFactory workers;
        private final Announcements announcements;

        private DispatchingScheduledExecutorService(
                ScheduledThreadPoolExecutor timer,
                ExecutorService actions,
                ThreadFactory workers,
                Announcements announcements) {
            this.timer = timer;
            // JDK scheduling enqueues before creating a worker. Serialize only the first
            // start so a concurrent caller cannot enqueue behind a failing factory.
            // A reentrant start can see a reserved worker before the factory returns.
            // Throw inside the supplier so only successful startup is cached.
            this.memoizedTimerStartup = Suppliers.memoize(() -> {
                if (!timer.prestartCoreThread() && timer.getPoolSize() == 0) {
                    if (timer.isShutdown()) {
                        throw new RejectedExecutionException("timer scheduler is shut down");
                    }
                    throw new IllegalStateException("service thread factory could not start the deadline timer");
                }
                return timer;
            });
            this.actions = actions;
            this.workers = workers;
            this.announcements = announcements;
        }

        /** Eager construction starts the timer without submitting an alarm. */
        @CanIgnoreReturnValue
        private ScheduledExecutorService startTimer() {
            return verifyNotNull(memoizedTimerStartup.get());
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            checkNotNull(command, "deadline action cannot be null");
            long delayNanos = unit.toNanos(Math.max(0L, delay));
            long start = System.nanoTime();
            ScheduledExecutorService ready = startTimer();
            // The first use may have spent part of the deadline creating the timer.
            long remaining = delayNanos - (System.nanoTime() - start);
            return DeadlineDispatch.schedule(
                    ready, () -> dispatch(command), announcements, remaining, TimeUnit.NANOSECONDS);
        }

        private void dispatch(Runnable alarm) {
            try {
                actions.execute(() -> runAlarm(alarm));
            } catch (RejectedExecutionException retired) {
                if (!actions.isShutdown()) {
                    throw retired;
                }
                // Shutdown preserves accepted timers. A nested scope on another runtime can
                // outlive this pool, and a blocking abort must never occupy the timer thread.
                Thread worker = workers.newThread(alarm);
                checkState(worker != null, "service thread factory refused the fallback worker");
                worker.start();
            }
        }

        private static void runAlarm(Runnable alarm) {
            try {
                alarm.run();
            } catch (RuntimeException | Error failure) {
                // Preserve abrupt worker exit and the runtime's uncaught exception handler.
                throw failure;
            } catch (Throwable checked) {
                // Java 8 pool workers wrap a checked failure in Error(cause), rendering the cause.
                CancellationTarget.warnFailure(ParRuntime.LOGGER, "Deadline action failed with", checked);
            }
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler only supports Runnable deadlines");
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler does not support periodic tasks");
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException("timeout scheduler does not support periodic tasks");
        }

        @Override
        public void execute(Runnable command) {
            if (timer.isShutdown()) throw new RejectedExecutionException("timer scheduler is shut down");
            actions.execute(command);
        }

        @Override
        public void shutdown() {
            throw new UnsupportedOperationException("timeout scheduler lifecycle is owned by ParRuntime");
        }

        @Override
        public List<Runnable> shutdownNow() {
            throw new UnsupportedOperationException("timeout scheduler lifecycle is owned by ParRuntime");
        }

        @Override
        public boolean isShutdown() {
            return timer.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return timer.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return timer.awaitTermination(timeout, unit);
        }
    }
}

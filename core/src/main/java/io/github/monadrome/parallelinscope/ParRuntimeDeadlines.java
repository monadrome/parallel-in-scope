package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Verify.verifyNotNull;

import com.alibaba.ttl.threadpool.DisableInheritableThreadFactory;
import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Stopwatch;
import com.google.common.base.Throwables;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

/** Owns the timer and timeout workers. The runtime decides when admissions permit shutdown. */
final class ParRuntimeDeadlines {
    private static final long STARTUP_NANOS = TimeUnit.SECONDS.toNanos(10);
    private final ScheduledExecutorService timerService;
    private final ExecutorService timeoutActionPool;
    final ScheduledExecutorService scheduler;

    /**
     * Starts the timer and its first worker. On failure, attempt both shutdowns and propagate
     * the startup failure. An injected clock stays borrowed and needs no runtime timer thread.
     */
    ParRuntimeDeadlines(
            @Nullable ScheduledExecutorService injected, Announcements announcements, ParRuntimeInterrupt caller) {
        // Bind both services to the group checked below, including on older JDKs where
        // the default factory can select a different group through a security manager.
        ThreadGroup group = Thread.currentThread().getThreadGroup();
        ThreadFactory factory = new ThreadFactoryBuilder()
                .setThreadFactory(command -> new Thread(group, command, "ParRuntime-services"))
                .setPriority(Thread.NORM_PRIORITY)
                .setNameFormat("ParRuntime-services-%d")
                .setUncaughtExceptionHandler((worker, failure) -> CancellationTarget.warnFailure(
                        ParRuntime.LOGGER, "Runtime service worker failed with", failure))
                .setDaemon(true)
                .build();
        // A cached pool with one prestartable worker. All idle workers can retire.
        ThreadPoolExecutor actions =
                new ThreadPoolExecutor(1, Integer.MAX_VALUE, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), factory);
        actions.allowCoreThreadTimeOut(true);
        this.timeoutActionPool = actions;
        Stopwatch budget = Stopwatch.createUnstarted();
        FutureTask<@Nullable Throwable> startup = new FutureTask<>(() -> startWorker(actions, budget));
        ScheduledThreadPoolExecutor timer =
                new ScheduledThreadPoolExecutor(1, timerFactory(factory, startup, budget, caller));
        timer.setRemoveOnCancelPolicy(true);
        // An accepted alarm can still need a worker after the clock owner shuts down.
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        this.timerService = timer;
        if (injected != null) {
            scheduler = injected;
            return;
        }
        try {
            scheduler = new DispatchingScheduledExecutorService(timer, timeoutActionPool, factory, announcements);
            // A failed Thread constructor can strand a reservation in a disposable group.
            checkState(!group.isDaemon(), "build the runtime outside a daemon thread group");
            start(timer, startup, budget, caller);
        } catch (Throwable failure) {
            // Interrupting a copy in progress can run a blocking channel close on the builder.
            Throwable timerFailure = stopAfterFailedStart(timerService, caller);
            Throwable actionFailure = stopAfterFailedStart(timeoutActionPool, caller);
            if (timerFailure != null) {
                ParRuntime.warnShutdownFailure(
                        announcements,
                        timerFailure,
                        actionFailure == null ? null : actionFailure.getClass().getName());
            } else if (actionFailure != null) {
                ParRuntime.warnShutdownFailure(announcements, actionFailure, null);
            }
            throw failure;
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

    private static @Nullable Throwable stopAfterFailedStart(ExecutorService service, ParRuntimeInterrupt caller) {
        try {
            shutdown(service, caller);
            return null;
        } catch (Throwable failure) {
            return failure;
        }
    }

    private static ThreadFactory timerFactory(
            ThreadFactory factory, FutureTask<?> startup, Stopwatch budget, ParRuntimeInterrupt caller) {
        ThreadFactory initial = caller.observingCopies(factory);
        ThreadFactory timers = command -> {
            // A replacement sees a completed probe and must leave the builder's record alone.
            ThreadFactory delegate = startup.isDone() ? factory : initial;
            return delegate.newThread(() -> {
                startup.run();
                command.run();
            });
        };
        ThreadFactory isolated = TtlExecutors.getDisableInheritableThreadFactory(timers);
        // Preserve the marker so the TTL agent does not add a second restore after timing starts.
        return new DisableInheritableThreadFactory() {
            @Override
            public ThreadFactory unwrap() {
                return timers;
            }

            @Override
            public Thread newThread(Runnable command) {
                Thread timer = isolated.newThread(command);
                // Thread.start publishes the read-only clock. A replacement sees a completed probe.
                if (!startup.isDone()) {
                    budget.start();
                }
                return timer;
            }
        };
    }

    // ExecutionException(Throwable) renders the cause on the waiting thread. A user
    // exception can block or throw there, preventing rollback and hiding the first failure.
    @VisibleForTesting
    static @Nullable Throwable startWorker(ThreadPoolExecutor pool, Stopwatch budget) {
        try {
            // Even submitting an empty action can invoke TTL agent capture on the timer.
            checkState(pool.prestartCoreThread(), "deadline worker did not start");
            // A descheduled builder can see an already completed but late probe.
            if (budget.elapsed(TimeUnit.NANOSECONDS) >= STARTUP_NANOS) {
                return startupTimeout(new TimeoutException("late deadline worker"));
            }
            return null;
        } catch (Throwable failure) {
            return failure;
        }
    }

    /** Start the timer and its first action worker before accepting a request. */
    private static void start(
            ScheduledThreadPoolExecutor timer,
            FutureTask<@Nullable Throwable> startup,
            Stopwatch budget,
            ParRuntimeInterrupt caller) {
        // Lazy creation can fail after the alarm is queued but before the caller gets its handle.
        // The timer-to-worker copy can fail independently. Probe it before any alarm can retry.
        caller.observe();
        checkState(timer.prestartCoreThread(), "deadline timer did not start");
        Throwable cause;
        try {
            cause = awaitStartup(startup, budget, caller);
        } catch (ExecutionException failure) {
            cause = verifyNotNull(failure.getCause());
        } catch (TimeoutException timeout) {
            startup.cancel(false);
            throw startupTimeout(timeout);
        }
        if (cause != null) {
            Throwables.throwIfUnchecked(cause);
            throw new IllegalStateException("deadline worker startup failed", cause);
        }
    }

    private static @Nullable Throwable awaitStartup(
            Future<@Nullable Throwable> startup, Stopwatch budget, ParRuntimeInterrupt caller)
            throws ExecutionException, TimeoutException {
        // Guava's timed wait restores the flag before returning the probe result.
        // A throwing interrupt() would replace that result or the timeout.
        for (; ; ) {
            long remaining = STARTUP_NANOS - budget.elapsed(TimeUnit.NANOSECONDS);
            try {
                return startup.get(Math.max(0L, remaining), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                caller.record();
                // An interrupt can beat even a zero-length wait on older JDKs.
                if (remaining <= 0) {
                    throw new TimeoutException("deadline worker still starting");
                }
            }
        }
    }

    private static IllegalStateException startupTimeout(TimeoutException cause) {
        return new IllegalStateException("deadline worker startup did not finish within 10 seconds", cause);
    }

    @VisibleForTesting
    Executor actions() {
        return timeoutActionPool;
    }

    /** Stop accepting alarms before retiring the workers that receive them. */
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
        private final ExecutorService actions;
        private final ThreadFactory workers;
        private final Announcements announcements;

        private DispatchingScheduledExecutorService(
                ScheduledExecutorService timer,
                ExecutorService actions,
                ThreadFactory workers,
                Announcements announcements) {
            this.timer = timer;
            this.actions = actions;
            this.workers = workers;
            this.announcements = announcements;
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            checkNotNull(command, "deadline action cannot be null");
            return DeadlineDispatch.schedule(timer, () -> dispatch(command), announcements, delay, unit);
        }

        private void dispatch(Runnable alarm) {
            try {
                actions.execute(() -> runAlarm(alarm));
            } catch (RejectedExecutionException retired) {
                // Shutdown preserves accepted timers. A nested scope on another runtime can
                // outlive this pool, and a blocking abort must never occupy the timer thread.
                workers.newThread(alarm).start();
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

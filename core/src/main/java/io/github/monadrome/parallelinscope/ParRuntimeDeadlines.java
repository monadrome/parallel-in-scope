package io.github.monadrome.parallelinscope;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Verify.verify;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/** Owns the timer and timeout workers. The runtime decides when admissions permit shutdown. */
final class ParRuntimeDeadlines {
    private final ScheduledExecutorService timerService;
    private final ExecutorService timeoutActionPool;
    final ScheduledExecutorService scheduler;

    /**
     * Starts the owned timer before returning. On failure, attempt both shutdowns and propagate
     * the startup failure. An injected clock stays borrowed and needs no runtime timer thread.
     */
    ParRuntimeDeadlines(@Nullable ScheduledExecutorService injected, Announcements announcements) {
        ThreadFactory factory = new ThreadFactoryBuilder()
                .setNameFormat("ParRuntime-services-%d")
                .setUncaughtExceptionHandler((worker, failure) -> CancellationTarget.warnFailure(
                        ParRuntime.LOGGER, "Runtime service worker failed with", failure))
                .setDaemon(true)
                .build();
        ScheduledThreadPoolExecutor timer =
                new ScheduledThreadPoolExecutor(1, TtlExecutors.getDisableInheritableThreadFactory(factory));
        timer.setRemoveOnCancelPolicy(true);
        // An accepted alarm can still need a worker after the clock owner shuts down.
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        this.timerService = timer;
        this.timeoutActionPool = Executors.newCachedThreadPool(factory);
        if (injected != null) {
            scheduler = injected;
            return;
        }
        try {
            scheduler = new DispatchingScheduledExecutorService(timer, timeoutActionPool, factory, announcements);
            // A lazy first start can copy the first request or fail after enqueue, before
            // schedule returns the handle required to remove the periodic retry.
            Announcements.preservingInterrupt(() -> verify(timer.prestartCoreThread(), "deadline timer did not start"));
        } catch (Throwable failure) {
            ParRuntime.cleanupAfterFailure(timerService::shutdown);
            ParRuntime.cleanupAfterFailure(timeoutActionPool::shutdown);
            throw failure;
        }
    }

    @VisibleForTesting
    Executor actions() {
        return timeoutActionPool;
    }

    /** Stop accepting alarms before retiring the workers that receive them. */
    void shutdownTimer() {
        timerService.shutdown();
    }

    /** Also called after a timer shutdown failure, with reporting owned by the caller. */
    void shutdownActions() {
        timeoutActionPool.shutdown();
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

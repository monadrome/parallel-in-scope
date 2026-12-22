package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0108")
class C0108DirectExecutorHandoffContractTest {
    private static final Duration BATCH_TIMEOUT = Duration.ofMinutes(1);

    // CONTRACT-TDD-001
    @Test
    void registeredExecutorWrapsInlineMapAndRemainsUsableAfterClose() {
        ParId id = ParId.of("inline-handoff");
        CallerExecutor executor = new CallerExecutor();
        try {
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, executor).defaultPar(id).build()) {
                TaskBatchResult<String> batch = runtime.par(id)
                        .map(
                                List.of(3, 1, 2),
                                value -> (executor.insideWrapper() ? "wrapped-" : "outside-") + value,
                                BatchOptions.timeout("inline-map", BATCH_TIMEOUT));

                assertEquals(List.of("wrapped-3", "wrapped-1", "wrapped-2"), batch.valuesOrThrow());
            }

            assertCallerCanExecute(executor);
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertCallerCanExecute(CallerExecutor executor) {
        assertFalse(executor.isShutdown());
        AtomicBoolean callerWorkRan = new AtomicBoolean();
        executor.execute(() -> callerWorkRan.set(true));
        assertTrue(callerWorkRan.get());
    }

    private static final class CallerExecutor extends AbstractExecutorService {
        private final Object lifecycle = new Object();
        private final CountDownLatch terminated = new CountDownLatch(1);
        private final ThreadLocal<Boolean> insideWrapper = new ThreadLocal<>();
        private final AtomicBoolean rejectionObserved = new AtomicBoolean();
        private volatile RejectedExecutionException rejection;
        private boolean shutdown;
        private int activeExecutions;

        boolean insideWrapper() {
            return Boolean.TRUE.equals(insideWrapper.get());
        }

        @Override
        public void execute(Runnable command) {
            synchronized (lifecycle) {
                if (shutdown) {
                    throw new RejectedExecutionException("caller executor is shut down");
                }
                RejectedExecutionException configuredRejection = rejection;
                if (configuredRejection != null) {
                    rejectionObserved.set(true);
                    throw configuredRejection;
                }
                activeExecutions++;
            }

            Boolean previous = insideWrapper.get();
            insideWrapper.set(true);
            try {
                command.run();
            } finally {
                if (previous == null) {
                    insideWrapper.remove();
                } else {
                    insideWrapper.set(previous);
                }

                synchronized (lifecycle) {
                    activeExecutions--;
                    signalTerminationIfIdle();
                }
            }
        }

        @Override
        public void shutdown() {
            synchronized (lifecycle) {
                shutdown = true;
                signalTerminationIfIdle();
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            synchronized (lifecycle) {
                return shutdown;
            }
        }

        @Override
        public boolean isTerminated() {
            return terminated.getCount() == 0;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return terminated.await(timeout, unit);
        }

        private void signalTerminationIfIdle() {
            if (shutdown && activeExecutions == 0) {
                terminated.countDown();
            }
        }
    }
}

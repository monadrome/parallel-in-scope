package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.FailureCause;
import io.github.monadrome.parallelinscope.ImmediateResult;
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

@Tag("C-0109")
class C0109DirectExecutorHandoffContractTest {
    private static final Duration BATCH_TIMEOUT = Duration.ofMinutes(1);

    // CONTRACT-TDD-002
    @Test
    void rejectionBeforeAcceptanceIsReportedWithoutRunningUserWork() {
        ParId id = ParId.of("rejected-handoff");
        CallerExecutor executor = new CallerExecutor();
        RejectedExecutionException rejection = new RejectedExecutionException("caller rejected submission");
        AtomicBoolean userWorkRan = new AtomicBoolean();
        executor.rejection = rejection;

        try {
            try (ParRuntime runtime =
                    ParRuntime.builder().register(id, executor).defaultPar(id).build()) {
                TaskBatchResult<Integer> batch = runtime.par(id)
                        .map(
                                List.of(7),
                                value -> {
                                    userWorkRan.set(true);
                                    return value;
                                },
                                BatchOptions.timeout("rejected-map", BATCH_TIMEOUT));

                assertTrue(executor.rejectionObserved.get());
                ImmediateResult<Integer> failed = batch.failedTaskResult().orElseThrow();
                assertFalse(failed.successful());
                FailureCause failure = failed.failureCause();
                assertNotNull(failure);
                assertTrue(failure.submissionRejected());
                assertSame(rejection, failure.cause().getCause());
            }

            assertFalse(userWorkRan.get());
            executor.rejection = null;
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

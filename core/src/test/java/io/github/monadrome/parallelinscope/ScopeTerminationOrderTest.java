package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A scope's termination is a function of its frozen results, not of the order in which they
 * settled: when two elements of one batch fail, {@code termination()} names the same failure that
 * {@code orThrow()} throws and {@code failedTaskResult()} returns, the first in input order.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ScopeTerminationOrderTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Test
    void aLaterElementThatFailsFirstDoesNotNameTheBatchFailure() {
        CancellationToken token = new CancellationToken();
        SettableFuture<String> first = SettableFuture.create();
        SettableFuture<String> second = SettableFuture.create();
        TaskBatch<String> batch = PreparedStates.batchOver(token, Arrays.asList(first, second));
        IllegalStateException secondFailure = new IllegalStateException("second");
        IllegalStateException firstFailure = new IllegalStateException("first");
        second.setException(secondFailure);
        first.setException(firstFailure);

        TaskBatchResult<String> result = batch.finish();

        assertSelectsTheFirstFailureInInputOrder(result, firstFailure);
    }

    /**
     * End to end on a pool: element 1 fails first and commits the batch's fail-fast; a token state
     * listener holds that commit until element 0 has failed with its own business exception, so
     * both elements are recorded {@code FAILED} and the later-indexed one settled first.
     */
    @Test
    void twoElementFailuresSettlingOutOfInputOrderNameTheFirstInInputOrder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothSubmitted = new CountDownLatch(2);
        CountDownLatch listenerRegistered = new CountDownLatch(1);
        CountDownLatch failNow = new CountDownLatch(1);
        CountDownLatch firstElementSettled = new CountDownLatch(1);
        AtomicReference<Thread> firstElementThread = new AtomicReference<>();
        ParRuntime runtime = ParRuntime.builder()
                .register(
                        ParId.of("pool"),
                        new SettleSignallingExecutor(pool, bothSubmitted, firstElementThread, firstElementSettled))
                .build();
        Thread caller = Thread.currentThread();
        IllegalStateException firstFailure = new IllegalStateException("element 0");
        IllegalStateException secondFailure = new IllegalStateException("element 1");
        Logger aggregateFuture = Logger.getLogger("com.google.common.util.concurrent.AggregateFuture");
        Level previousLevel = aggregateFuture.getLevel();
        try {
            aggregateFuture.setLevel(Level.OFF);
            TaskBatchResult<String> result = runtime.par(ParId.of("pool"))
                    .map(
                            Arrays.asList(0, 1),
                            index -> {
                                if (index == 0) {
                                    firstElementThread.set(Thread.currentThread());
                                    CancellationToken batchToken = verifyNotNull(TaskExecutionContext.current())
                                            .multiTaskContext()
                                            .cancellationToken();
                                    batchToken.addStateListener(state -> {
                                        failNow.countDown();
                                        awaitQuietly(firstElementSettled);
                                    });
                                    listenerRegistered.countDown();
                                    awaitQuietly(failNow);
                                    throw firstFailure;
                                }
                                awaitQuietly(listenerRegistered);
                                awaitQuietly(bothSubmitted);
                                awaitCallerParked(caller);
                                throw secondFailure;
                            },
                            BatchOptions.timeout("out-of-order", TIMEOUT));

            TerminationAssertions.assertUserFailure(result.results().get(0).termination());
            TerminationAssertions.assertUserFailure(result.results().get(1).termination());
            assertSelectsTheFirstFailureInInputOrder(result, firstFailure);
        } finally {
            aggregateFuture.setLevel(previousLevel);
            runtime.close();
            pool.shutdownNow();
        }
    }

    private static void assertSelectsTheFirstFailureInInputOrder(
            TaskBatchResult<String> result, Throwable firstFailure) {
        assertThat(result.failedTaskResult().map(ImmediateResult::failure)).containsSame(firstFailure);
        assertThatThrownBy(result::orThrow).isSameAs(firstFailure);
        TerminationAssertions.assertScopeFailed(result.termination());
        assertThat(result.termination().failure()).isSameAs(firstFailure);
    }

    /**
     * Waits until the caller is parked in the batch's freeze wait: the batch, and with it the
     * scope observer, exists before element 1 settles, so the scope observes element 1 first.
     */
    private static void awaitCallerParked(Thread caller) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (caller.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.yield();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("latch was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting", e);
        }
    }

    /**
     * Counts handoffs and signals when the run that executed element 0 has returned, which is after
     * element 0's future settled on that thread.
     */
    private static final class SettleSignallingExecutor extends AbstractExecutorService {
        private final ExecutorService delegate;
        private final CountDownLatch submitted;
        private final AtomicReference<Thread> firstElementThread;
        private final CountDownLatch firstElementSettled;

        SettleSignallingExecutor(
                ExecutorService delegate,
                CountDownLatch submitted,
                AtomicReference<Thread> firstElementThread,
                CountDownLatch firstElementSettled) {
            this.delegate = delegate;
            this.submitted = submitted;
            this.firstElementThread = firstElementThread;
            this.firstElementSettled = firstElementSettled;
        }

        @Override
        public void execute(Runnable command) {
            delegate.execute(() -> {
                try {
                    command.run();
                } finally {
                    if (firstElementThread.get() == Thread.currentThread()) {
                        firstElementSettled.countDown();
                    }
                }
            });
            submitted.countDown();
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return delegate.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }
}

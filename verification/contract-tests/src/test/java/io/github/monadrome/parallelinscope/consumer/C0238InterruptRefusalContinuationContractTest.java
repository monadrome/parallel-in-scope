// CONTRACT-TDD-018 | C-09 | Runtime interruption refusal cannot strand bound or queued work.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ImmediateResult;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0238")
class C0238InterruptRefusalContinuationContractTest {
    @Test
    void refusingWorkerCannotPreventOtherInterruptOrQueuedCancellation() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch submitted = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch refused = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean active = new AtomicBoolean();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        SettableFuture<Void> signal = SettableFuture.create();

        ThreadPoolExecutor workers =
                new ThreadPoolExecutor(
                        2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>(), command -> {
                            boolean deny = created.getAndIncrement() == 0;
                            return new Thread(command) {
                                @Override
                                public void interrupt() {
                                    if (active.get()) {
                                        if (deny) {
                                            refused.countDown();
                                            throw new SecurityException("interrupt refused");
                                        }
                                        interrupted.countDown();
                                    }
                                    super.interrupt();
                                }
                            };
                        }) {
                    @Override
                    public void execute(Runnable command) {
                        super.execute(command);
                        submitted.countDown();
                    }
                };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskBatchResult<Integer>> invocation = caller.submit(() -> runtime.par(id)
                    .batch("refusal", Duration.ofSeconds(30))
                    .closeGrace(Duration.ZERO)
                    .cancelOn(signal)
                    .map(Arrays.asList(1, 2, 3), value -> {
                        calls.incrementAndGet();
                        entered.countDown();
                        try {
                            if (!Uninterruptibles.awaitUninterruptibly(release, 20, TimeUnit.SECONDS)) {
                                throw new AssertionError("Worker release gate expired");
                            }
                        } catch (Throwable failure) {
                            workerFailure.compareAndSet(null, failure);
                            throw failure;
                        }
                        return value;
                    })
                    .runAll());

            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(submitted.await(5, TimeUnit.SECONDS));
            assertEquals(1, workers.getQueue().size());
            active.set(true);
            TaskBatchResult<Integer> result;
            try {
                assertTrue(signal.set(null));
                assertTrue(refused.await(3, TimeUnit.SECONDS));
                assertTrue(interrupted.await(3, TimeUnit.SECONDS));
                result = invocation.get(5, TimeUnit.SECONDS);
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        result.termination().cancellationReason().kind());
                assertEquals(3, result.results().size());
                for (ImmediateResult<Integer> task : result.results()) {
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                            task.cancellationReason().kind());
                }
            } finally {
                active.set(false);
                release.countDown();
            }

            workers.shutdown();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            if (workerFailure.get() != null) {
                throw new AssertionError(workerFailure.get());
            }
            assertEquals(2, calls.get());
        } finally {
            active.set(false);
            release.countDown();
            signal.set(null);
            workers.shutdownNow();
            caller.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

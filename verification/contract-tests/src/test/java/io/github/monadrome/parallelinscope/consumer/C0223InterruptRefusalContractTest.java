package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0223")
class C0223InterruptRefusalContractTest {
    private static final class RefusingThread extends Thread {
        volatile SecurityException refusal;
        volatile CountDownLatch attempted;

        RefusingThread(Runnable command) {
            super(command);
        }

        @Override
        public void interrupt() {
            SecurityException failure = refusal;
            if (failure != null) {
                attempted.countDown();
                throw failure;
            }
            super.interrupt();
        }
    }

    @Test
    void notifiesSettlementAndOtherWorkersDespiteSecurityException() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2, RefusingThread::new);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch refused = new CountDownLatch(1);
        CountDownLatch peerInterrupted = new CountDownLatch(1);
        AtomicReference<Throwable> problem = new AtomicReference<>();
        AtomicInteger entries = new AtomicInteger();
        SecurityException refusal = new SecurityException("refused");
        AssertionError existing = new AssertionError("already suppressed");
        refusal.addSuppressed(existing);
        SettableFuture<Void> request = SettableFuture.create();
        ParId id = ParId.of("workers");
        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskBatchResult<Integer>> call = caller.submit(() -> runtime.par(id)
                    .batch("refusal", Duration.ofSeconds(25))
                    .parallelism(2)
                    .closeGrace(Duration.ZERO)
                    .cancelOn(request)
                    .map(Arrays.asList(1, 2, 3), value -> {
                        int order = entries.incrementAndGet();
                        RefusingThread thread = (RefusingThread) Thread.currentThread();
                        try {
                            if (order == 1) {
                                thread.attempted = refused;
                                thread.refusal = refusal;
                            }
                            ready.countDown();
                            if (order == 1) {
                                if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                                    throw new AssertionError("Refusing worker timed out");
                                }
                            } else {
                                try {
                                    if (!release.await(15, TimeUnit.SECONDS)) {
                                        throw new AssertionError("Peer timed out");
                                    }
                                } catch (InterruptedException expected) {
                                    peerInterrupted.countDown();
                                    if (!Uninterruptibles.awaitUninterruptibly(release, 10, TimeUnit.SECONDS)) {
                                        throw new AssertionError("Peer release timed out");
                                    }
                                }
                            }
                        } catch (Throwable failure) {
                            problem.compareAndSet(null, failure);
                        } finally {
                            thread.refusal = null;
                        }
                        return value;
                    })
                    .runAll());
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                assertTrue(request.set(null));
                assertTrue(refused.await(5, TimeUnit.SECONDS));
                assertTrue(peerInterrupted.await(5, TimeUnit.SECONDS));
                TaskBatchResult<Integer> result = call.get(5, TimeUnit.SECONDS);
                assertEquals(2, entries.get());
                assertEquals(3, result.results().size());
                for (ImmediateResult<Integer> item : result.results()) {
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                            item.cancellationReason().kind());
                }
                assertFalse(result.executionExitConfirmed());
                assertEquals(Integer.valueOf(2), result.unexitedExecutions().get("refusal"));
                assertSame(existing, refusal.getSuppressed()[0]);
                runtime.close();
                assertFalse(runtime.awaitQuiescence(Duration.ZERO));
                release.countDown();
                assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(5)));
                assertFalse(result.executionExitConfirmed());
                if (problem.get() != null) throw new AssertionError(problem.get());
            } finally {
                release.countDown();
                request.set(null);
            }
        } finally {
            release.countDown();
            caller.shutdownNow();
            workers.shutdown();
            boolean callerDone = caller.awaitTermination(5, TimeUnit.SECONDS);
            boolean workersDone = workers.awaitTermination(5, TimeUnit.SECONDS);
            if (!workersDone) workers.shutdownNow();
            assertTrue(callerDone && workersDone);
            if (problem.get() != null) throw new AssertionError(problem.get());
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0191")
class C0191HeldMapperQuiescenceContractTest {
    @Test
    void callerCancellationSettlesBeforeRunningMapperExits() throws Exception {
        ExecutorService workers = Executors.newSingleThreadExecutor();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");
        ParRuntime runtime = ParRuntime.builder().register(id, workers).build();
        SettableFuture<Void> signal = SettableFuture.create();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean watchdogFired = new AtomicBoolean();
        CountDownLatch exited = new CountDownLatch(1);
        Future<TaskBatchResult<Integer>> run = null;
        try {
            run = caller.submit(() -> runtime.par(id)
                    .batch(BatchOptions.timeout("open", Duration.ofMinutes(1))
                            .parallelism(1)
                            .closeGrace(Duration.ZERO)
                            .cancelOn(signal))
                    .map(Arrays.asList(1, 2), x -> {
                        entered.countDown();
                        // A blocking signal listener or runtime close must fail the test and free the held worker.
                        long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                        boolean interrupted = false;
                        try {
                            for (; ; ) {
                                try {
                                    long remaining = stop - System.nanoTime();
                                    if (remaining <= 0 || !release.await(remaining, TimeUnit.NANOSECONDS)) {
                                        watchdogFired.set(true);
                                    }
                                    break;
                                } catch (InterruptedException e) {
                                    interrupted = true;
                                }
                            }
                            return x;
                        } finally {
                            if (interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            exited.countDown();
                        }
                    })
                    .runAll());
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTrue(signal.set(null));
            TaskBatchResult<Integer> result = run.get(10, TimeUnit.SECONDS);
            assertEquals(ScopeTermination.Kind.CANCELLED, result.termination().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.results().get(0).cancellationReason().kind());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                    result.results().get(1).cancellationReason().kind());
            assertFalse(result.executionExitConfirmed());
            runtime.close();
            assertFalse(runtime.awaitQuiescence(Duration.ZERO));
            assertFalse(workers.isShutdown());
            release.countDown();
            assertTrue(exited.await(10, TimeUnit.SECONDS));
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
            assertFalse(result.executionExitConfirmed());
        } finally {
            release.countDown();
            runtime.close();
            caller.shutdownNow();
            workers.shutdownNow();
            assertTrue(caller.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(runtime.awaitQuiescence(Duration.ofSeconds(10)));
            assertFalse(watchdogFired.get(), "safety deadline released the held mapper");
        }
    }
}

package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeTermination;
import io.github.monadrome.parallelinscope.TaskTermination;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0190")
class C0190QueuedBatchCancellationContractTest {
    @Test
    void callerCancellationPreventsQueuedMapperEntryEvenAfterDrain() throws Exception {
        var occupied = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var accepted = new CountDownLatch(1);
        var entries = new AtomicInteger();
        var signal = SettableFuture.<String>create();
        var worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>()) {
            @Override
            public void execute(Runnable command) {
                super.execute(command);
                if (occupied.getCount() == 0 && !getQueue().isEmpty()) {
                    accepted.countDown();
                }
            }
        };
        var caller = Executors.newSingleThreadExecutor();
        var id = ParId.of("worker");
        try (var runtime = ParRuntime.builder().register(id, worker).build()) {
            try {
                var blocker = worker.submit(() -> {
                    occupied.countDown();
                    return release.await(75, TimeUnit.SECONDS);
                });
                assertTrue(occupied.await(15, TimeUnit.SECONDS));
                var run = caller.submit(() -> runtime.par(id)
                        .batch("queued", Duration.ofSeconds(90))
                        .parallelism(1)
                        .cancelOn(signal)
                        .closeGrace(Duration.ofSeconds(10))
                        .map(List.of(1, 2, 3), value -> {
                            entries.incrementAndGet();
                            return value;
                        })
                        .runAll());
                assertTrue(accepted.await(15, TimeUnit.SECONDS));
                assertTrue(signal.set("stop"));
                var batch = run.get(25, TimeUnit.SECONDS);
                assertEquals(
                        ScopeTermination.Kind.CANCELLED, batch.termination().kind());
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_CALLER,
                        batch.termination().cancellationReason().kind());
                assertEquals(3, batch.results().size());
                for (var result : batch.results()) {
                    assertEquals(
                            TaskTermination.Kind.CANCELLED, result.termination().kind());
                    assertEquals(
                            CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                            result.cancellationReason().kind());
                }
                assertTrue(batch.executionExitConfirmed());
                assertFalse(blocker.isDone());
                release.countDown();
                assertTrue(blocker.get(15, TimeUnit.SECONDS));
            } finally {
                signal.set("cleanup");
                release.countDown();
            }
        } finally {
            caller.shutdownNow();
            worker.shutdown();
            try {
                assertTrue(worker.awaitTermination(15, TimeUnit.SECONDS));
                assertTrue(caller.awaitTermination(15, TimeUnit.SECONDS));
            } finally {
                worker.shutdownNow();
            }
        }
        assertEquals(0, entries.get());
    }
}

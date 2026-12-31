// CONTRACT-TDD-017 | C-09 | One broadcast attaches later escaping failures directly to the first.
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.ForwardingListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0237")
class C0237BroadcastSuppressionContractTest {
    @Test
    void firstRefusalOwnsLaterDistinctRefusalsWithoutFlatteningTheirHistory() throws Exception {
        SettableFuture<Void> request = SettableFuture.create();
        CompletableFuture<Throwable> escaped = new CompletableFuture<>();
        ForwardingListenableFuture<Void> signal =
                new ForwardingListenableFuture.SimpleForwardingListenableFuture<Void>(request) {
                    @Override
                    public void addListener(Runnable listener, Executor delivery) {
                        super.addListener(
                                () -> {
                                    try {
                                        listener.run();
                                    } catch (Throwable failure) {
                                        escaped.complete(failure);
                                    }
                                },
                                delivery);
                    }
                };
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean refusing = new AtomicBoolean();
        AtomicInteger next = new AtomicInteger();
        List<Error> attempts = new CopyOnWriteArrayList<>();
        List<Thread> deliveries = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        ExecutorService workers = Executors.newFixedThreadPool(3, command -> {
            int number = next.incrementAndGet();
            Error refusal = new AssertionError("refusal " + number);
            refusal.addSuppressed(new IllegalStateException("existing " + number));
            return new Thread(command, "refusing-" + number) {
                @Override
                public void interrupt() {
                    if (refusing.get()) {
                        attempts.add(refusal);
                        deliveries.add(Thread.currentThread());
                        throw refusal;
                    }
                    super.interrupt();
                }
            };
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskBatchResult<Integer>> invocation = caller.submit(() -> runtime.par(id)
                    .batch("broadcast", Duration.ofSeconds(30))
                    .cancelOn(signal)
                    .closeGrace(Duration.ofSeconds(5))
                    .map(Arrays.asList(1, 2, 3), value -> {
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
            refusing.set(true);
            try {
                assertTrue(request.set(null));
                Throwable primary = escaped.get(5, TimeUnit.SECONDS);
                assertEquals(3, attempts.size());
                assertEquals(3, deliveries.size());
                assertSame(deliveries.get(0), deliveries.get(1));
                assertSame(deliveries.get(0), deliveries.get(2));
                assertSame(attempts.get(0), primary);
                Throwable[] suppressed = primary.getSuppressed();
                assertEquals(3, suppressed.length);
                assertTrue(suppressed[0] instanceof IllegalStateException);
                assertTrue(Arrays.asList(suppressed).contains(attempts.get(1)));
                assertTrue(Arrays.asList(suppressed).contains(attempts.get(2)));
                for (int index = 1; index < attempts.size(); index++) {
                    Throwable[] history = attempts.get(index).getSuppressed();
                    assertEquals(1, history.length);
                    assertTrue(history[0] instanceof IllegalStateException);
                }
            } finally {
                refusing.set(false);
                release.countDown();
            }

            TaskBatchResult<Integer> result = invocation.get(8, TimeUnit.SECONDS);
            if (workerFailure.get() != null) {
                throw new AssertionError(workerFailure.get());
            }
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertTrue(result.executionExitConfirmed());
        } finally {
            refusing.set(false);
            release.countDown();
            request.set(null);
            workers.shutdownNow();
            caller.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

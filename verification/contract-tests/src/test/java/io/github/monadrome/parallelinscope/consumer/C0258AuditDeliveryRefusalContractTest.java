// CONTRACT-TDD-309 | C-09 Delivery failures
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.Callable;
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

@Tag("C-0258")
class C0258AuditDeliveryRefusalContractTest {
    @Test
    void firstInterruptRefusalStillAllowsPeerDeliveryAndQueuedCancellation() throws Exception {
        AtomicBoolean armed = new AtomicBoolean();
        AtomicReference<Thread> refusing = new AtomicReference<>();
        AtomicInteger refusals = new AtomicInteger();
        AtomicInteger peerAttempts = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch submitted = new CountDownLatch(3);
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        SettableFuture<Void> request = SettableFuture.create();
        ThreadPoolExecutor workers =
                new ThreadPoolExecutor(
                        2,
                        2,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        command -> new Thread(command) {
                            @Override
                            public void interrupt() {
                                if (armed.get()) {
                                    refusing.compareAndSet(null, this);
                                    if (refusing.get() == this) {
                                        refusals.incrementAndGet();
                                        throw new SecurityException("interrupt refused");
                                    }
                                    peerAttempts.incrementAndGet();
                                }
                                super.interrupt();
                            }
                        }) {
                    @Override
                    public void execute(Runnable command) {
                        super.execute(command);
                        submitted.countDown();
                    }
                };
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Callable<Void> body = () -> {
            entries.incrementAndGet();
            running.countDown();
            try {
                if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                    throw new AssertionError("worker release timed out");
                }
            } catch (Throwable problem) {
                failure.compareAndSet(null, problem);
            }
            return null;
        };
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskGroupResult<Void>> run = caller.submit(() -> runtime.group("group", Duration.ofSeconds(30))
                    .cancelOn(request)
                    .closeGrace(Duration.ZERO)
                    .par(TaskKey.<Void>named("one"), runtime.par(id), body)
                    .par(TaskKey.<Void>named("two"), runtime.par(id), body)
                    .par(TaskKey.<Void>named("three"), runtime.par(id), body)
                    .runAll());

            assertTrue(submitted.await(5, TimeUnit.SECONDS));
            assertTrue(running.await(5, TimeUnit.SECONDS));
            assertEquals(2, entries.get());
            armed.set(true);
            assertTrue(request.set(null));
            TaskGroupResult<Void> result = run.get(5, TimeUnit.SECONDS);
            assertEquals(1, refusals.get());
            assertEquals(1, peerAttempts.get());
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            for (int index = 0; index < 3; index++) {
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                        result.resultAt(index).cancellationReason().kind());
            }

            armed.set(false);
            release.countDown();
            workers.shutdown();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertEquals(2, entries.get());
        } finally {
            armed.set(false);
            release.countDown();
            request.set(null);
            caller.shutdownNow();
            workers.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

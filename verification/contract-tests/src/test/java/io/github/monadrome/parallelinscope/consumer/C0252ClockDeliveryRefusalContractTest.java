package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// CONTRACT-TDD-109 | C-09 Delivery failures
@Tag("C-0252")
class C0252ClockDeliveryRefusalContractTest {
    @Test
    void firstInterruptRefusalDoesNotPreventOtherWorkerDelivery() throws Exception {
        AtomicBoolean armed = new AtomicBoolean();
        AtomicReference<Thread> refused = new AtomicReference<>();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch otherInterrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SettableFuture<Void> signal = SettableFuture.create();

        ExecutorService workers = Executors.newFixedThreadPool(2, command -> new Thread(command) {
            @Override
            public void interrupt() {
                if (armed.get()) {
                    if (refused.compareAndSet(null, this)) {
                        throw new SecurityException("interrupt refused");
                    }
                    if (refused.get() != this) {
                        super.interrupt();
                        otherInterrupted.countDown();
                        return;
                    }
                }
                super.interrupt();
            }
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");
        Callable<Void> hold = () -> {
            entered.countDown();
            try {
                if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                    throw new AssertionError("Worker release timed out");
                }
            } catch (Throwable failure) {
                workerFailure.compareAndSet(null, failure);
            }
            return null;
        };

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskGroupResult<Void>> run = caller.submit(() -> runtime.group("broadcast", Duration.ofSeconds(30))
                    .cancelOn(signal)
                    .closeGrace(Duration.ZERO)
                    .par(TaskKey.<Void>named("one"), runtime.par(id), hold)
                    .par(TaskKey.<Void>named("two"), runtime.par(id), hold)
                    .runAll());

            assertTrue(entered.await(5, TimeUnit.SECONDS));
            armed.set(true);
            assertTrue(signal.set(null));
            assertTrue(otherInterrupted.await(5, TimeUnit.SECONDS));
            assertNotNull(refused.get());

            TaskGroupResult<Void> result = run.get(5, TimeUnit.SECONDS);
            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            for (int index = 0; index < 2; index++) {
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                        result.resultAt(index).cancellationReason().kind());
            }
        } finally {
            armed.set(false);
            release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
            boolean callersStopped = caller.awaitTermination(5, TimeUnit.SECONDS);
            boolean workersStopped = workers.awaitTermination(5, TimeUnit.SECONDS);
            assertTrue(callersStopped);
            assertTrue(workersStopped);
            assertNull(workerFailure.get());
        }
    }
}

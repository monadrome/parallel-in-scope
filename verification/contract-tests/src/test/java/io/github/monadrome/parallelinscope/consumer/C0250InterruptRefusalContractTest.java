// CONTRACT-TDD-009 | Primary source C-09
package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import io.github.monadrome.parallelinscope.CancellationReason;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0250")
class C0250InterruptRefusalContractTest {
    @Test
    void refusalOnEitherWorkerCannotPreventDeliveryToTheOther() throws Exception {
        AtomicBoolean refusing = new AtomicBoolean();
        CountDownLatch attempts = new CountDownLatch(2);
        CountDownLatch running = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        SettableFuture<Void> signal = SettableFuture.create();

        ExecutorService workers = Executors.newFixedThreadPool(2, command -> new Thread(command) {
            private final AtomicBoolean witnessed = new AtomicBoolean();

            @Override
            public void interrupt() {
                if (refusing.get()) {
                    if (witnessed.compareAndSet(false, true)) {
                        attempts.countDown();
                    }
                    throw new SecurityException("worker refuses interruption");
                }
                super.interrupt();
            }
        });
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ParId id = ParId.of("workers");

        try (ParRuntime runtime = ParRuntime.builder().register(id, workers).build()) {
            Future<TaskBatchResult<Integer>> call = caller.submit(() -> runtime.par(id)
                    .batch("delivery", Duration.ofSeconds(25))
                    .cancelOn(signal)
                    .closeGrace(Duration.ZERO)
                    .map(Arrays.asList(1, 2), value -> {
                        try {
                            running.countDown();
                            if (!Uninterruptibles.awaitUninterruptibly(release, 15, TimeUnit.SECONDS)) {
                                throw new AssertionError("Worker gate expired");
                            }
                            return value;
                        } catch (RuntimeException | Error failure) {
                            workerFailure.compareAndSet(null, failure);
                            throw failure;
                        }
                    })
                    .runAll());

            assertTrue(running.await(5, TimeUnit.SECONDS));
            refusing.set(true);
            assertTrue(signal.set(null));
            assertTrue(attempts.await(5, TimeUnit.SECONDS));
            TaskBatchResult<Integer> result = call.get(5, TimeUnit.SECONDS);

            assertEquals(
                    CancellationReason.Kind.CANCELLED_BY_CALLER,
                    result.termination().cancellationReason().kind());
            assertEquals(2, result.results().size());
            for (int index = 0; index < 2; index++) {
                assertEquals(
                        CancellationReason.Kind.CANCELLED_BY_PARENT_SCOPE,
                        result.results().get(index).cancellationReason().kind());
            }
        } finally {
            refusing.set(false);
            release.countDown();
            signal.cancel(false);
            caller.shutdownNow();
            workers.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertNull(workerFailure.get());
    }
}

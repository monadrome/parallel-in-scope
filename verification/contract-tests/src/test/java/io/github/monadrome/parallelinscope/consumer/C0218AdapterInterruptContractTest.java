package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.LeanCancellationException;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0218")
class C0218AdapterInterruptContractTest {
    @Test
    void translatesOriginalInterruptionAndRestoresFlag() throws Exception {
        InterruptedException original = new InterruptedException("adapter interruption");
        Semaphore semaphore = new Semaphore(0) {
            @Override
            public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
                throw original;
            }

            @Override
            public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
                throw original;
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> probe = worker.submit(() -> {
                try {
                    Checkpoints.checkTryAcquire(semaphore, Duration.ofSeconds(1));
                    throw new AssertionError("Interrupted acquisition returned normally");
                } catch (LeanCancellationException translated) {
                    if (!Thread.currentThread().isInterrupted()) {
                        throw new AssertionError("Missing restored interrupt");
                    }
                    Checkpoints.remaining();
                    if (!Thread.currentThread().isInterrupted()) {
                        throw new AssertionError("Budget query cleared interrupt");
                    }
                    return translated.getCause();
                } finally {
                    Thread.interrupted();
                }
            });
            assertSame(original, probe.get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}

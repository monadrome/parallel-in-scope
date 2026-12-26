package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A successful batch hands its terminal combine to the selected buffered pool.
 * Hold its only worker until the command is visible in the application queue.
 */
@Tag("C-0002")
class C0002MapAndCombineCombineNoRefusalQueuedContractTest {

    @Test
    void mapAndCombineTerminalCombineIsQueuedNotRejected() throws Exception {
        ThreadPoolExecutor batchPool =
                new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
        ThreadPoolExecutor combinePool =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        ParId batchId = ParId.of("ct005-batch");
        ParId combineId = ParId.of("ct005-combine");

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger combineRan = new AtomicInteger();

        AtomicReference<BatchCombinedResult<Integer, Integer>> resultRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        try (ParRuntime runtime = ParRuntime.builder()
                .register(batchId, batchPool)
                .register(combineId, combinePool)
                .build()) {
            Par batchPar = runtime.par(batchId);
            Par combinePar = runtime.par(combineId);

            combinePool.execute(() -> {
                started.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            List<Integer> elements = Arrays.asList(1, 2);
            BatchOptions options = BatchOptions.timeout("ct005-batch", Duration.ofSeconds(30));

            Thread submitter = new Thread(() -> {
                try {
                    resultRef.set(batchPar.batch(options)
                            .map(elements, el -> el)
                            .combine(combinePar, (Combiner<List<Integer>, Integer>) values -> {
                                combineRan.incrementAndGet();
                                return values.size();
                            })
                            .runAll());
                } catch (Throwable t) {
                    errorRef.set(t);
                }
            });
            submitter.start();

            awaitQueueSize(combinePool, 1, Duration.ofSeconds(10));
            assertThat(combineRan.get()).isZero();
            release.countDown();
            submitter.join(TimeUnit.SECONDS.toMillis(20));
            assertThat(submitter.isAlive()).isFalse();
            assertThat(errorRef.get()).isNull();

            BatchCombinedResult<Integer, Integer> result = resultRef.get();
            assertThat(result.terminalResult().successful()).isTrue();
            assertThat(result.terminalResult().termination().failureCause()).isNull();
            assertThat(result.terminalResult().termination().value()).isEqualTo(2);
            assertThat(combineRan.get()).isEqualTo(1);
        } finally {
            release.countDown();
            batchPool.shutdownNow();
            combinePool.shutdownNow();
        }
    }

    private static void awaitQueueSize(ThreadPoolExecutor pool, int expected, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() - deadline < 0) {
            if (pool.getQueue().size() == expected) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("queue did not reach size " + expected + " within " + timeout);
    }
}

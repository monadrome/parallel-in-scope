package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Checkpoints;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class E1_QueueFloodingTest {

    private static final int TASK_COUNT = 100;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void problem_queueFloodingWithBulkSubmit() throws Exception {
        int poolSize = 2;
        ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(poolSize);

        try {
            // Gate keeps all tasks blocked so the queue fills up
            CountDownLatch gate = new CountDownLatch(1);

            for (int i = 0; i < TASK_COUNT; i++) {
                pool.submit(() -> {
                    try {
                        gate.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }

            Thread.sleep(500);

            int queueSize = pool.getQueue().size();
            assertThat(queueSize)
                    .as("Queue should be flooded: %d tasks submitted, pool size %d", TASK_COUNT, poolSize)
                    .isGreaterThan(TASK_COUNT - poolSize - 5);

            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** 池容量大于窗口，峰值并发因而能反映窗口的限制。 */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void solution_slidingWindowBoundedConcurrency() throws Exception {
        int poolSize = 4;
        int parallelism = 2;

        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        Par par = config.defaultPar();

        try {
            AtomicInteger concurrency = new AtomicInteger(0);
            AtomicInteger maxConcurrency = new AtomicInteger(0);

            List<Integer> input = IntStream.range(0, TASK_COUNT).boxed().collect(Collectors.toList());

            BatchOptions options = BatchOptions.timeout("queue-flood-test", java.time.Duration.ofSeconds(5))
                    .parallelism(parallelism);

            TaskBatchResult<Void> result = par.batch(options)
                    .<Integer, Void>map(input, item -> {
                        int cur = concurrency.incrementAndGet();
                        maxConcurrency.updateAndGet(prev -> Math.max(prev, cur));
                        try {
                            Checkpoints.checkSleep(10, TimeUnit.MILLISECONDS);
                        } finally {
                            concurrency.decrementAndGet();
                        }
                        return null;
                    })
                    .runAll();

            assertThat(result.valuesOrThrow()).hasSize(TASK_COUNT);
            assertThat(maxConcurrency.get())
                    .as("Max concurrency should be bounded by parallelism=%d", parallelism)
                    .isPositive()
                    .isLessThanOrEqualTo(parallelism + 1);
        } finally {
            config.close();
            pool.shutdownNow();
        }
    }
}
